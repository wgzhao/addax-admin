package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.dto.DayCutOutcome;
import com.wgzhao.addax.admin.dto.TableRefreshStats;
import com.wgzhao.addax.admin.dto.TaskResultDto;
import com.wgzhao.addax.admin.dto.FillbackCollectedDto;
import com.wgzhao.addax.admin.dto.FillbackHistoryDto;
import com.wgzhao.addax.admin.dto.FillbackProgressDto;
import com.wgzhao.addax.admin.dto.FillbackResultDto;
import com.wgzhao.addax.admin.dto.TargetContractReport;
import com.wgzhao.addax.admin.common.Constants;
import com.wgzhao.addax.admin.common.JourKind;
import com.wgzhao.addax.admin.common.SchemaManagementMode;
import com.wgzhao.addax.admin.common.TableStatus;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.model.EtlJobQueue;
import com.wgzhao.addax.admin.model.EtlJour;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.redis.RedisLockService;
import com.wgzhao.addax.admin.service.source.SourceAdapterRegistry;
import com.wgzhao.addax.admin.service.target.TargetAdapterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 采集任务管理服务类，负责采集任务队列管理及相关业务操作
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class TaskService
{
    private static final Pattern INSTANCE_WITH_PID_PATTERN = Pattern.compile("^(.*)-\\d+@.*$");
    private static final int FILLBACK_MAX_TASKS = 20;
    /** Fallback reader for fillback journal rows written before the structured context existed. */
    private static final Pattern FILLBACK_JOUR_CMD = Pattern.compile(
        "^fillback batch=([0-9a-fA-F-]{36}) (\\d{4}-\\d{2}-\\d{2}) ~ (\\d{4}-\\d{2}-\\d{2})"
            + " dates=(\\d+) by (.*), enqueued=(\\d+)$");

    private final TaskQueueManager queueManager;
    private final TargetContractService targetContractService;
    private final TableService tableService;
    private final JdbcTemplate jdbcTemplate;
    private final EtlJourService jourService;
    private final SystemConfigService configService;
    private final ExecutionManager executionManager;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final RedisLockService redisLockService;
    private final MasterElectionService electionService;
    private final EtlJobQueueService jobQueueService;
    private final TargetAdapterRegistry targetAdapterRegistry;
    private final SourceAdapterRegistry sourceAdapterRegistry;
    private final DayCutAlerter dayCutAlerter;
    private final DailyBatchService dailyBatchService;

    /**
     * 执行指定采集源下的所有采集任务，将任务加入队列
     * 注意：近将那些表字段 start_at 为 null 的表加入队列，避免重复采集。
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
     * 处理非ETL任务（如judge任务）
     *
     * <p>Returns the run's outcome instead of swallowing it. The previous signature
     * was void: every exception and timeout ended up in a log line, the scheduler
     * then reported success and cleared its retry flag, and no alert could be
     * produced because there was nothing to report.</p>
     */
    public DayCutOutcome updateParams()
    {
        // 在切日时间，开始重置所有采集任务的 flag 字段设置为 'N'，以便重新采集
        log.info("开始执行每日参数更新和任务重置...");

        LocalDate bizDate = LocalDate.now();
        Instant startedAt = Instant.now();
        int timeout = configService.getSchemaRefreshTimeoutSeconds();

        // Schema refresh mutates shared state (flags, queue truncation). It may be triggered from
        // several places (master cron, manual endpoint), so gate on the master role first and then
        // take a real cluster-wide Redis lock — the previous "已获取 schema refresh 锁" comment
        // described a lock that was never written anywhere.
        if (!electionService.isMaster()) {
            log.warn("updateParams 仅允许 master 节点执行，本节点非 master，忽略本次触发");
            return DayCutOutcome.skipped(bizDate, startedAt, timeout, "本节点不是 master");
        }
        String lockToken = redisLockService.tryLock(Constants.SCHEMA_REFRESH_LOCK_KEY, Duration.ofSeconds(timeout + 60L));
        if (lockToken == null) {
            log.warn("schema refresh 锁被占用（{}），说明已有刷新在进行中，跳过本次刷新", Constants.SCHEMA_REFRESH_LOCK_KEY);
            return DayCutOutcome.skipped(bizDate, startedAt, timeout, "已有刷新在进行中");
        }
        // Cutoff for queue cleanup below: rows created after this instant (including enqueues made
        // by other nodes while this refresh runs) must survive the truncation.
        Instant refreshStartedAt = Instant.now();
        log.info("已获取 schema refresh 锁：正在更新参数与刷新表结构，期间新任务将被延迟入队。已经在执行的任务不受影响。");

        AtomicReference<DayCutOutcome.Stage> stage = new AtomicReference<>(DayCutOutcome.Stage.RESET_FLAGS);
        AtomicInteger resetTables = new AtomicInteger();
        ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "updateParams-worker");
            t.setDaemon(true);
            return t;
        });

        Future<TableRefreshStats> future = null;
        TableRefreshStats stats = null;
        boolean timedOut = false;
        String error = null;
        boolean queueMonitorRestarted = false;
        boolean markerWritten = false;
        try {
            // Stop the queue monitor to prevent new queued tasks from being dispatched while we refresh.
            // Note: running tasks are not interrupted.
            queueManager.stopQueueMonitor();

            // Submit refresh job and wait with timeout
            future = executor.submit(() -> {
                // The closing business date's table statuses are about to be reset, so its
                // batch summary has to be decided before resetAllFlags() overwrites them.
                dailyBatchService.reportClosingIfNeeded(bizDate.minusDays(1));

                // Reset flags so tasks become eligible after refresh
                stage.set(DayCutOutcome.Stage.RESET_FLAGS);
                resetTables.set(tableService.resetAllFlags());
                // Reload system configuration
                stage.set(DayCutOutcome.Stage.LOAD_CONFIG);
                configService.loadConfig();

                // Refresh schema / resources for all tables. This checks source schema and updates target metadata when changed.
                stage.set(DayCutOutcome.Stage.REFRESH_SCHEMA);
                TableRefreshStats refreshed = tableService.refreshAllTableResources();

                // Clean etl_job_queue history up to the refresh start: terminal rows and stale
                // auto-scheduled pending rows of the previous period. Manual submits / fillbacks
                // (pending rows carrying a payload) and rows enqueued during the refresh window
                // are kept.
                stage.set(DayCutOutcome.Stage.TRUNCATE_QUEUE);
                queueManager.truncateQueueExceptRunningTasksBefore(refreshStartedAt);
                return refreshed;
            });

            try {
                stats = future.get(timeout, TimeUnit.SECONDS);
                log.info("参数更新与表结构刷新完成");
                markerWritten = markSchemaRefreshDone();
            }
            catch (TimeoutException te) {
                timedOut = true;
                error = "刷新超过 " + timeout + " 秒仍未完成，已中止";
                log.error("参数更新/表结构刷新超时（>{}s），将中止刷新并释放锁", timeout);
                // try to cancel the running task
                future.cancel(true);
            }
            catch (ExecutionException ee) {
                Throwable cause = ee.getCause() == null ? ee : ee.getCause();
                error = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
                log.error("参数更新/表结构刷新发生异常", cause);
            }
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                error = "刷新被中断";
                log.warn("updateParams 被中断");
            }
        }
        catch (Exception e) {
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.error("更新参数或刷新表结构过程中发生错误", e);
        }
        finally {
            // Always restart the queue monitor and release the lock if we acquired it
            try {
                queueManager.startQueueMonitor();
                queueMonitorRestarted = true;
            }
            catch (Exception e) {
                log.warn("重启队列监控器时发生错误", e);
            }

            redisLockService.release(Constants.SCHEMA_REFRESH_LOCK_KEY, lockToken);
            log.info("已释放 schema refresh 锁，队列监控器已重启，采集任务恢复正常");

            if (future != null && !future.isDone()) {
                try {
                    future.cancel(true);
                }
                catch (Exception ignored) {
                }
            }
            executor.shutdownNow();
        }

        DayCutOutcome outcome = new DayCutOutcome(bizDate, startedAt,
            System.currentTimeMillis() - startedAt.toEpochMilli(), timeout, stage.get(),
            !timedOut && error == null, timedOut, error, false, null, resetTables.get(),
            stats == null ? TableRefreshStats.empty() : stats, queueMonitorRestarted, markerWritten);
        dayCutAlerter.report(outcome);
        return outcome;
    }

    /**
     * Record that the schema refresh for the current business date completed successfully.
     * A newly elected master checks this marker after the switch time to decide whether a
     * catch-up refresh is needed (see SchemaRefreshScheduler).
     */
    private boolean markSchemaRefreshDone()
    {
        try {
            stringRedisTemplate.opsForValue().set(
                Constants.SCHEMA_REFRESH_DONE_KEY_PREFIX + configService.getBizDate(),
                electionService.getInstanceId(), Duration.ofDays(2));
            return true;
        }
        catch (Exception e) {
            log.warn("Failed to record schema refresh completion marker", e);
            return false;
        }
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
            log.error("获取数据库任务状态失败", e);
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
        if (rejection != null)
        {
            return rejection;
        }
        if (queueManager.isRefreshing()) {
            log.info("当前正在更新参数/刷新表结构，拒绝直接提交任务：tableId={}", tableId);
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
        if (rejection != null)
        {
            return rejection;
        }
        if (queueManager.isRefreshing()) {
            log.info("当前正在更新参数/刷新表结构，拒绝直接提交任务：tableId={}", tableId);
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
            log.debug("Failed to serialize task payload for tid={}", tableId);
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
        if (table != null && TableStatus.WAIT_SCHEMA.equals(table.getStatus()))
        {
            return TaskResultDto.failure("该表等待表结构更新（U），请先执行「更新表结构」后再提交", 0);
        }
        return checkExternalContract(table);
    }

    private TaskResultDto checkExternalContract(VwEtlTableWithSource table)
    {
        if (table == null || table.getSchemaManagementMode() != SchemaManagementMode.EXTERNAL)
        {
            return null;
        }
        TargetContractReport report = targetContractService.check(table);
        if (!report.blocked())
        {
            return null;
        }
        return TaskResultDto.failure("目标表契约校验失败，任务未提交: " + report.summary(), 0);
    }

    /**
     * Submit fillback (补数) tasks for the given tables and dates.
     * Each (table, date) pair is enqueued as a separate task with the fillback date
     * as its biz_date. Tables without a date dimension (no Hive partition column and no
     * RDBMS business date column) are skipped with a risk log entry.
     * Total task count (tables × dates) must not exceed {@value #FILLBACK_MAX_TASKS}.
     *
     * <p>{@code dates} is the detail page's calendar selection and takes precedence over the
     * start/end range; the range form is kept for the list page and older clients.
     *
     * @param tids      table IDs to fillback
     * @param startDate fillback start date (inclusive), used when {@code dates} is absent
     * @param endDate   fillback end date (inclusive), used when {@code dates} is absent
     * @param dates     explicit target dates
     * @param username  requesting user
     * @return fillback result with batch id and enqueue details
     */
    public FillbackResultDto fillback(List<Long> tids, LocalDate startDate, LocalDate endDate,
        List<LocalDate> dates, String username)
    {
        if (tids == null || tids.isEmpty()) {
            throw new ApiException(400, "补数表列表不能为空");
        }
        List<LocalDate> targetDates = resolveFillbackDates(startDate, endDate, dates);
        if (targetDates.isEmpty()) {
            throw new ApiException(400, "补数日期不能为空");
        }

        // Fillback is for history: today's period belongs to the normal scheduler, and dates
        // beyond the current business date have no data to re-collect.
        LocalDate maxDate = configService.getBizDateAsDate();
        for (LocalDate date : targetDates) {
            if (date.isAfter(maxDate)) {
                throw new ApiException(400,
                    "补数日期 " + date + " 晚于当前业务日期 " + maxDate);
            }
        }

        long totalTasks = (long) tids.size() * targetDates.size();
        if (totalTasks > FILLBACK_MAX_TASKS) {
            throw new ApiException(400,
                String.format("补数任务总数(%d)超过上限(%d)：表数=%d, 天数=%d",
                    totalTasks, FILLBACK_MAX_TASKS, tids.size(), targetDates.size()));
        }

        if (queueManager.isRefreshing()) {
            throw new ApiException(409, "正在刷新表结构，暂时无法提交补数任务");
        }

        String batchId = UUID.randomUUID().toString();
        Instant submittedAt = Instant.now();
        LocalDate rangeStart = targetDates.getFirst();
        LocalDate rangeEnd = targetDates.getLast();
        DateTimeFormatter dateFmt = DateTimeFormatter.ISO_LOCAL_DATE;

        int totalEnqueued = 0;
        int skipped = 0;
        List<FillbackResultDto.Detail> details = new ArrayList<>();

        for (Long tid : tids) {
            EtlTable table = tableService.getTable(tid);
            if (table == null) {
                details.add(new FillbackResultDto.Detail(tid, "(unknown)", List.of(), 0, true, "表不存在"));
                continue;
            }
            if (table.getRetiredAt() != null) {
                details.add(new FillbackResultDto.Detail(tid, "(retired)", List.of(), 0, true, "采集表已退役"));
                continue;
            }

            VwEtlTableWithSource tableView = tableService.getTableView(tid);
            if (tableView == null) {
                details.add(new FillbackResultDto.Detail(tid, "(unknown)", List.of(), 0, true, "表视图不存在"));
                continue;
            }

            String tableLabel = tableView.getTargetDb() + "." + tableView.getTargetTable();

            // A water-mark filter cannot attribute rows to a day: the reader predicate is only
            // "col > position", with no upper bound, so filling back an older date pours everything
            // collected since that date (through today) into that date's partition, and every later
            // date then reads nothing. The gap is not lost - the next scheduled run writes it into
            // the current partition - but per-day history needs a filter with a date column.
            if (sourceAdapterRegistry.resolve(tableView).isIncrementalFilter(tableView.getFilter())) {
                String reason = "该表使用增量水位过滤（" + tableView.getFilter().trim()
                    + "），补采无法按天归属数据：补采某天会把那天至今天的全部数据写入该天分区，"
                    + "之后的日期将采不到数据。断档数据不会丢失，下一次正常调度会把新增数据写入当天分区；"
                    + "若业务必须按天回溯，请先把过滤条件改为含日期列的条件再补采";
                log.warn("Fillback rejected for {}: {}", tableLabel, reason);
                details.add(new FillbackResultDto.Detail(tid, tableLabel, List.of(), 0, true, reason));
                skipped += targetDates.size();
                continue;
            }

            // Tables without a date dimension cannot be fillbacked: multiple dates would overwrite each
            // other. Ask the target adapter instead of reading Hive columns directly, so an RDBMS target
            // is judged by its own business date column rather than by a leftover partition attribute.
            if (!targetAdapterRegistry.resolve(tableView).hasDateDimension(tableView)) {
                String reason = "该表没有可用的日期维度（HDFS 分区字段或 RDBMS 快照业务日期列），不支持补数";
                log.warn("Fillback rejected for {}: {}", tableLabel, reason);
                details.add(new FillbackResultDto.Detail(tid, tableLabel, List.of(), 0, true, reason));
                skipped += targetDates.size();
                continue;
            }

            List<String> enqueuedDates = new ArrayList<>();
            int enqueuedForTable = 0;
            for (LocalDate date : targetDates) {
                String payload = buildFillbackPayload(username, date, batchId, targetDates, submittedAt);
                if (queueManager.addFillbackTaskToQueue(table, date, payload)) {
                    enqueuedForTable++;
                    totalEnqueued++;
                    enqueuedDates.add(date.format(dateFmt));
                } else {
                    skipped++;
                }
            }

            // Record audit journey. The structured context keeps the batch id and dates readable
            // after the queue rows (and with them the batch progress) are cleaned up.
            EtlJour jour = jourService.addFillbackJour(tid,
                String.format("fillback batch=%s %s ~ %s dates=%d by %s, enqueued=%d",
                    batchId, rangeStart.format(dateFmt), rangeEnd.format(dateFmt),
                    targetDates.size(), username, enqueuedForTable),
                batchId, username, targetDates, enqueuedForTable);
            jourService.successJour(jour);

            details.add(new FillbackResultDto.Detail(tid, tableLabel, enqueuedDates, enqueuedForTable, false, null));
        }

        log.info("Fillback completed: batch={}, totalEnqueued={}, skipped={}, tables={}, dates={}",
            batchId, totalEnqueued, skipped, tids.size(), targetDates.size());
        return new FillbackResultDto(batchId, submittedAt, totalEnqueued, skipped, details);
    }

    /**
     * Report which of {@code dates} already have a successful run recorded for the table.
     *
     * <p>Fillback deduplicates only against pending/running rows, so submitting a date that already
     * finished enqueues another run. That is intentional (re-collecting is the repair path), but the
     * caller must see it coming: an {@code overwrite} target rewrites the partition/snapshot, an
     * {@code append} target duplicates rows. The UI uses this answer to mark the dates and to ask
     * for an explicit confirmation before re-running them.
     *
     * @param tid   table ID
     * @param dates comma-separated {@code yyyy-MM-dd} dates
     * @return the subset of dates with a successful execution, newest success time per date
     */
    public FillbackCollectedDto findCollectedDates(long tid, String dates)
    {
        List<LocalDate> parsed = new ArrayList<>();
        if (dates != null && !dates.isBlank()) {
            for (String raw : dates.split(",")) {
                String value = raw.trim();
                if (value.isEmpty()) {
                    continue;
                }
                try {
                    parsed.add(LocalDate.parse(value));
                }
                catch (DateTimeParseException e) {
                    throw new ApiException(400, "补数日期格式不正确: " + value);
                }
            }
        }
        if (parsed.isEmpty()) {
            return new FillbackCollectedDto(tid, List.of());
        }
        if (parsed.size() > FILLBACK_MAX_TASKS) {
            throw new ApiException(400, "一次最多查询 " + FILLBACK_MAX_TASKS + " 个日期");
        }

        String placeholders = String.join(",", Collections.nCopies(parsed.size(), "?"));
        String sql = """
            select biz_date, max(finished_at) as last_success_at
              from etl_execution
             where tid = ? and status = ? and biz_date in (%s)
             group by biz_date
             order by biz_date
            """.formatted(placeholders);
        List<Object> args = new ArrayList<>();
        args.add(tid);
        args.add(EtlExecutionService.SUCCEEDED);
        args.addAll(parsed);
        List<FillbackCollectedDto.CollectedDate> collected = jdbcTemplate.query(sql,
            (rs, rowNum) -> new FillbackCollectedDto.CollectedDate(
                rs.getObject("biz_date", LocalDate.class),
                rs.getObject("last_success_at", LocalDateTime.class)),
            args.toArray());
        return new FillbackCollectedDto(tid, collected);
    }

    /**
     * Recent fillback submissions of a table, newest first.
     *
     * <p>Read from {@code etl_jour} on purpose: the batch progress lives in {@code etl_job_queue},
     * whose terminal rows are deleted by the daily clean-up, so the progress endpoint can only show
     * the latest surviving batch. Without this list a second submission silently replaced the first
     * one in the UI, and a user re-entering the tab could not tell what had already been backfilled.
     *
     * @param tid   table ID
     * @param limit maximum number of submissions to return (clamped to 1..50)
     * @return submissions in reverse chronological order
     */
    public FillbackHistoryDto findFillbackHistory(long tid, int limit)
    {
        int size = Math.max(1, Math.min(limit, 50));
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
            select start_at, cmd, context_snapshot::text as context
              from etl_jour
             where tid = ? and kind = ?
             order by start_at desc, id desc
             limit ?
            """, tid, JourKind.FILLBACK, size);
        Set<String> liveBatches = new HashSet<>(jdbcTemplate.queryForList("""
            select distinct payload->>'batch_id'
              from etl_job_queue
             where tid = ? and payload->>'action' = 'fillback'
               and payload->>'batch_id' is not null
            """, String.class, tid));

        List<FillbackHistoryDto.Entry> entries = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            FillbackHistoryDto.Entry entry = toFillbackHistoryEntry(row, liveBatches);
            if (entry != null) {
                entries.add(entry);
            }
        }
        return new FillbackHistoryDto(tid, entries);
    }

    private FillbackHistoryDto.Entry toFillbackHistoryEntry(Map<String, Object> row,
        Set<String> liveBatches)
    {
        if (!(row.get("start_at") instanceof Timestamp startAt)) {
            return null;
        }
        String batchId = null;
        String submitter = null;
        LocalDate startDate = null;
        LocalDate endDate = null;
        int dateCount = 0;
        int enqueued = 0;

        // New rows carry the fields in context_snapshot; older ones only have the cmd line.
        if (row.get("context") instanceof String context && !context.isBlank()) {
            try {
                JsonNode node = objectMapper.readTree(context);
                batchId = textOrNull(node, "fillback_batch_id");
                if (batchId != null) {
                    submitter = textOrNull(node, "fillback_submitter");
                    startDate = dateOrNull(node, "fillback_start_date");
                    endDate = dateOrNull(node, "fillback_end_date");
                    dateCount = node.path("fillback_dates").isArray()
                        ? node.path("fillback_dates").size() : 0;
                    enqueued = node.path("fillback_enqueued").asInt(0);
                }
            }
            catch (Exception e) {
                // A malformed snapshot must not hide a submission that the cmd line can still describe.
                log.debug("Cannot parse fillback journal context: {}", e.getMessage());
            }
        }
        if (batchId == null) {
            Matcher matcher = FILLBACK_JOUR_CMD.matcher(String.valueOf(row.get("cmd")));
            if (!matcher.matches()) {
                return null;
            }
            batchId = matcher.group(1);
            startDate = LocalDate.parse(matcher.group(2));
            endDate = LocalDate.parse(matcher.group(3));
            dateCount = Integer.parseInt(matcher.group(4));
            submitter = matcher.group(5);
            enqueued = Integer.parseInt(matcher.group(6));
        }

        return new FillbackHistoryDto.Entry(batchId, startAt.toLocalDateTime(), submitter,
            startDate, endDate, dateCount, enqueued, liveBatches.contains(batchId));
    }

    private static String textOrNull(JsonNode node, String field)
    {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    private static LocalDate dateOrNull(JsonNode node, String field)
    {
        String value = textOrNull(node, field);
        if (value == null) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        }
        catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * Resolve the requested dates, keeping the explicit calendar selection as the source of truth.
     */
    private List<LocalDate> resolveFillbackDates(LocalDate startDate, LocalDate endDate, List<LocalDate> dates)
    {
        if (dates != null && !dates.isEmpty()) {
            return dates.stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();
        }
        if (startDate == null || endDate == null) {
            throw new ApiException(400, "补数日期不能为空");
        }
        if (startDate.isAfter(endDate)) {
            throw new ApiException(400, "开始日期不能晚于结束日期");
        }
        return startDate.datesUntil(endDate.plusDays(1)).toList();
    }

    private String buildFillbackPayload(String username, LocalDate date, String batchId,
        List<LocalDate> requestedDates, Instant submittedAt)
    {
        try {
            Map<String, Object> map = new HashMap<>();
            map.put("submitter", username);
            map.put("action", "fillback");
            map.put("fillback_date", date.format(DateTimeFormatter.ISO_LOCAL_DATE));
            map.put("batch_id", batchId);
            map.put("submitted_at", submittedAt.toString());
            map.put("requested_dates", requestedDates.stream().map(LocalDate::toString).toList());
            return objectMapper.writeValueAsString(map);
        }
        catch (Exception e) {
            // A null payload would make the row invisible to progress queries, so fail the whole
            // submission instead of enqueueing work that cannot be tracked.
            throw new IllegalStateException("Failed to serialize fillback payload", e);
        }
    }

    /**
     * Progress of one fillback batch. The batch metadata lives in the queue row payload; dates
     * without a row are reported as unresolved (deduplicated at submit time or cleaned up).
     *
     * @param tid     table id
     * @param batchId batch id, null for the table's latest batch
     * @return progress snapshot
     */
    public FillbackProgressDto getFillbackProgress(long tid, String batchId)
    {
        LocalDate maxDate = configService.getBizDateAsDate();
        VwEtlTableWithSource view = tableService.getTableView(tid);
        boolean supported = false;
        String reason = null;
        boolean retired = false;
        boolean sourceEnabled = true;
        String tableStatus = null;
        String tableLabel = "(unknown)";

        if (view == null) {
            reason = "采集表不存在";
        }
        else {
            tableLabel = view.getTargetDb() + "." + view.getTargetTable();
            retired = view.getRetiredAt() != null;
            sourceEnabled = !Boolean.FALSE.equals(view.getEnabled());
            tableStatus = view.getStatus();
            if (retired) {
                reason = "采集表已退役";
            }
            else {
                try {
                    supported = targetAdapterRegistry.resolve(view).hasDateDimension(view);
                    if (!supported) {
                        reason = "该表没有可用的日期维度（HDFS 分区字段或 RDBMS 快照业务日期列），不支持补数";
                    }
                }
                catch (Exception e) {
                    reason = "目标端配置无效: " + e.getMessage();
                }
            }
        }

        String effectiveBatch = batchId == null || batchId.isBlank() ? null : batchId.trim();
        if (effectiveBatch != null && !isUuid(effectiveBatch)) {
            throw new ApiException(400, "batchId 格式不正确");
        }
        if (effectiveBatch == null) {
            effectiveBatch = jobQueueService.findLatestFillbackBatchId(tid).orElse(null);
        }
        if (effectiveBatch == null) {
            return emptyProgress(tid, tableLabel, supported, reason, retired, sourceEnabled, tableStatus, maxDate, null);
        }

        List<EtlJobQueueService.FillbackJobRow> rows = jobQueueService.findFillbackBatchRows(tid, effectiveBatch);
        if (rows.isEmpty()) {
            // The batch may be older than the daily queue cleanup, or every date was deduplicated
            // at submit time (then the row payload, and with it the requested dates, never existed).
            return emptyProgress(tid, tableLabel, supported, reason, retired, sourceEnabled, tableStatus, maxDate, effectiveBatch);
        }

        String firstPayload = rows.getFirst().payload();
        List<LocalDate> requestedDates = parseRequestedDates(firstPayload);
        String submitter = parseText(firstPayload, "submitter");
        Instant submittedAt = parseInstant(firstPayload, "submitted_at");
        if (submittedAt == null) {
            submittedAt = rows.stream()
                .map(EtlJobQueueService.FillbackJobRow::createdAt)
                .filter(Objects::nonNull)
                .min(Instant::compareTo)
                .orElse(null);
        }

        // A batch has one row per date; keep the newest row if a manual DB edit left duplicates.
        Map<LocalDate, EtlJobQueueService.FillbackJobRow> byDate = new HashMap<>();
        for (EtlJobQueueService.FillbackJobRow row : rows) {
            if (row.bizDate() == null) {
                continue;
            }
            EtlJobQueueService.FillbackJobRow previous = byDate.get(row.bizDate());
            if (previous == null || row.id() > previous.id()) {
                byDate.put(row.bizDate(), row);
            }
        }
        if (requestedDates.isEmpty()) {
            requestedDates = byDate.keySet().stream().sorted().toList();
        }

        int pending = 0;
        int running = 0;
        int completed = 0;
        int failed = 0;
        int cancelled = 0;
        int unresolved = 0;
        List<FillbackProgressDto.Item> items = new ArrayList<>();

        for (LocalDate date : requestedDates) {
            EtlJobQueueService.FillbackJobRow row = byDate.get(date);
            if (row == null) {
                unresolved++;
                items.add(new FillbackProgressDto.Item(date, "unresolved", 0, 0, null, null, null, null, null));
                continue;
            }
            switch (String.valueOf(row.status())) {
                case "pending" -> pending++;
                case "running" -> running++;
                case "completed" -> completed++;
                case "failed" -> failed++;
                case "cancelled" -> cancelled++;
                default -> unresolved++;
            }
            String error = row.execError() != null ? row.execError() : row.lastError();
            items.add(new FillbackProgressDto.Item(date, row.status(), row.attempts(), row.maxAttempts(),
                error, row.id(), row.createdAt(), row.execStartedAt(), row.execFinishedAt()));
        }

        FillbackProgressDto.Counts counts = new FillbackProgressDto.Counts(
            requestedDates.size(), pending, running, completed, failed, cancelled, unresolved);
        String state = computeFillbackState(counts);
        return new FillbackProgressDto(true, effectiveBatch, tid, tableLabel, supported, reason, retired,
            sourceEnabled, tableStatus, maxDate,
            requestedDates.isEmpty() ? null : requestedDates.getFirst(),
            requestedDates.isEmpty() ? null : requestedDates.getLast(),
            submitter, submittedAt, requestedDates.size(), state, counts, items);
    }

    private FillbackProgressDto emptyProgress(long tid, String table, boolean supported, String reason,
        boolean retired, boolean sourceEnabled, String tableStatus, LocalDate maxDate, String batchId)
    {
        return new FillbackProgressDto(false, batchId, tid, table, supported, reason, retired, sourceEnabled,
            tableStatus, maxDate, null, null, null, null, 0, "UNKNOWN",
            new FillbackProgressDto.Counts(0, 0, 0, 0, 0, 0, 0), List.of());
    }

    private static String computeFillbackState(FillbackProgressDto.Counts counts)
    {
        if (counts.total() == 0) {
            return "UNKNOWN";
        }
        if (counts.running() > 0) {
            return "RUNNING";
        }
        if (counts.pending() > 0) {
            return "PENDING";
        }
        int finished = counts.completed() + counts.failed() + counts.cancelled();
        if (finished == 0) {
            return "UNKNOWN";
        }
        if (counts.failed() == 0 && counts.cancelled() == 0 && counts.unresolved() == 0
            && counts.completed() == counts.total()) {
            return "COMPLETED";
        }
        if (counts.completed() > 0) {
            return "PARTIAL_SUCCESS";
        }
        if (counts.failed() > 0) {
            return "FAILED";
        }
        if (counts.cancelled() > 0) {
            return "CANCELLED";
        }
        return "UNKNOWN";
    }

    private List<LocalDate> parseRequestedDates(String payload)
    {
        if (payload == null || payload.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = objectMapper.readTree(payload).path("requested_dates");
            if (!node.isArray()) {
                return List.of();
            }
            List<LocalDate> dates = new ArrayList<>();
            node.forEach(item -> {
                try {
                    dates.add(LocalDate.parse(item.asText()));
                }
                catch (RuntimeException ignored) {
                    // a malformed entry is skipped; the other dates still describe the batch
                }
            });
            return dates.stream().distinct().sorted().toList();
        }
        catch (Exception e) {
            log.warn("Failed to parse fillback payload: {}", e.getMessage());
            return List.of();
        }
    }

    private String parseText(String payload, String field)
    {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(payload).path(field);
            return node.isMissingNode() || node.isNull() ? null : node.asText();
        }
        catch (Exception e) {
            return null;
        }
    }

    private Instant parseInstant(String payload, String field)
    {
        String value = parseText(payload, field);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean isUuid(String value)
    {
        try {
            UUID.fromString(value);
            return true;
        }
        catch (IllegalArgumentException e) {
            return false;
        }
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
                    Constants.TASK_KILL_SIGNAL_KEY_PREFIX + tid, "1", java.time.Duration.ofSeconds(30));
                log.info("Published kill request for job {} to channel {}", tid, channel);
                recordKillJour(tid, "Kill requested by user (remote)");
                return TaskResultDto.success("Kill request published", 0);
            }
            catch (Exception e) {
                log.error("Failed to publish kill request for job {}", tid, e);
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
