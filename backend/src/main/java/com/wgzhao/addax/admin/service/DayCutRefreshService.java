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
}
