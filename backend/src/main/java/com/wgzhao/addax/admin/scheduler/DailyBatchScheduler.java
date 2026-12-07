package com.wgzhao.addax.admin.scheduler;

import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.service.DailyBatchService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ScheduledFuture;

/**
 * Publishes the once-a-day "batch finished" summary. Master-only: exactly one node
 * may decide a business date is done, and the Redis marker in the service makes a
 * failover in the middle of the check harmless.
 *
 * <p>One-minute granularity is deliberate: the aggregate query is cheap, and a
 * faster tick would only race the last retry's backoff without changing the fact.</p>
 */
@Component
@Slf4j
public class DailyBatchScheduler
    extends MasterOnlySchedulerSupport
{
    private static final Duration TICK = Duration.ofSeconds(60);

    private final TaskScheduler taskScheduler;
    private final DailyBatchService batchService;

    private volatile ScheduledFuture<?> future;

    public DailyBatchScheduler(TaskScheduler taskScheduler, MasterElectionService electionService,
        DailyBatchService batchService)
    {
        super(electionService);
        this.taskScheduler = taskScheduler;
        this.batchService = batchService;
    }

    @Override
    protected String schedulerName()
    {
        return "daily batch completion check";
    }

    @Override
    protected synchronized void onBecameMaster()
    {
        if (future != null && !future.isCancelled()) {
            return;
        }
        future = taskScheduler.scheduleWithFixedDelay(this::tick, TICK);
    }

    @Override
    protected synchronized void onLostMaster()
    {
        cancelQuietly(future);
        future = null;
    }

    private void tick()
    {
        if (!isMaster()) {
            return;
        }
        try {
            batchService.checkCurrentPeriod();
        }
        catch (Exception e) {
            log.error("Daily batch completion check failed", e);
        }
    }
}
