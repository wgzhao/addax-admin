package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.dto.AddaxLogDto;
import com.wgzhao.addax.admin.dto.AddaxLogSummaryDto;
import com.wgzhao.addax.admin.model.AddaxLog;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.repository.AddaxLogRepo;
import jakarta.transaction.Transactional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Async;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

@Service
@Slf4j
public class AddaxLogService
{
    private static final int CLEANUP_BATCH = 5_000;

    private final AddaxLogRepo addaxLogRepo;
    private final JdbcTemplate jdbcTemplate;
    private final MasterElectionService electionService;
    private final int retentionDays;

    public AddaxLogService(AddaxLogRepo addaxLogRepo, JdbcTemplate jdbcTemplate,
        MasterElectionService electionService,
        @Value("${ADDAX_LOG_RETENTION_DAYS:180}") int retentionDays)
    {
        this.addaxLogRepo = addaxLogRepo;
        this.jdbcTemplate = jdbcTemplate;
        this.electionService = electionService;
        this.retentionDays = retentionDays;
    }

    public Long insertLog(long tid, String message)
    {
        return insertLog(tid, null, message);
    }

    /**
     * @return the stored log id, so a failure fact can point at the exact run's output
     */
    public Long insertLog(long tid, Long executionId, String message)
    {
        AddaxLog addaxLog = new AddaxLog();
        addaxLog.setTid(tid);
        addaxLog.setExecutionId(executionId);
        // PostgreSQL text cannot store NUL (0x00); source data or a torn log file
        // may smuggle it in, so strip it at the persistence boundary
        addaxLog.setLog(message == null ? null : message.replace("\u0000", ""));
        addaxLog.setRunDate(LocalDate.now());
        addaxLog.setRunAt(LocalDateTime.now());
        return addaxLogRepo.save(addaxLog).getId();
    }

    public String getLogContent(long id)
    {
        return addaxLogRepo.findLogById(id);
    }

    public List<AddaxLogDto> getLogEntry(String tid)
    {
        return addaxLogRepo.findLogEntry(tid);
    }

    /**
     * @param allowedSourceIds null means every source; an empty set returns an empty page without
     *                         touching the database.
     */
    public Page<AddaxLogSummaryDto> listWithPage(int page, int pageSize, java.util.Collection<Integer> allowedSourceIds)
    {
        Pageable pageRequest = PageRequest.of(page, pageSize);
        if (allowedSourceIds == null) {
            return addaxLogRepo.findSummaryByOrderByIdDesc(pageRequest);
        }
        if (allowedSourceIds.isEmpty()) {
            return Page.empty(pageRequest);
        }
        return addaxLogRepo.findSummaryBySourceIds(allowedSourceIds, pageRequest);
    }

    public Long findTidById(long id)
    {
        return addaxLogRepo.findTidById(id);
    }

    @Async
    @Transactional
    public void cleanupLogsBefore(LocalDate before) {
        addaxLogRepo.deleteByRunAtBefore(before);
    }

    /**
     * Raw Addax output is large and has a shorter lifecycle than execution facts.
     *
     * <p>Deletion runs in autocommit batches and only on the master. One statement over all expired
     * text rows held a huge transaction (and its vacuum debt) on every node at the same hour.</p>
     */
    @Scheduled(cron = "${addax.log.cleanup-cron:0 15 3 * * *}")
    public void cleanupExpiredLogs()
    {
        if (!electionService.isMaster()) {
            return;
        }
        LocalDate before = LocalDate.now().minusDays(Math.max(retentionDays, 1));
        long deleted = 0;
        int batch;
        do {
            batch = jdbcTemplate.update("""
                delete from public.addax_log
                 where id in (
                    select id from public.addax_log
                     where run_date < ?
                     order by id
                     limit ?
                 )
                """, before, CLEANUP_BATCH);
            deleted += batch;
        }
        while (batch == CLEANUP_BATCH);
        if (deleted > 0) {
            log.info("Purged {} addax log row(s) older than {}", deleted, before);
        }
    }
}
