package com.wgzhao.addax.admin.audit;

import com.wgzhao.addax.admin.redis.MasterElectionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Slf4j
public class AuditMaintenanceService
{
    private static final int DELETE_BATCH = 5_000;

    private final AuditRepository auditRepository;
    private final AuditRecorder auditRecorder;
    private final JdbcTemplate jdbcTemplate;
    private final MasterElectionService electionService;
    private final PlatformTransactionManager transactionManager;

    @Value("${audit.retention-days:365}")
    private int retentionDays;

    @Scheduled(cron = "${audit.retention-cron:0 30 2 * * *}")
    public void purgeExpiredEvents()
    {
        if (!electionService.isMaster()) {
            return;
        }
        if (retentionDays < 30) {
            log.warn("Audit retention is {} days, refusing to purge below 30 days", retentionDays);
            return;
        }
        OffsetDateTime cutoff = OffsetDateTime.now().minusDays(retentionDays);
        // The purge trigger only allows deletes while addax.audit_purge is on, and that setting is
        // transaction-local. Each batch therefore gets its own short transaction; one transaction
        // over the entire retention window held locks and WAL on every node simultaneously.
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        long deleted = 0;
        int batch;
        do {
            Integer affected = transaction.execute(status -> {
                jdbcTemplate.queryForObject(
                    "select set_config('addax.audit_purge', 'on', true)",
                    String.class
                );
                return auditRepository.purgeBatchBefore(cutoff, DELETE_BATCH);
            });
            batch = affected == null ? 0 : affected;
            deleted += batch;
        }
        while (batch == DELETE_BATCH);

        if (deleted > 0) {
            auditRecorder.success("AUDIT_RETENTION_PURGED", "DATA_ACCESS", "WARNING",
                "AUDIT_EVENT", null, null, null, null,
                Map.of("cutoff", cutoff.toString(), "deleted", deleted, "retentionDays", retentionDays));
            log.info("Purged {} audit event(s) older than {}", deleted, cutoff);
        }
    }
}
