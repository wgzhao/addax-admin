package com.wgzhao.addax.admin.controller;

import com.wgzhao.addax.admin.audit.AuditRecorder;
import com.wgzhao.addax.admin.dto.ApiResponse;
import com.wgzhao.addax.admin.dto.FillbackCollectedDto;
import com.wgzhao.addax.admin.dto.FillbackHistoryDto;
import com.wgzhao.addax.admin.dto.FillbackProgressDto;
import com.wgzhao.addax.admin.dto.FillbackRequestDto;
import com.wgzhao.addax.admin.dto.FillbackResultDto;
import com.wgzhao.addax.admin.dto.TaskResultDto;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.exception.IncrementalPositionUnavailableException;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.service.AlertService;
import com.wgzhao.addax.admin.service.AuthzService;
import com.wgzhao.addax.admin.service.FailureService;
import com.wgzhao.addax.admin.service.JobContentService;
import com.wgzhao.addax.admin.service.TableService;
import com.wgzhao.addax.admin.service.TaskQueueManager;
import com.wgzhao.addax.admin.service.TaskService;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 采集任务管理接口（RESTful规范），提供采集任务及队列相关操作
 */
@RestController
@RequestMapping("/tasks")
@Slf4j
@AllArgsConstructor
public class TaskController
{
    /**
     * 任务服务
     */
    private final TaskService taskService;
    /**
     * 队列管理器
     */
    private final TaskQueueManager queueManager;
    /**
     * 表服务
     */
    private final TableService tableService;
    /**
     * 作业内容服务
     */
    private final JobContentService jobContentService;
    /**
     * 失败事实服务（对外保留旧接口，数据源已切换到 etl_failure）
     */
    private final FailureService failureService;
    /**
     * 告警服务
     */
    private final AlertService alertService;
    private final AuthzService authzService;
    private final AuditRecorder auditRecorder;

    /**
     * 获取队列状态
     *
     * @return 当前采集任务队列状态
     */
    @GetMapping("/queue")
    public ResponseEntity<Map<String, Object>> getQueueStatus()
    {
        return ResponseEntity.ok(taskService.getEtlQueueStatus());
    }

    /**
     * 更改队列监控器状态（启动或停止）
     * 请求体: { "state": "running" | "stopped" }
     *
     * @param payload 请求体，需包含 state 字段，值为 'running' 或 'stopped'
     * @return 操作结果
     */
    @PatchMapping("/queue")
    @Transactional
    public ResponseEntity<Map<String, Object>> configureQueue(
        @RequestBody Map<String, String> payload)
    {
        String state = payload.get("state");
        String result;
        if ("stopped".equalsIgnoreCase(state)) {
            result = taskService.stopQueueMonitor();
        }
        else if ("running".equalsIgnoreCase(state)) {
            result = taskService.startQueueMonitor();
        }
        else {
            throw new ApiException(400, "Invalid state value");
        }
        auditRecorder.success("TASK_QUEUE_CONFIGURED", "SCHEDULING", "WARNING", "TASK_QUEUE",
            "queue", "task queue", null, null,
            Map.of("state", state, "result", result));
        return ResponseEntity.ok(Map.of("result", result));
    }

    /**
     * 重置队列
     *
     * @return 操作结果
     */
    @PostMapping("/queue/actions/reset")
    @Transactional
    public ResponseEntity<Map<String, Object>> resetQueue()
    {
        String result = taskService.resetQueue();
        auditRecorder.success("TASK_QUEUE_RESET", "SCHEDULING", "CRITICAL", "TASK_QUEUE",
            "queue", "task queue", null, null, Map.of("result", result));
        return ResponseEntity.ok(Map.of("success", true, "message", result));
    }

    /**
     * 立即更新所有任务
     *
     * @return 操作结果
     */
    @PostMapping("/addax-jobs")
    @Transactional
    public ResponseEntity<Map<String, Object>> updateAllJobs()
    {
        int updated = 0;
        List<String> failures = new ArrayList<>();
        for (VwEtlTableWithSource table : tableService.getValidTableViews()) {
            try {
                jobContentService.updateJob(table);
                updated++;
            }
            catch (Exception e) {
                // Routing is strict now, so one table with an unsupported/misconfigured target used to abort
                // the loop and leave every later table unrefreshed. Keep going and report the failures.
                log.error("Failed to update addax job for table {}", table.getId(), e);
                failures.add(table.getId() + " (" + e.getMessage() + ")");
            }
        }
        String message = failures.isEmpty() ? "success"
            : "updated " + updated + ", failed " + failures.size() + ": " + String.join("; ", failures);
        auditRecorder.success("ALL_TABLE_JOBS_UPDATED", "SCHEDULING", "WARNING", "ADDAX_JOB",
            "all", "all table jobs", null, null,
            Map.of("updated", updated, "failed", failures.size()));
        return ResponseEntity.ok(Map.of("success", true, "updated", updated, "failed", failures.size(), "message", message));
    }

    /**
     * 立即更新单任务
     *
     * @param taskId 任务ID（路径参数）
     * @return 操作结果
     */
    @PutMapping("/{taskId}/addax-job")
    @Transactional
    public ResponseEntity<Map<String, Object>> updateJob(@PathVariable long taskId)
    {
        authzService.requireTableOperate(taskId);
        try {
            jobContentService.updateJob(tableService.getTableView(taskId));
        }
        catch (IncrementalPositionUnavailableException e) {
            // The table is now waiting for update (the status write committed on its own
            // transaction); tell the caller why instead of a generic 500.
            throw new ApiException(409, e.getMessage());
        }
        auditRecorder.success("TABLE_JOB_REGENERATED", "SCHEDULING", "WARNING", "ETL_TABLE",
            taskId, null, null, null);
        return ResponseEntity.ok(Map.of("success", true, "message", "success"));
    }

    /**
     * 执行采集任务
     *
     * @param taskId 任务ID（路径参数）
     * @param isSync 是否同步执行，默认 false（查询参数）
     * @return 任务执行结果
     */
    @PostMapping("/{taskId}/executions")
    @Transactional
    public ResponseEntity<TaskResultDto> executeTask(
        @PathVariable long taskId,
        @RequestParam(name = "isSync", required = false, defaultValue = "false") boolean isSync)
    {
        authzService.requireTableOperate(taskId);
        TaskResultDto result;
        if (isSync) {
            EtlTable etlTable = tableService.getTable(taskId);
            if (etlTable == null) {
                throw new ApiException(400, "taskId 对应的采集任务不存在");
            }
            if (etlTable.getRetiredAt() != null) {
                throw new ApiException(409, "采集表已退役，恢复后才能执行");
            }
            result = queueManager.executeEtlTaskWithConcurrencyControl(etlTable);
            // 手动同步执行没有队列重试上下文,按"单次尝试即最终尝试"接入告警状态机:
            // 失败发告警,成功时若该表此前处于告警状态则发恢复通知
            if (result.success()) {
                alertService.reportCollectionSuccess(etlTable.getId(), etlTable.getSourceDb(), etlTable.getSourceTable());
            }
            else {
                alertService.reportCollectionFailure(etlTable.getId(), etlTable.getSourceDb(), etlTable.getSourceTable(),
                    result.message(), 1, 1, true);
            }
        }
        else {
            result = taskService.submitTask(taskId, getCurrentUsername());
        }
        String action = isSync ? "COLLECTION_EXECUTED_SYNC" : "COLLECTION_SUBMITTED";
        String resultMessage = result.message() == null ? "" : result.message();
        if (result.success()) {
            auditRecorder.accepted(action, "SCHEDULING", "WARNING", "ETL_TABLE",
                taskId, null, Map.of("sync", isSync, "message", resultMessage));
        }
        else {
            auditRecorder.failed(action, "SCHEDULING", "WARNING", "ETL_TABLE",
                taskId, null, "COLLECTION_SUBMIT_FAILED", resultMessage, Map.of("sync", isSync));
        }
        return ResponseEntity.ok(result);
    }

    /**
     * 批量异步执行采集任务
     * 请求体: List<Long> tids
     *
     * @param tids 任务ID列表（请求体）
     * @return 执行结果摘要
     */
    @PostMapping("/executions/batch")
    @Transactional
    public ResponseEntity<TaskResultDto> executeTasksBatch(
        @RequestBody List<Long> tids)
    {
        for (Long tid : tids) {
            authzService.requireTableOperate(tid);
        }
        int successCount = 0;
        int failCount = 0;
        TaskResultDto result;
        String username = getCurrentUsername();
        for (Long tid : tids) {
            result = taskService.submitTask(tid, username);
            if (result.success()) {
                successCount++;
            }
            else {
                failCount++;
            }
        }
        String message = String.format("批量任务提交完成: 成功 %d 个，失败 %d 个", successCount, failCount);
        auditRecorder.accepted("COLLECTIONS_BATCH_SUBMITTED", "SCHEDULING", "WARNING", "ETL_TABLE",
            "batch", "batch executions", Map.of("tids", tids, "success", successCount, "failed", failCount));
        return ResponseEntity.ok(TaskResultDto.success(message, 0));
    }

    /**
     * 补数采集
     * 对指定采集表在给定日期范围内重新采集数据。
     * 每个表 × 每个日期会生成一个独立的采集任务，使用该日期作为业务日期。
     * 非分区表会被跳过并记录风险日志。总任务数(表数 × 天数)不能超过 20。
     *
     * @param request 补数请求 (tids, startDate, endDate)
     * @return 补数结果
     */
    @PostMapping("/fillback")
    @Transactional
    public ResponseEntity<ApiResponse<FillbackResultDto>> fillback(
        @RequestBody FillbackRequestDto request)
    {
        for (Long tid : request.tids()) {
            authzService.requireTableOperate(tid);
        }
        String username = getCurrentUsername();
        FillbackResultDto result = taskService.fillback(
            request.tids(), request.startDate(), request.endDate(), request.dates(), username);
        auditRecorder.accepted("COLLECTION_FILLBACK_SUBMITTED", "SCHEDULING", "CRITICAL", "ETL_TABLE",
            "fillback", "fillback", Map.of(
                "tids", request.tids(),
                "batchId", result.batchId(),
                "dates", result.details().stream().mapToInt(d -> d.dates().size()).sum(),
                "enqueued", result.totalEnqueued(),
                "skipped", result.skipped()
            ));
        return ResponseEntity.ok(ApiResponse.success(result));
    }

    /**
     * 补数日期查重：返回所选日期中已经有成功执行记录的那些日期。
     * 补数不会因为历史成功而拒绝重复执行（重复执行是修复数据的正常手段），
     * 该接口只用于让页面在提交前明确告知哪些日期会被再次执行。
     *
     * @param tid   采集表 ID
     * @param dates 逗号分隔的 yyyy-MM-dd 日期
     * @return 已有成功执行记录的日期及最近成功时间
     */
    @GetMapping("/{tid}/fillback/collected")
    public ResponseEntity<ApiResponse<FillbackCollectedDto>> fillbackCollected(
        @PathVariable long tid,
        @RequestParam(name = "dates", required = false) String dates)
    {
        authzService.requireTableRead(tid);
        return ResponseEntity.ok(ApiResponse.success(taskService.findCollectedDates(tid, dates)));
    }

    /**
     * 补数记录：该表最近的补数提交（来源为采集流水，队列明细被每日清理后仍然可见）。
     *
     * @param tid   采集表 ID
     * @param limit 最多返回的提交次数，默认 10
     * @return 最近补数提交列表
     */
    @GetMapping("/{tid}/fillback/history")
    public ResponseEntity<ApiResponse<FillbackHistoryDto>> fillbackHistory(
        @PathVariable long tid,
        @RequestParam(name = "limit", defaultValue = "10") int limit)
    {
        authzService.requireTableRead(tid);
        return ResponseEntity.ok(ApiResponse.success(taskService.findFillbackHistory(tid, limit)));
    }

    /**
     * 补数进度
     * 按批次返回逐日状态；不传 batchId 时返回该表最近一次补数。
     *
     * @param tid     采集表 ID
     * @param batchId 补数批次 ID，可空
     * @return 补数进度
     */
    @GetMapping("/{tid}/fillback/progress")
    public ResponseEntity<ApiResponse<FillbackProgressDto>> fillbackProgress(
        @PathVariable long tid,
        @RequestParam(name = "batchId", required = false) String batchId)
    {
        authzService.requireTableRead(tid);
        return ResponseEntity.ok(ApiResponse.success(taskService.getFillbackProgress(tid, batchId)));
    }

    /**
     * 采集任务状态查询
     *
     * @return 所有采集任务的最新状态列表
     */
    @GetMapping("/status")
    public ResponseEntity<List<Map<String, Object>>> getAllTaskStatus()
    {
        List<Map<String, Object>> status = taskService.getAllTaskStatus();
        java.util.Set<Integer> allowed = authzService.readableSourceIds();
        if (allowed != null) {
            status = status.stream()
                .filter(row -> {
                    Object idObj = row.get("id");
                    if (!(idObj instanceof Number number)) {
                        return false;
                    }
                    Integer sid = authzService.tableSid(number.longValue());
                    return sid != null && allowed.contains(sid);
                })
                .toList();
        }
        return ResponseEntity.ok(status);
    }

    /**
     * 获取指定采集表的最后错误信息
     *
     * @param tableId 采集表ID（路径参数）
     * @return 错误信息或提示
     */
    @GetMapping("/{tableId}/last-error")
    public ResponseEntity<String> getLastErrorByTableId(
        @PathVariable long tableId)
    {
        authzService.requireTableOperate(tableId);
        String errorMsg = failureService.latestSummary(tableId);
        if (errorMsg == null || errorMsg.isEmpty()) {
            return ResponseEntity.ok("No error message found for the given table ID");
        }
        else {
            return ResponseEntity.ok(errorMsg);
        }
    }

    /**
     * 终止正在运行的任务
     *
     * @param tid 表 ID（路径参数）
     * @return 任务终止结果
     */
    @PostMapping("/{tid}/kill")
    @Transactional
    public ResponseEntity<TaskResultDto> killTask(
        @PathVariable long tid)
    {
        authzService.requireTableOperate(tid);
        TaskResultDto result = taskService.killTask(tid);
        if (result.success()) {
            auditRecorder.accepted("COLLECTION_KILL_REQUESTED", "SCHEDULING", "CRITICAL", "ETL_TABLE",
                tid, null, Map.of("message", result.message() == null ? "" : result.message()));
        }
        else {
            auditRecorder.failed("COLLECTION_KILL_REQUESTED", "SCHEDULING", "CRITICAL", "ETL_TABLE",
                tid, null, "KILL_REQUEST_FAILED",
                result.message() == null ? "" : result.message(), Map.of());
        }
        return ResponseEntity.ok(result);
    }

    private String getCurrentUsername()
    {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) {
            return null;
        }
        return auth.getName();
    }
}
