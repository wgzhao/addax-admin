package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.dto.TaskResultDto;
import com.wgzhao.addax.admin.model.EtlJobQueue;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService;
import com.wgzhao.addax.admin.service.AlertService;
import com.wgzhao.addax.admin.service.CalendarService;
import com.wgzhao.addax.admin.service.EtlJobQueueService;
import com.wgzhao.addax.admin.service.SystemConfigService;
import com.wgzhao.addax.admin.service.TableService;
import com.wgzhao.addax.admin.service.TaskQueueManager;
import com.wgzhao.addax.admin.utils.ProcessGuard;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 采集任务队列管理器 - Master/Worker 分配模式协调器
 *
 * <p>Master（通过 Redis NX 选举）独占从 DB 队列分配任务（{@link MasterJobDispatcher}），
 * 通过 Redis pub/sub 推送给指定 worker。Worker 订阅 {@code addax:task:assign:{instanceId}} 频道，
 * 收到任务后交由 {@link WorkerJobRunner} 执行。本类负责节点生命周期、定时调度、心跳绑定与入队缓冲。</p>
 */
@Component
@Primary
@Slf4j
@RequiredArgsConstructor
public class TaskQueueManagerV2Impl
    implements TaskQueueManager, MessageListener
{
    private static final int DEFAULT_POLL_INTERVAL_SECONDS = 3;
    private static final int HEARTBEAT_INTERVAL_SECONDS = 15;

    private final AlertService alertService;
    private final TableService tableService;
    private final SystemConfigService configService;
    private final EtlJobQueueService jobQueueService;
    private final ObjectMapper objectMapper;
    private final MasterElectionService electionService;
    private final WorkerHeartbeatService heartbeatService;
    private final RedisMessageListenerContainer listenerContainer;
    private final CalendarService calendarService;
    private final MasterJobDispatcher masterJobDispatcher;
    private final WorkerJobRunner workerJobRunner;

    // Dispatch runs on its own scheduled pool. Lease recovery and the heartbeat must never queue
    // behind a slow dispatch query: heartbeat delay makes the master believe a healthy worker is
    // gone, and a delayed sweep leaves dead claims occupying queue rows.
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "etl-dispatch");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService maintenanceScheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "etl-maintenance");
        t.setDaemon(true);
        return t;
    });

    // Coalescing flag to prevent flooding dispatch on concurrent task completions
    private final AtomicBoolean dispatchScheduled = new AtomicBoolean(false);
    // Enqueues rejected while the local monitor is stopped (schema refresh) are buffered and flushed
    // when the monitor restarts. Rejecting outright silently lost scheduled fires whose 2-minute
    // misfire window could elapse during a long refresh.
    private final Deque<DeferredEnqueue> deferredEnqueues = new ConcurrentLinkedDeque<>();

    private volatile int concurrentLimit;
    private volatile boolean running = false;
    private String instanceId;
    private volatile double concurrencyWeight = 1.0;

    private volatile ScheduledFuture<?> pollFuture;
    private volatile ScheduledFuture<?> recoverFuture;
    private volatile ScheduledFuture<?> heartbeatFuture;
    private volatile ScheduledFuture<?> subscriptionRetryFuture;

    @PostConstruct
    public void init()
    {
        JobRunLease.validatePolicy();
        configService.loadConfig();
        int originalConcurrentLimit = configService.getConcurrentLimit();
        this.concurrencyWeight = configService.getNodeConcurrencyWeight();
        this.concurrentLimit = effectiveConcurrentLimit(originalConcurrentLimit, this.concurrencyWeight);
        this.instanceId = electionService.getInstanceId();

        // Bind live counters into heartbeat service so it can report accurate state
        WorkerCapacity capacity = workerJobRunner.capacity();
        heartbeatService.bind(this.concurrentLimit, this.concurrencyWeight,
            capacity.runningCounter(), capacity.sourceRunningCounters());

        // Subscribe to our personal task-assignment channel (worker side)
        if (!subscribeToAssignmentChannel()) {
            // A node that never registers its listener still heartbeats normally and would keep
            // receiving DB claims it never executes (see 0-receiver check in MasterJobDispatcher),
            // stranding jobs for the whole provisional lease — retry until the listener is added.
            log.error("Failed to subscribe to task assignment channel (instanceId={}), retrying every 30s", instanceId);
            subscriptionRetryFuture = maintenanceScheduler.scheduleWithFixedDelay(() -> {
                if (!running) {
                    return;
                }
                if (subscribeToAssignmentChannel() && subscriptionRetryFuture != null) {
                    subscriptionRetryFuture.cancel(false);
                }
            }, 30, 30, TimeUnit.SECONDS);
        }

        // Register master election callbacks
        electionService.onBecameMaster(this::onBecameMaster);
        electionService.onLostMaster(this::onLostMaster);
        // The election thread starts before this bean is initialized (initial delay 0), so a tick
        // can win master before the callback is registered. Recovery itself is lease-based and does
        // not depend on the callback, but the in-memory dispatch bookkeeping still must be reset.
        if (electionService.isMaster()) {
            onBecameMaster();
        }

        // Heartbeat files from a previous JVM can only belong to wrappers whose child must die.
        ProcessGuard.cleanupLeaseFiles();

        running = true;
        submitScheduledTasks();
        // Close the startup race: a config save that landed between the initial read and
        // running=true was skipped by the reload listener, so reconcile once more.
        refreshConcurrencyConfig();

        log.info("Task queue manager started (master-worker mode). originalConcurrentLimit={} weight={} effectiveConcurrentLimit={} instanceId={}",
            originalConcurrentLimit, concurrencyWeight, concurrentLimit, instanceId);
    }

    private static int effectiveConcurrentLimit(int originalConcurrentLimit, double weight)
    {
        return Math.max(1, (int) Math.floor(originalConcurrentLimit * weight));
    }

    @Override
    public void refreshConcurrencyConfig()
    {
        if (!running) {
            return;
        }
        try {
            int originalLimit = configService.getConcurrentLimit();
            double weight = configService.getNodeConcurrencyWeight();
            int limit = effectiveConcurrentLimit(originalLimit, weight);
            if (Double.compare(weight, this.concurrencyWeight) == 0 && limit == this.concurrentLimit) {
                return;
            }
            log.info("Concurrency config updated: originalConcurrentLimit={} weight={} effectiveConcurrentLimit={}",
                originalLimit, weight, limit);
            this.concurrencyWeight = weight;
            this.concurrentLimit = limit;
            heartbeatService.updateCapacity(limit, weight);
            // Advertise the new slots/weight immediately instead of waiting for the next heartbeat.
            heartbeatService.publishHeartbeat();
        }
        catch (Exception e) {
            log.warn("Failed to refresh concurrency config", e);
        }
    }

    private boolean subscribeToAssignmentChannel()
    {
        String channel = MasterJobDispatcher.TASK_ASSIGN_CHANNEL_PREFIX + instanceId;
        try {
            listenerContainer.addMessageListener(this, new ChannelTopic(channel));
            log.info("Subscribed to task assignment channel: {}", channel);
            return true;
        }
        catch (Exception e) {
            log.warn("Failed to subscribe to task assignment channel {}", channel, e);
            return false;
        }
    }

    private void submitScheduledTasks()
    {
        pollFuture = scheduler.scheduleWithFixedDelay(this::pollAndDispatch, 1, DEFAULT_POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
        recoverFuture = maintenanceScheduler.scheduleWithFixedDelay(this::recoverLeases,
            JobRunLease.LEASE_SWEEP_INTERVAL_SECONDS, JobRunLease.LEASE_SWEEP_INTERVAL_SECONDS, TimeUnit.SECONDS);
        heartbeatFuture = maintenanceScheduler.scheduleWithFixedDelay(heartbeatService::publishHeartbeat,
            2, HEARTBEAT_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    private void cancelScheduledTasks()
    {
        if (pollFuture != null) {
            pollFuture.cancel(false);
        }
        if (recoverFuture != null) {
            recoverFuture.cancel(false);
        }
        if (heartbeatFuture != null) {
            heartbeatFuture.cancel(false);
        }
        if (subscriptionRetryFuture != null) {
            subscriptionRetryFuture.cancel(false);
        }
    }

    // ---- Master election callbacks ----

    private void onBecameMaster()
    {
        log.info("Became master (instanceId={}) - starting dispatch loop", instanceId);
        // No orphan sweep here. A row is released only when its lease expires (see recoverLeases):
        // heartbeat/startup based release cannot distinguish a dead worker from a partitioned one,
        // and releasing a live claim is exactly how the same table used to run twice.
        masterJobDispatcher.resetState();
    }

    private void onLostMaster()
    {
        log.info("Lost master role (instanceId={}) - pausing dispatch (workers continue executing current tasks)", instanceId);
        masterJobDispatcher.resetState();
    }

    // ---- Worker: receive task assignment via Redis pub/sub ----

    @Override
    public void onMessage(@NonNull Message message, byte[] pattern)
    {
        String body = null;
        try {
            body = new String(message.getBody());
            EtlJobQueue job = objectMapper.readValue(body, EtlJobQueue.class);
            log.info("Received task assignment: jobId={} tid={}", job.getId(), job.getTid());
            workerJobRunner.submit(job, this::triggerDispatchAsync);
        }
        catch (Exception e) {
            log.error("Failed to handle task assignment message, payload={}", body, e);
        }
    }

    // ---- Scheduled loops ----

    private void pollAndDispatch()
    {
        try {
            if (!running) {
                return;
            }
            if (electionService.isMaster()) {
                masterJobDispatcher.dispatch();
            }
        }
        catch (Throwable t) {
            // Never let the fixed-delay poll die silently: an unchecked error here would otherwise
            // stop all scheduled dispatch for the process lifetime (scheduleWithFixedDelay drops the
            // task on the first thrown exception).
            log.error("Poll dispatch cycle failed, will retry next cycle", t);
        }
    }

    private void recoverLeases()
    {
        // Lease recovery mutates the shared queue, so only the master may run it.
        if (!running || !electionService.isMaster()) {
            return;
        }
        try {
            if (masterJobDispatcher.recoverExpiredLeases()) {
                triggerDispatchAsync();
            }
        }
        catch (Exception e) {
            log.warn("Lease recovery failed", e);
        }
    }

    private void triggerDispatchAsync()
    {
        if (!running || !electionService.isMaster()) {
            return;
        }
        if (!dispatchScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            scheduler.execute(() -> {
                try {
                    dispatchScheduled.set(false);
                    masterJobDispatcher.dispatch();
                }
                catch (Throwable t) {
                    log.warn("Async dispatch failed", t);
                }
            });
        }
        catch (Exception e) {
            dispatchScheduled.set(false);
            log.warn("Failed to submit async dispatch", e);
        }
    }

    @PreDestroy
    public void shutdown()
    {
        running = false;
        heartbeatService.removeHeartbeat();
        scheduler.shutdownNow();
        maintenanceScheduler.shutdownNow();
        workerJobRunner.shutdown();
        log.info("Task queue manager stopped (instanceId={})", instanceId);
    }

    // ---- TaskQueueManager interface ----

    /**
     * scanAndEnqueueEtlTasks: persists all runnable tables into the DB queue (DB-side, idempotent).
     * The pending count is not capped: dispatch capacity is enforced by worker slots and per-source
     * concurrency limits, and the unique constraint deduplicates active rows.
     * Only one node needs to do this, but it's safe if all do.
     */
    @Override
    public void scanAndEnqueueEtlTasks()
    {
        try {
            List<EtlTable> tasks = tableService.getRunnableTasks();
            if (tasks.isEmpty()) {
                return;
            }
            int enqueued = 0;
            int skipped = 0;
            for (EtlTable t : tasks) {
                try {
                    int added = jobQueueService.enqueue(t, businessDateOf(t), 100);
                    if (added > 0) {
                        enqueued++;
                    }
                    else {
                        skipped++;
                    }
                }
                catch (Exception ex) {
                    skipped++;
                    log.debug("Enqueue skipped tid={}, reason={}", t.getId(), ex.getMessage());
                }
            }
            log.info("Enqueue complete: {} added, {} skipped, {} pending in queue",
                enqueued, skipped, jobQueueService.countPending());
        }
        catch (Exception e) {
            log.error("scanAndEnqueueEtlTasks failed", e);
            alertService.sendToWeComRobot("扫描采集任务失败: " + e.getMessage());
        }
    }

    @Override
    public void stopQueueMonitor()
    {
        running = false;
        cancelScheduledTasks();
    }

    @Override
    public void startQueueMonitor()
    {
        if (running) {
            return;
        }
        running = true;
        submitScheduledTasks();
        flushDeferredEnqueues();
    }

    @Override
    public boolean addTaskToQueue(@NonNull EtlTable etlTable)
    {
        if (etlTable.getRetiredAt() != null) {
            return false;
        }
        if (!running) {
            return deferEnqueue(etlTable, null, null);
        }
        return jobQueueService.enqueue(etlTable, businessDateOf(etlTable), 100) > 0;
    }

    @Override
    public boolean addTaskToQueue(@NonNull EtlTable etlTable, String payload)
    {
        if (etlTable.getRetiredAt() != null) {
            return false;
        }
        if (!running) {
            return deferEnqueue(etlTable, null, payload);
        }
        return jobQueueService.enqueue(etlTable, businessDateOf(etlTable), 100, payload) > 0;
    }

    @Override
    public boolean addTaskToQueue(long tableId)
    {
        EtlTable table = tableService.getTable(tableId);
        return table != null && addTaskToQueue(table);
    }

    @Override
    public boolean addTaskToQueue(long tableId, String payload)
    {
        EtlTable table = tableService.getTable(tableId);
        return table != null && addTaskToQueue(table, payload);
    }

    @Override
    public boolean addFillbackTaskToQueue(EtlTable etlTable, LocalDate fillbackDate, String payload)
    {
        if (etlTable.getRetiredAt() != null) {
            return false;
        }
        if (!running) {
            return deferEnqueue(etlTable, fillbackDate, payload);
        }
        return jobQueueService.enqueue(etlTable, fillbackDate, 100, payload) > 0;
    }

    @Override
    public int clearQueue()
    {
        return jobQueueService.clearPending();
    }

    @Override
    public boolean isRefreshing()
    {
        return !running;
    }

    @Override
    public Map<String, Object> getQueueStatus()
    {
        Map<String, Object> status = new HashMap<>();
        status.put("pendingInDatabase", jobQueueService.countPending());
        status.put("runningTasks", workerJobRunner.capacity().running());
        status.put("isMaster", electionService.isMaster());
        status.put("masterInstanceId", electionService.getMasterInstanceId());
        return status;
    }

    @Override
    public TaskResultDto executeEtlTaskWithConcurrencyControl(EtlTable task)
    {
        return workerJobRunner.executeSync(task);
    }

    @Override
    public void truncateQueueExceptRunningTasksBefore(Instant createdBefore)
    {
        jobQueueService.truncateQueueExceptRunningTasksBefore(createdBefore);
    }

    /**
     * Business date a run of this table belongs to, derived from the calendar its source is configured
     * with. The global business date cannot be used: a workday or trading-day source must be stamped with
     * a date from its own calendar, and on the morning after a holiday the two differ. Fillback is the one
     * caller that passes an explicit date, because it is collecting a date that is not the current one.
     */
    private LocalDate businessDateOf(EtlTable table)
    {
        return calendarService.businessDate(table.getSourceCalendar());
    }

    private boolean deferEnqueue(EtlTable etlTable, LocalDate explicitBizDate, String payload)
    {
        log.info("Schema refresh in progress, deferring enqueue of task {} until monitor restart", etlTable.getId());
        deferredEnqueues.addLast(new DeferredEnqueue(etlTable, explicitBizDate, payload));
        return true;
    }

    private void flushDeferredEnqueues()
    {
        int flushed = 0;
        int failed = 0;
        DeferredEnqueue d;
        while ((d = deferredEnqueues.pollFirst()) != null) {
            try {
                LocalDate bizDate = d.explicitBizDate() != null ? d.explicitBizDate()
                    : businessDateOf(d.table());
                if (jobQueueService.enqueue(d.table(), bizDate, 100, d.payload()) > 0) {
                    flushed++;
                }
            }
            catch (Exception e) {
                failed++;
                log.warn("Failed to flush deferred enqueue tid={}", d.table().getId(), e);
            }
        }
        if (flushed > 0 || failed > 0) {
            log.info("Deferred enqueue flush complete: {} enqueued, {} failed", flushed, failed);
        }
    }

    /**
     * Deferred enqueue while the monitor is stopped. explicitBizDate is only set for fillbacks:
     * normal enqueues resolve the business date against the config at flush time, because the
     * daily switch may have happened while the enqueue was waiting.
     */
    private record DeferredEnqueue(EtlTable table, LocalDate explicitBizDate, String payload)
    {
    }
}
