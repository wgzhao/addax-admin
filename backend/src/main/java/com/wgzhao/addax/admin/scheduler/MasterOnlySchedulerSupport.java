package com.wgzhao.addax.admin.scheduler;

import com.wgzhao.addax.admin.redis.MasterElectionService;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;

import java.util.concurrent.ScheduledFuture;

/**
 * Shared master-election lifecycle wiring for schedulers that must only run on the cluster master.
 *
 * <p>Registers {@code onBecameMaster}/{@code onLostMaster} hooks in {@link PostConstruct}, guards
 * against an election tick that completed before {@code @PostConstruct} ran, and cancels active
 * schedules on container shutdown.</p>
 */
@Slf4j
public abstract class MasterOnlySchedulerSupport
    implements DisposableBean
{
    protected final MasterElectionService electionService;

    protected MasterOnlySchedulerSupport(MasterElectionService electionService)
    {
        this.electionService = electionService;
    }

    @PostConstruct
    public final void initMasterLifecycle()
    {
        electionService.onBecameMaster(() -> {
            log.info("Became master — starting {}", schedulerName());
            onBecameMaster();
        });
        electionService.onLostMaster(() -> {
            log.info("Lost master — stopping {}", schedulerName());
            onLostMaster();
        });
        // Guard against the election tick firing before this @PostConstruct ran
        if (electionService.isMaster()) {
            onBecameMaster();
        }
    }

    protected boolean isMaster()
    {
        return electionService.isMaster();
    }

    protected abstract String schedulerName();

    protected abstract void onBecameMaster();

    protected abstract void onLostMaster();

    @Override
    public void destroy()
    {
        onLostMaster();
    }

    protected static void cancelQuietly(ScheduledFuture<?> future)
    {
        if (future != null) {
            future.cancel(false);
        }
    }
}
