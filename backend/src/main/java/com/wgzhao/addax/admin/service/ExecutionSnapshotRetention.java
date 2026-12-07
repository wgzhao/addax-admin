package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.redis.MasterElectionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Bounds the storage spent on executed job snapshots.
 *
 * <p>The execution rows themselves are kept: statistics, journals and logs reference them with
 * {@code on delete restrict}, so deleting history would break those links. Only the JSON payload is
 * dropped once a table has kept its most recent snapshots, which is what debugging needs.</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ExecutionSnapshotRetention
{
    private static final int CLEAR_BATCH = 5_000;

    private final JdbcTemplate jdbcTemplate;
    private final MasterElectionService electionService;

    @Value("${execution.snapshot-retention-count:30}")
    private int retentionCount;

    @Scheduled(cron = "${execution.snapshot-retention-cron:0 40 2 * * *}")
    public void purgeOldSnapshots()
    {
        if (!electionService.isMaster()) {
            return;
        }
        if (retentionCount < 1) {
            log.warn("Execution snapshot retention is {}, refusing to purge", retentionCount);
            return;
        }
        try {
            // Autocommit batches: one UPDATE over every execution row kept a long transaction and
            // its WAL alive on every node at once. The ranking is recomputed per batch because the
            // rows cleared in the previous batch no longer qualify.
            int cleared = 0;
            int batch;
            do {
                batch = jdbcTemplate.update("""
                    update public.etl_execution e
                       set job_snapshot = null
                     where e.id in (
                        select id from (
                            select id,
                                   row_number() over (partition by tid order by started_at desc, id desc) as rn
                              from public.etl_execution
                             where job_snapshot is not null
                        ) ranked
                        where rn > ?
                        limit ?
                     )
                    """, retentionCount, CLEAR_BATCH);
                cleared += batch;
            }
            while (batch == CLEAR_BATCH);
            if (cleared > 0) {
                log.info("Cleared {} execution job snapshot(s) beyond the newest {} per table",
                    cleared, retentionCount);
            }
        }
        catch (Exception e) {
            log.warn("Failed to purge old execution job snapshots", e);
        }
    }
}
