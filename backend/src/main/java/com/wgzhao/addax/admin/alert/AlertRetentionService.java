package com.wgzhao.addax.admin.alert;

import com.wgzhao.addax.admin.redis.MasterElectionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;

/**
 * Deletes resolved alert events (and, by cascade, their delivery rows) after a retention window.
 *
 * <p>Alert history had no expiry at all: every firing, retry and ack stayed forever, and the
 * delivery table grew with one row per rule channel per event. Open events (FIRING/SILENCED) are
 * never touched, and an event with a delivery still PENDING/SENDING is skipped so the worker's
 * output is not deleted underneath it.</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AlertRetentionService
{
    private static final int DELETE_BATCH = 5_000;

    private final JdbcTemplate jdbcTemplate;
    private final MasterElectionService electionService;

    @Value("${alert.event-retention-days:180}")
    private int retentionDays;

    @Scheduled(cron = "${alert.event-retention-cron:0 50 3 * * *}")
    public void purgeExpiredEvents()
    {
        if (!electionService.isMaster()) {
            return;
        }
        if (retentionDays < 30) {
            log.warn("Alert retention is {} days, refusing to purge below 30 days", retentionDays);
            return;
        }
        OffsetDateTime cutoff = OffsetDateTime.now().minusDays(retentionDays);
        long deleted = 0;
        int batch;
        do {
            batch = jdbcTemplate.update("""
                delete from public.alert_event
                 where id in (
                    select e.id
                      from public.alert_event e
                     where e.resolved_at is not null
                       and e.resolved_at < ?
                       and not exists (
                            select 1 from public.alert_delivery d
                             where d.event_id = e.id
                               and d.status in ('PENDING', 'SENDING')
                       )
                     order by e.resolved_at
                     limit ?
                 )
                """, cutoff, DELETE_BATCH);
            deleted += batch;
        }
        while (batch == DELETE_BATCH);
        if (deleted > 0) {
            log.info("Purged {} resolved alert event(s) older than {}", deleted, cutoff);
        }
    }
}
