package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.model.EtlJobQueue;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.repository.EtlJobQueueRepo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EtlJobQueueServiceTest
{
    private JdbcTemplate jdbcTemplate;
    private EtlJobQueueRepo jobRepo;
    private EtlJobQueueService service;

    @BeforeEach
    void setUp()
    {
        jdbcTemplate = mock(JdbcTemplate.class);
        jobRepo = mock(EtlJobQueueRepo.class);
        service = new EtlJobQueueService(jdbcTemplate, jobRepo);
    }

    @Test
    void enqueueDefaultsRetryCountToThreeAndUsesConflictDedupSql()
    {
        EtlTable table = new EtlTable();
        table.setId(42L);
        table.setTargetOptions(new ObjectMapper().readTree("{\"hdfs\":{\"partName\":\"logdate\"}}"));
        table.setRetryCnt(null);
        LocalDate bizDate = LocalDate.of(2026, 12, 15);
        when(jdbcTemplate.update(anyString(), eq(42L), eq(bizDate), eq("logdate"), eq(5), eq(3), eq(null)))
            .thenReturn(1);

        int inserted = service.enqueue(table, bizDate, 5);

        assertEquals(1, inserted);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).update(sqlCaptor.capture(), eq(42L), eq(bizDate), eq("logdate"), eq(5), eq(3), eq(null));
        assertTrue(sqlCaptor.getValue().contains("ON CONFLICT (tid, biz_date)"));
    }

    @Test
    void failOrRescheduleRequeuesWithBackoffWhenAttemptsRemainAndTruncatesLongError()
    {
        EtlJobQueue job = new EtlJobQueue();
        job.setId(10L);
        job.setAttempts(1);
        job.setMaxAttempts(3);
        String oversizedError = "e".repeat(4500);

        service.failOrReschedule(job, oversizedError, Duration.ofSeconds(60), "worker-1");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> errCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).update(
            sqlCaptor.capture(), eq("60 seconds"), errCaptor.capture(), eq(10L), eq("worker-1"));
        assertTrue(sqlCaptor.getValue().contains("SET status='pending'"));
        assertTrue(sqlCaptor.getValue().contains("WHERE id=? AND status='running' AND claimed_by=?"));
        assertEquals(4000, errCaptor.getValue().length());
    }

    @Test
    void failOrRescheduleMarksFailedWhenAttemptsExhausted()
    {
        EtlJobQueue job = new EtlJobQueue();
        job.setId(11L);
        job.setAttempts(3);
        job.setMaxAttempts(3);

        service.failOrReschedule(job, null, Duration.ofSeconds(120), "worker-2");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> errCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).update(sqlCaptor.capture(), errCaptor.capture(), eq(11L), eq("worker-2"));
        assertTrue(sqlCaptor.getValue().contains("SET status='failed'"));
        assertTrue(sqlCaptor.getValue().contains("WHERE id=? AND status='running' AND claimed_by=?"));
        assertNull(errCaptor.getValue());
    }

    @Test
    void releaseClaimGuardsProvisionalLeaseAndRollsBackAttemptCount()
    {
        service.releaseClaim(25L, 2, "worker-dead", 20);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).update(
            sqlCaptor.capture(), eq("2 seconds"), eq(25L), eq("worker-dead"), eq("20 seconds"));
        assertTrue(sqlCaptor.getValue().contains("attempts = case when attempts > 0 then attempts - 1 else 0 end"));
        assertTrue(sqlCaptor.getValue().contains("lease_until < now() + ?::interval"));
    }

    @Test
    void renewLeaseReflectsOwnershipCheckResult()
    {
        when(jdbcTemplate.update(anyString(), eq("120 seconds"), eq(30L), eq("worker-1"))).thenReturn(1);
        when(jdbcTemplate.update(anyString(), eq("120 seconds"), eq(30L), eq("worker-stale"))).thenReturn(0);

        assertTrue(service.renewLease(30L, "worker-1", 120));
        assertFalse(service.renewLease(30L, "worker-stale", 120));
    }

    @Test
    void isRunningHandlesNullZeroAndPositiveCounts()
    {
        assertFalse(service.isRunning(null));

        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(1L))).thenReturn(1);
        when(jdbcTemplate.queryForObject(anyString(), eq(Integer.class), eq(2L))).thenReturn(0);

        assertTrue(service.isRunning(1L));
        assertFalse(service.isRunning(2L));
    }

    @Test
    @SuppressWarnings("unchecked")
    void peekPendingJobsClampsNonPositiveLimitToOne()
    {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(1))).thenReturn(List.of());

        assertEquals(List.of(), service.peekPendingJobs(0));
        verify(jdbcTemplate).query(anyString(), any(RowMapper.class), eq(1));
    }

    @Test
    void truncateQueueExceptRunningTasksBeforePreservesRunningAndPayloadedPendingRows()
    {
        Instant cutoff = Instant.parse("2026-12-15T16:30:00Z");

        service.truncateQueueExceptRunningTasksBefore(cutoff);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).update(sqlCaptor.capture(), eq(Timestamp.from(cutoff)));
        assertTrue(sqlCaptor.getValue().contains("status <> 'running'"));
        assertTrue(sqlCaptor.getValue().contains("NOT (status = 'pending' AND payload IS NOT NULL)"));
    }
}
