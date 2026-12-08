package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.common.Constants;
import com.wgzhao.addax.admin.common.FailureStage;
import com.wgzhao.addax.admin.dto.TaskResultDto;
import com.wgzhao.addax.admin.model.EtlJobQueue;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.service.AlertService;
import com.wgzhao.addax.admin.service.EtlJobQueueService;
import com.wgzhao.addax.admin.service.ExecutionManager;
import com.wgzhao.addax.admin.service.FailureEvidence;
import com.wgzhao.addax.admin.service.FailureRecorder;
import com.wgzhao.addax.admin.service.TableService;
import com.wgzhao.addax.admin.service.UserNotificationService;
import com.wgzhao.addax.admin.utils.FailureText;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Worker-side job executor: manages local worker capacity counters, virtual-thread job execution,
 * queue lease confirmation and renewal, retry backoff, failure alerting, and submitter
 * notifications.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class WorkerJobRunner
{
    private static final int BACKOFF_MIN_SECONDS = 30;
    private static final int BACKOFF_MAX_SECONDS = 1800;
    private static final int BACKOFF_FACTOR = 2;
    // Bounded wait for interrupted workers to persist their terminal state during shutdown.
    private static final int SHUTDOWN_WORKER_GRACE_SECONDS = 10;

    private final EtlJobQueueService jobQueueService;
    private final TableService tableService;
    private final ExecutionManager executionManager;
    private final StringRedisTemplate stringRedisTemplate;
    private final AlertService alertService;
    private final FailureRecorder failureRecorder;
    private final UserNotificationService userNotificationService;
    private final ObjectMapper objectMapper;
    private final MasterElectionService electionService;
    private final EtlExecutionPipeline executionPipeline;

    // Local concurrency counters (worker-side)
    private final WorkerCapacity capacity = new WorkerCapacity();

    // Workers block on process IO for minutes at a time; one virtual thread per job keeps a burst of
    // concurrent runs cheap without capping the pool below the queue's own concurrency limit.
    private final ExecutorService workerPool = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("etl-worker-", 0).factory());
    // Lease renewals run on their own pool: a busy dispatch pool must never delay a renew past the
    // lease TTL, which would fence a healthy run and let another worker duplicate it.
    private final ScheduledExecutorService leaseScheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "etl-lease");
        t.setDaemon(true);
        return t;
    });

    WorkerCapacity capacity()
    {
        return capacity;
    }

    /** Submit an assigned queue job to the virtual-thread worker pool. */
    public void submit(EtlJobQueue job, Runnable onComplete)
    {
        // Capacity accounting happens inside executeClaimedJob: incrementing here (before any DB
        // lookup and pool submit) leaked counts whenever this handler threw, permanently
        // shrinking the node's advertised capacity until restart.
        workerPool.submit(() -> executeClaimedJob(job, onComplete));
    }

    /**
     * Execute one table synchronously while still accounting for local worker capacity so master
     * heartbeats reflect the slot occupied by this manual run.
     */
    public TaskResultDto executeSync(EtlTable task)
    {
        WorkerCapacity.Token capacityToken = capacity.reserve();
        try {
            VwEtlTableWithSource sourceView = tableService.getTableView(task.getId());
            if (sourceView != null && sourceView.getMaxConcurrency() != null && sourceView.getMaxConcurrency() > 0) {
                capacity.countSource(capacityToken, task.getSid());
            }
            return executionPipeline.execute(task);
        }
        finally {
            capacity.release(capacityToken);
        }
    }

    void executeClaimedJob(EtlJobQueue job, Runnable onComplete)
    {
        long start = System.currentTimeMillis();
        String instanceId = electionService.getInstanceId();
        TaskResultDto taskResultDto = null;
        JobRunLease lease = null;
        EtlTable task = null;
        // Both counters released in the finally block are tied to this token, so an early exit
        // before the reservation cannot decrement a count this run never took.
        WorkerCapacity.Token capacityToken = null;

        try {
            // Claim confirmation: only execute while this instance still owns the row. The row may
            // have been released/reclaimed between dispatch and receipt (publish timeout, master
            // crash, lease expiry), in which case executing would duplicate a successor run.
            if (!jobQueueService.renewLease(job.getId(), instanceId, JobRunLease.DEFAULT_LEASE_SECONDS)) {
                log.warn("Job {} no longer owned by instance {}, skipping execution", job.getId(), instanceId);
                return;
            }
            // Honor a kill signal written while this assignment was in flight (kill pub/sub message
            // missed during a reconnect gap, or a kill issued before this run's process registered):
            // never start an execution the user asked to cancel.
            if (Boolean.TRUE.equals(stringRedisTemplate.hasKey(Constants.TASK_KILL_SIGNAL_KEY_PREFIX + job.getTid()))) {
                log.warn("Kill signal present for tid={}, cancelling job {} before start", job.getTid(), job.getId());
                jobQueueService.completeCancelled(job.getId(), "Killed by user request", instanceId);
                return;
            }

            // Reserve capacity now that this run is committed. Increments and the finally decrements
            // below are symmetric by construction: any exception between here and the finally block
            // releases what was reserved.
            capacityToken = capacity.reserve();
            task = tableService.getTable(job.getTid());
            if (task == null) {
                throw new IllegalStateException("Task not found tid=" + job.getTid());
            }
            VwEtlTableWithSource sourceView = tableService.getTableView(task.getId());
            if (sourceView != null && sourceView.getMaxConcurrency() != null && sourceView.getMaxConcurrency() > 0) {
                capacity.countSource(capacityToken, task.getSid());
            }

            // Tie the local addax process to this row's lease. The renewer keeps the database lease
            // alive and refreshes the wrapper's heartbeat file; when ownership cannot be confirmed
            // it fences, and CommandExecutor kills the process tree before a successor can start.
            lease = new JobRunLease(job.getId(), instanceId, jobQueueService, leaseScheduler,
                JobRunLease.DEFAULT_SETTINGS);
            lease.start();

            taskResultDto = executionPipeline.execute(
                task, job.getBizDate(), job.getId(), job.getAttempts(), job.getMaxAttempts(), lease,
                isFillbackPayload(job.getPayload()));

            if (isFenced(lease, job, false)) {
                return;
            }
            // Stop renewing before the terminal queue write: a renewal racing completeSuccess would
            // see a non-running row and fence an otherwise successful run.
            lease.finish();

            if (consumeUserCancel(job, instanceId, false)) {
                return;
            }
            if (taskResultDto.success()) {
                jobQueueService.completeSuccess(job.getId(), instanceId);
                alertService.reportCollectionSuccess(task.getId(), task.getSourceDb(), task.getSourceTable());
            }
            else {
                settleJobFailure(job, task, instanceId, taskResultDto.message(), null, false);
            }
        }
        catch (Exception e) {
            if (isFenced(lease, job, true)) {
                return;
            }
            if (lease != null) {
                lease.finish();
            }
            log.error("Task execution failed jobId={} tid={}", job.getId(), job.getTid(), e);
            if (!consumeUserCancel(job, instanceId, true)) {
                settleJobFailure(job, task, instanceId, e.getMessage(), taskResultDto == null ? e : null, true);
            }
        }
        finally {
            if (lease != null) {
                lease.stop();
            }

            // One token releases exactly what this run reserved, including the source slot, even if
            // the table or its source view disappeared mid-run — no re-fetch, no skipped decrement.
            int afterGlobal = capacityToken != null ? capacity.release(capacityToken) : capacity.running();

            // Guarded: countPending() is a DB round-trip, only pay for it when debug is enabled
            if (log.isDebugEnabled()) {
                log.debug("jobId={} done, elapsed={}s, running={}, pending={}",
                    job.getId(), (System.currentTimeMillis() - start) / 1000, afterGlobal, jobQueueService.countPending());
            }

            // A fenced run no longer owns the row; its successor owns the outcome and the
            // notification. Alerting here would report a second, misleading result for one table.
            if (lease == null || lease.fenceReason() == null) {
                try {
                    notifyJobCompletion(job, taskResultDto);
                }
                catch (Exception ignored) {
                }
            }

            if (onComplete != null) {
                onComplete.run();
            }
        }
    }

    /**
     * Stop worker threads first while keeping lease renewals alive during the grace window so
     * interrupted workers can persist their terminal state before Spring closes JPA.
     */
    public void shutdown()
    {
        workerPool.shutdownNow();
        // Interrupted workers must finish writing their terminal state before Spring closes the
        // EntityManagerFactory. Otherwise the failure write is fenced, the execution row is left
        // 'running' forever, and the queue row waits for the 120s lease sweep instead of the 30s
        // backoff. The lease renewer keeps running while we wait so a slow worker is not fenced.
        try {
            if (!workerPool.awaitTermination(SHUTDOWN_WORKER_GRACE_SECONDS, TimeUnit.SECONDS)) {
                log.warn("Worker pool did not stop within {}s; in-flight executions are left to lease recovery",
                    SHUTDOWN_WORKER_GRACE_SECONDS);
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        leaseScheduler.shutdownNow();
    }

    private boolean isFenced(JobRunLease lease, EtlJobQueue job, boolean exceptionPath)
    {
        String fenceReason = lease == null ? null : lease.fenceReason();
        if (fenceReason == null) {
            return false;
        }
        if (exceptionPath) {
            log.warn("Job {} (tid={}) failed after its queue lease was fenced ({}); not rescheduling",
                job.getId(), job.getTid(), fenceReason);
        }
        else {
            log.warn("Job {} (tid={}) is fenced ({}); not writing table state, the row is left to lease recovery",
                job.getId(), job.getTid(), fenceReason);
        }
        return true;
    }

    private boolean consumeUserCancel(EtlJobQueue job, String instanceId, boolean swallowErrors)
    {
        // A kill recorded before this run's claim belongs to a previous execution of the same
        // tid and must not misclassify a genuine failure as a user cancel.
        boolean killedByUser = executionManager.consumeKillRequested(job.getTid(),
            job.getClaimedAt() != null ? job.getClaimedAt() : Instant.EPOCH);
        if (!killedByUser) {
            return false;
        }
        try {
            jobQueueService.completeCancelled(job.getId(), "Killed by user request", instanceId);
            log.info("Task killed by user{}, marked queue job {} (tid={}) as cancelled",
                swallowErrors ? " during exception path" : "", job.getId(), job.getTid());
        }
        catch (Exception e) {
            if (!swallowErrors) {
                throw e;
            }
        }
        return true;
    }

    private void settleJobFailure(EtlJobQueue job, EtlTable task, String instanceId,
        String errorMessage, Exception prePipelineCause, boolean swallowQueueErrors)
    {
        Duration backoff = computeBackoff(job.getAttempts());
        try {
            jobQueueService.failOrReschedule(job, errorMessage, backoff, instanceId);
        }
        catch (Exception e) {
            if (!swallowQueueErrors) {
                throw e;
            }
        }
        // A failure before the execution pipeline even started (missing table, queue I/O)
        // has no COLLECT/PREPARE fact yet; record it at the queue stage.
        if (prePipelineCause != null) {
            failureRecorder.record(job.getTid(),
                errorMessage == null ? "Queue execution failed" : errorMessage,
                FailureEvidence.create()
                    .queue(job.getId())
                    .stage(FailureStage.QUEUE)
                    .errorClass(prePipelineCause.getClass().getSimpleName())
                    .detail(FailureText.stackTrace(prePipelineCause))
                    .attempt(job.getAttempts(), job.getMaxAttempts())
                    .finalAttempt(AddaxProcessRunner.isFinalAttempt(job.getAttempts(), job.getMaxAttempts()))
                    .runType(isFillbackPayload(job.getPayload()) ? "FILLBACK" : "NORMAL")
                    .bizDate(job.getBizDate()));
        }
        notifyFinalFailure(job, task, errorMessage);
    }

    static Duration computeBackoff(int attempts)
    {
        long secs = BACKOFF_MIN_SECONDS;
        for (int i = 1; i < attempts; i++) {
            secs = Math.min(BACKOFF_MAX_SECONDS, secs * BACKOFF_FACTOR);
        }
        return Duration.ofSeconds(secs);
    }

    /**
     * 最后一次尝试失败时发送告警(重试耗尽才告警)。
     * AlertService 内部会记录告警状态,后续采集成功时自动发送恢复通知。
     */
    private void notifyFinalFailure(EtlJobQueue job, EtlTable task, String error)
    {
        boolean finalAttempt = job.getAttempts() >= job.getMaxAttempts();
        if (task != null) {
            alertService.reportCollectionFailure(task.getId(), task.getSourceDb(), task.getSourceTable(),
                error, job.getAttempts(), job.getMaxAttempts(), finalAttempt);
        }
        else {
            alertService.reportCollectionFailure(job.getTid(), null, null,
                error, job.getAttempts(), job.getMaxAttempts(), finalAttempt);
        }
    }

    /**
     * A queue row is a fillback task when its payload was written by the fillback submit path.
     * Fillback rows always regenerate their job so the date substitution is never taken from a
     * stale cached template.
     */
    boolean isFillbackPayload(String payload)
    {
        if (payload == null || payload.isBlank()) {
            return false;
        }
        try {
            Map<?, ?> map = objectMapper.readValue(payload, Map.class);
            return "fillback".equals(String.valueOf(map.get("action")));
        }
        catch (Exception e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private void notifyJobCompletion(EtlJobQueue job, TaskResultDto result)
    {
        // Why: scheduled collection spans thousands of tables per day. A
        // per-run success notification turns the bell into noise, so success
        // is visible on the dashboard and only failures reach the inbox.
        if (result == null || result.success()) {
            return;
        }
        // Intermediate retry failures are noisy too; only the final attempt
        // is actionable. AlertService follows the same rule for external alerts.
        if (job.getAttempts() < job.getMaxAttempts()) {
            return;
        }

        String payload = job.getPayload();
        if (payload == null || payload.isBlank()) {
            return;
        }
        String username = null;
        try {
            Map<String, Object> map = objectMapper.readValue(payload, Map.class);
            Object submitter = map.get("submitter");
            if (submitter != null) {
                username = submitter.toString();
            }
        }
        catch (Exception e) {
            log.debug("Failed to parse job payload for jobId={} tid={}: {}", job.getId(), job.getTid(), e.getMessage());
        }
        if (username == null || username.isBlank()) {
            return;
        }
        EtlTable table = tableService.getTable(job.getTid());
        String target = table == null ? String.valueOf(job.getTid()) : table.getTargetDb() + "." + table.getTargetTable();
        String reason = result.message() == null || result.message().isBlank() ? "" : "：" + result.message();
        String content = String.format("表 %s 采集失败，耗时 %ss%s", target, result.durationSeconds(), reason);
        userNotificationService.create(username, "采集任务失败", content, "COLLECT_FAILURE", "tid", String.valueOf(job.getTid()));
    }
}
