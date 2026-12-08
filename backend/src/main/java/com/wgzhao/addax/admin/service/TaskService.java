package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.common.Constants;
import com.wgzhao.addax.admin.common.SchemaManagementMode;
import com.wgzhao.addax.admin.common.TableStatus;
import com.wgzhao.addax.admin.dto.TargetContractReport;
import com.wgzhao.addax.admin.dto.TaskResultDto;
import com.wgzhao.addax.admin.model.EtlJobQueue;
import com.wgzhao.addax.admin.model.EtlJour;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 采集任务管理服务类，负责任务提交、队列控制、跨节点终止与运行状态查询
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class TaskService
{
    private static final Pattern INSTANCE_WITH_PID_PATTERN = Pattern.compile("^(.*)-\\d+@.*$");

    private final TaskQueueManager queueManager;
    private final TargetContractService targetContractService;
    private final TableService tableService;
    private final JdbcTemplate jdbcTemplate;
    private final EtlJourService jourService;
    private final ExecutionManager executionManager;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final EtlJobQueueService jobQueueService;

    /**
     * 执行指定采集源下的所有采集任务，将任务加入队列
     * 注意：仅将那些表字段 start_at 为 null 的表加入队列，避免重复采集。
     *
     * @param sourceId 采集源 ID
     */
    public void executeTasksForSource(int sourceId)
    {
        List<EtlTable> tables = tableService.getRunnableInheritedTasksBySource(sourceId);
        for (EtlTable table : tables) {
            // 将采集表加入队列
            queueManager.addTaskToQueue(table);
        }
        log.info("Executing tasks for source {}, found {} tables", sourceId, tables.size());
    }

    /**
     * 获取采集任务队列的详细状态
     */
    public Map<String, Object> getEtlQueueStatus()
    {
        Map<String, Object> detailedStatus = new HashMap<>(queueManager.getQueueStatus());

        try {
            // 添加数据库中待处理任务数量
            int result = tableService.findPendingTasks();
            if (result > 0) {
                detailedStatus.put("pendingInDatabase", result);
            }
            result = tableService.findRunningTasks();
            if (result > 0) {
                detailedStatus.put("runningInDatabase", result);
            }
        }
        catch (Exception e) {
            log.error("Failed to query pending/running task counts from database", e);
        }

        return detailedStatus;
    }

    /**
     * 停止队列监控
     */
    public String stopQueueMonitor()
    {
        queueManager.stopQueueMonitor();
        return "队列监控停止信号已发送";
    }

    /**
     * 启动队列监控
     */
    public String startQueueMonitor()
    {
        queueManager.startQueueMonitor();
        return "队列监控已启动";
    }

    /**
     * 清空队列并重新扫描
     */
    public String resetQueue()
    {
        int clearedCount = queueManager.clearQueue();
        queueManager.scanAndEnqueueEtlTasks();
        Map<String, Object> status = queueManager.getQueueStatus();

        return String.format("队列已重置，清空了 %d 个任务，重新扫描后队列大小: %s",
            clearedCount, status.getOrDefault("pendingInDatabase", 0));
    }

    public TaskResultDto submitTask(long tableId)
    {
        TaskResultDto rejection = checkSubmittable(tableId);
        if (rejection != null) {
            return rejection;
        }
        if (queueManager.isRefreshing()) {
            log.info("Rejected direct task submit during schema refresh: tid={}", tableId);
            return TaskResultDto.failure("正在刷新表结构，暂时无法提交任务", 0);
        }
        if (queueManager.addTaskToQueue(tableId)) {
            return TaskResultDto.success("任务已提交到队列", 0);
        }
        else {
            return TaskResultDto.failure("任务提交失败，可能是队列已满或任务已存在", 0);
        }
    }

    public TaskResultDto submitTask(long tableId, String username)
    {
        TaskResultDto rejection = checkSubmittable(tableId);
        if (rejection != null) {
            return rejection;
        }
        if (queueManager.isRefreshing()) {
            log.info("Rejected direct task submit during schema refresh: tid={}", tableId);
            return TaskResultDto.failure("正在刷新表结构，暂时无法提交任务", 0);
        }

        String payload = null;
        try {
            Map<String, Object> map = new HashMap<>();
            map.put("submitter", username);
            map.put("action", "collect");
            payload = objectMapper.writeValueAsString(map);
        }
        catch (Exception e) {
            log.debug("Failed to serialize task payload for tid={}: {}", tableId, e.getMessage());
        }

        if (queueManager.addTaskToQueue(tableId, payload)) {
            return TaskResultDto.success("任务已提交到队列", 0);
        }
        else {
            return TaskResultDto.failure("任务提交失败，可能是队列已满或任务已存在", 0);
        }
    }

    /**
     * A table waiting for a schema refresh ('U') may still hold the template that was stored before
     * its incremental position became unreadable, and that template reads the whole table. Manual
     * submission is refused for it; fillback regenerates the template for its exact date and is not
     * blocked by this.
     */
    private TaskResultDto checkSubmittable(long tableId)
    {
        VwEtlTableWithSource table = tableService.getTableView(tableId);
        if (table != null && TableStatus.WAIT_SCHEMA.equals(table.getStatus())) {
            return TaskResultDto.failure("该表等待表结构更新（U），请先执行「更新表结构」后再提交", 0);
        }
        return checkExternalContract(table);
    }

    private TaskResultDto checkExternalContract(VwEtlTableWithSource table)
    {
        if (table == null || table.getSchemaManagementMode() != SchemaManagementMode.EXTERNAL) {
            return null;
        }
        TargetContractReport report = targetContractService.check(table);
        if (!report.blocked()) {
            return null;
        }
        return TaskResultDto.failure("目标表契约校验失败，任务未提交: " + report.summary(), 0);
    }

    /**
     * Kill a running task by table id. If running on this instance, kill locally; otherwise publish a Redis kill message.
     */
    public TaskResultDto killTask(long tid)
    {
        try {
            // Decide what there is to kill from the queue state first. A kill only reaches a process
            // once it is registered in ExecutionManager: queued-but-not-dispatched rows would
            // otherwise be published a 'successful' kill while running moments later.
            List<EtlJobQueue> activeRows = jobQueueService.findActiveByTid(tid);
            boolean hasRunning = activeRows.stream().anyMatch(row -> "running".equals(row.getStatus()));
            int pendingCancelled = jobQueueService.cancelPendingByTid(tid);

            if (!hasRunning) {
                if (pendingCancelled > 0) {
                    log.warn("Cancelled {} queued job(s) for table {} by user request", pendingCancelled, tid);
                    recordKillJour(tid, "Cancelled by user request");
                    return TaskResultDto.success("Cancelled " + pendingCancelled + " queued job(s)", 0);
                }
                log.warn("No running or queued task found for table {} on kill request", tid);
                return TaskResultDto.failure("No running or queued task found for tid=" + tid, 0);
            }

            // try local kill first
            boolean killedLocal = executionManager.killLocal(tid);
            if (killedLocal) {
                log.warn("Killed local collecting table {} by request", tid);
                recordKillJour(tid, "Killed by user request");
                return TaskResultDto.success("Killed local collecting job", 0);
            }

            // publish kill to redis channel for remote nodes to handle
            String channel = "etl:kill";
            String payload = String.valueOf(tid);
            try {
                stringRedisTemplate.convertAndSend(channel, payload);
                // set fallback signal key for a short period so a node that receives the assignment
                // after the pub/sub kill message was missed still honors the kill before starting
                stringRedisTemplate.opsForValue().set(
                    Constants.TASK_KILL_SIGNAL_KEY_PREFIX + tid, "1", Duration.ofSeconds(30));
                log.info("Published kill request for job {} to channel {}", tid, channel);
                recordKillJour(tid, "Kill requested by user (remote)");
                return TaskResultDto.success("Kill request published", 0);
            }
            catch (Exception e) {
                log.error("Failed to publish kill request for tid={} to channel={}", tid, channel, e);
                return TaskResultDto.failure("Failed to publish kill request: " + e.getMessage(), 0);
            }
        }
        catch (Exception e) {
            log.error("killTask failed for job {}", tid, e);
            return TaskResultDto.failure(e.getMessage() == null ? "internal error" : e.getMessage(), 0);
        }
    }

    private void recordKillJour(long tid, String reason)
    {
        try {
            EtlJour etlJour = jourService.getLastByTidWithKind(tid, null);
            jourService.failJour(etlJour, reason);
        }
        catch (Exception e) {
            log.warn("Failed to record kill reason to etl_jour for table {}", tid, e);
        }
    }

    public List<Map<String, Object>> getAllTaskStatus()
    {
        // First run has no history; 300s is only a starting guess for the ratio.
        int defaultRefSecs = 300;
        String sql = """
            select
            id,
            t.sid,
            target_db || '.' ||  target_table as tbl,
            status,
            to_char(start_time, 'yyyy-MM-dd HH24:MI:SS') as start_time,
            q.claimed_by,
            case when t.status = 'R' then
            least(99.0, greatest(0.0,
                extract(epoch from now() - t.start_time) * 100.0 / r.ref_secs
            ))
            else 0.0 end::float8
            as progress,
            (t.status = 'R'
             and extract(epoch from now() - t.start_time) >= r.ref_secs) as overdue
            from etl_table t
            cross join lateral (
            select coalesce(
                nullif(greatest(
                    coalesce((
                        select s.take_secs
                        from etl_statistic s
                        where s.tid = t.id and s.take_secs > 0
                        order by s.start_at desc
                        limit 1
                    ), 0),
                    coalesce(t.duration, 0)
                ), 0),
                ?
            ) as ref_secs
            ) r
            left join
            (
            select tid,
            claimed_by,
            row_number() over (partition by tid order by claimed_at desc, id desc) as qrn
            from etl_job_queue
            where status = 'running'
            ) q
            on t.id = q.tid and q.qrn = 1
            where t.status in ('R', 'W')
            order by id
            """;
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, defaultRefSecs);
        for (Map<String, Object> row : rows) {
            Object idObj = row.get("id");
            if (!(idObj instanceof Number num)) {
                row.put("node_name", "");
                continue;
            }
            long tid = num.longValue();
            String instanceId = row.get("claimed_by") == null ? "" : String.valueOf(row.get("claimed_by"));
            if (instanceId.isBlank()) {
                instanceId = executionManager.findInstanceId(tid).orElse("");
            }
            row.put("node_name", extractNodeName(instanceId));
            row.remove("claimed_by");
        }
        return rows;
    }

    private String extractNodeName(String instanceId)
    {
        if (instanceId == null || instanceId.isBlank()) {
            return "";
        }
        Matcher matcher = INSTANCE_WITH_PID_PATTERN.matcher(instanceId);
        if (matcher.matches()) {
            return matcher.group(1);
        }
        int idx = instanceId.lastIndexOf('-');
        return idx > 0 ? instanceId.substring(0, idx) : instanceId;
    }
}
