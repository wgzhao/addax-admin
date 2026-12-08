package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.common.Constants;
import com.wgzhao.addax.admin.dto.DayCutOutcome;
import com.wgzhao.addax.admin.dto.TableRefreshStats;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.redis.RedisLockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Orchestrates the daily business day-cut refresh: acquires the cluster-wide lock on the master,
 * pauses queue dispatch, closes the previous day's batch report, resets table flags, reloads
 * configuration, refreshes table schemas/resources, truncates stale queue rows, and reports the
 * outcome to {@link DayCutAlerter}.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class DayCutRefreshService
{
    private final TaskQueueManager queueManager;
    private final TableService tableService;
    private final SystemConfigService configService;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedisLockService redisLockService;
    private final MasterElectionService electionService;
    private final DayCutAlerter dayCutAlerter;
    private final DailyBatchService dailyBatchService;

    /**
     * Execute the daily parameter update and schema refresh under a master-only cluster lock.
     *
     * <p>Returns the run's outcome instead of swallowing it so callers (scheduled trigger,
     * manual endpoint, and {@link DayCutAlerter}) can distinguish skipped, failed, timed-out,
     * and successful runs.</p>
     */
    public DayCutOutcome runDayCutRefresh()
    {
        LocalDate bizDate = LocalDate.now();
        Instant startedAt = Instant.now();
        int timeout = configService.getSchemaRefreshTimeoutSeconds();
        log.info("Starting day-cut refresh: bizDate={}, timeout={}s, instanceId={}",
            bizDate, timeout, electionService.getInstanceId());

        // Schema refresh mutates shared state (flags, queue truncation). It may be triggered from
        // several places (master cron, manual endpoint), so gate on the master role first and then
        // take a real cluster-wide Redis lock.
        if (!electionService.isMaster()) {
            log.warn("Day-cut refresh ignored: node is not master (instanceId={})", electionService.getInstanceId());
            return DayCutOutcome.skipped(bizDate, startedAt, timeout, DayCutOutcome.SKIP_NOT_MASTER);
        }
        String lockToken = redisLockService.tryLock(Constants.SCHEMA_REFRESH_LOCK_KEY, Duration.ofSeconds(timeout + 60L));
        if (lockToken == null) {
            log.warn("Day-cut refresh skipped: lock {} is already held", Constants.SCHEMA_REFRESH_LOCK_KEY);
            return DayCutOutcome.skipped(bizDate, startedAt, timeout, DayCutOutcome.SKIP_IN_PROGRESS);
        }
        // Cutoff for queue cleanup below: rows created after this instant (including enqueues made
        // by other nodes while this refresh runs) must survive the truncation.
        Instant refreshStartedAt = Instant.now();
        log.info("Acquired schema refresh lock {}; pausing new dispatches while refreshing schema (bizDate={})",
            Constants.SCHEMA_REFRESH_LOCK_KEY, bizDate);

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
                long elapsedMs = System.currentTimeMillis() - startedAt.toEpochMilli();
                log.info("Day-cut refresh completed: bizDate={}, resetTables={}, elapsedMs={}",
                    bizDate, resetTables.get(), elapsedMs);
                markerWritten = markSchemaRefreshDone();
            }
            catch (TimeoutException te) {
                timedOut = true;
                error = "刷新超过 " + timeout + " 秒仍未完成，已中止";
                log.error("Day-cut refresh timed out after {}s at stage {} (bizDate={}); cancelling and releasing lock",
                    timeout, stage.get(), bizDate);
                // try to cancel the running task
                future.cancel(true);
            }
            catch (ExecutionException ee) {
                Throwable cause = ee.getCause() == null ? ee : ee.getCause();
                error = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
                log.error("Day-cut refresh failed at stage {} (bizDate={})", stage.get(), bizDate, cause);
            }
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                error = "刷新被中断";
                log.warn("Day-cut refresh interrupted at stage {} (bizDate={})", stage.get(), bizDate);
            }
        }
        catch (Exception e) {
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.error("Unexpected error during day-cut refresh at stage {} (bizDate={})", stage.get(), bizDate, e);
        }
        finally {
            // Always restart the queue monitor and release the lock if we acquired it
            try {
                queueManager.startQueueMonitor();
                queueMonitorRestarted = true;
            }
            catch (Exception e) {
                log.warn("Failed to restart queue monitor after day-cut refresh", e);
            }

            redisLockService.release(Constants.SCHEMA_REFRESH_LOCK_KEY, lockToken);
            log.info("Released schema refresh lock {}; queueMonitorRestarted={}",
                Constants.SCHEMA_REFRESH_LOCK_KEY, queueMonitorRestarted);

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
}
