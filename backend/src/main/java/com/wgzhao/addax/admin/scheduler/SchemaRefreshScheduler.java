package com.wgzhao.addax.admin.scheduler;

import com.wgzhao.addax.admin.common.Constants;
import com.wgzhao.addax.admin.dto.DayCutOutcome;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.service.DayCutRefreshService;
import com.wgzhao.addax.admin.service.DictService;
import com.wgzhao.addax.admin.service.SystemConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalTime;
import java.util.concurrent.ScheduledFuture;

/**
 * 每天在切日时间触发一次，进行表结构刷新。仅 master 节点注册定时任务；failover 后新 master 重新注册。
 */
@Component
@Slf4j
public class SchemaRefreshScheduler
    extends MasterOnlySchedulerSupport
{
    private final TaskScheduler taskScheduler;
    private final DictService dictService;
    private final SystemConfigService configService;
    private final DayCutRefreshService dayCutRefreshService;
    private final StringRedisTemplate stringRedisTemplate;

    private volatile ScheduledFuture<?> scheduledFuture;
    // Guards the one-shot 5-minute retry after a failed refresh: never retry-storm the refresh
    // (each attempt stops/restarts the queue monitor cluster-wide).
    private volatile boolean retryScheduled;

    public SchemaRefreshScheduler(TaskScheduler taskScheduler, DictService dictService,
        SystemConfigService configService, DayCutRefreshService dayCutRefreshService,
        MasterElectionService electionService, StringRedisTemplate stringRedisTemplate)
    {
        super(electionService);
        this.taskScheduler = taskScheduler;
        this.dictService = dictService;
        this.configService = configService;
        this.dayCutRefreshService = dayCutRefreshService;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    protected String schedulerName()
    {
        return "schema refresh cron";
    }

    @Override
    protected void onBecameMaster()
    {
        scheduleInternal();
        maybeCatchUpRefresh();
    }

    @Override
    protected void onLostMaster()
    {
        cancelInternal();
    }

    private synchronized void scheduleInternal()
    {
        LocalTime switchTime = dictService.getSwitchTimeAsTime();
        String cron = toCron(switchTime);
        log.info("Scheduling schema refresh at {} (cron: {})", switchTime, cron);
        cancelInternal();
        scheduledFuture = taskScheduler.schedule(this::runRefresh, new CronTrigger(cron));
    }

    /**
     * Public API for controllers/services: reschedule after SWITCH_TIME is changed.
     * No-op on worker nodes.
     */
    public synchronized void reschedule()
    {
        if (!electionService.isMaster()) {
            log.debug("reschedule() ignored on non-master node");
            return;
        }
        log.info("Rescheduling schema refresh trigger due to switch time update");
        scheduleInternal();
    }

    private void cancelInternal()
    {
        cancelQuietly(this.scheduledFuture);
        this.scheduledFuture = null;
    }

    private String toCron(LocalTime time)
    {
        return String.format("0 %d %d * * *", time.getMinute(), time.getHour());
    }

    public void runRefresh()
    {
        log.info("Schema refresh triggered");
        try {
            DayCutOutcome outcome = dayCutRefreshService.runDayCutRefresh();
            if (outcome.skipped()) {
                // Another run holds the lock or this node lost the master role mid-flight;
                // a retry would only collide with the run that is already in progress.
                log.info("Schema refresh skipped: bizDate={}, reason={}", outcome.bizDate(), outcome.logSkipReason());
                return;
            }
            if (outcome.success()) {
                log.info("Schema refresh finished: bizDate={}, durationMs={}", outcome.bizDate(), outcome.durationMs());
                retryScheduled = false;
                return;
            }
            log.error("Schema refresh failed: bizDate={}, stage={}, timedOut={}, durationMs={}",
                outcome.bizDate(), outcome.stage(), outcome.timedOut(), outcome.durationMs());
            scheduleRetry();
        }
        catch (Exception e) {
            log.error("Schema refresh failed", e);
            scheduleRetry();
        }
    }

    /**
     * One-shot retry 5 minutes after a failed refresh. A single retry only: repeated attempts would
     * stop/restart the queue monitor repeatedly. updateParams itself takes the cluster refresh lock,
     * so a concurrent trigger (daily cron, another retry) is skipped rather than duplicated.
     */
    private void scheduleRetry()
    {
        if (retryScheduled) {
            return;
        }
        retryScheduled = true;
        taskScheduler.schedule(() -> {
            if (electionService.isMaster()) {
                log.warn("Retrying schema refresh after earlier failure");
                runRefresh();
            }
        }, Instant.now().plusSeconds(300));
    }

    /**
     * If the business switch time has already passed for today but no successful refresh is recorded
     * (master down across the switch, cron never fired, refresh failed without retry), run one
     * immediately — otherwise the whole business date silently stays uncollected until the next day.
     */
    private void maybeCatchUpRefresh()
    {
        try {
            LocalTime switchTime = dictService.getSwitchTimeAsTime();
            if (LocalTime.now().isBefore(switchTime)) {
                log.debug("Catch-up refresh not needed: switch time {} not reached yet", switchTime);
                return;
            }
            // A successful refresh writes the marker under the business date it activated, which is
            // the calendar date of the switch day (config load inside updateParams flips it).
            String doneKey = Constants.SCHEMA_REFRESH_DONE_KEY_PREFIX + configService.getBizDate();
            if (Boolean.TRUE.equals(stringRedisTemplate.hasKey(doneKey))) {
                log.info("Schema refresh already completed ({}), skipping catch-up", doneKey);
                return;
            }
            log.warn("No successful schema refresh recorded for today ({}), scheduling catch-up", doneKey);
            taskScheduler.schedule(() -> {
                if (electionService.isMaster()) {
                    runRefresh();
                }
            }, Instant.now().plusSeconds(5));
        }
        catch (Exception e) {
            log.warn("Schema refresh catch-up check failed", e);
        }
    }
}
