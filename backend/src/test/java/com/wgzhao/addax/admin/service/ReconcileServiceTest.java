package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.common.FailureStage;
import com.wgzhao.addax.admin.model.EtlReconcile;
import com.wgzhao.addax.admin.repository.EtlReconcileRepo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReconcileServiceTest
{
    private EtlReconcileRepo reconcileRepo;
    private FailureRecorder failureRecorder;
    private JdbcTemplate jdbcTemplate;
    private ReconcileService service;

    @BeforeEach
    void setUp()
    {
        reconcileRepo = mock(EtlReconcileRepo.class);
        failureRecorder = mock(FailureRecorder.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        service = new ReconcileService(reconcileRepo, failureRecorder, jdbcTemplate);
    }

    @Test
    void reconcilePassesWhenZeroErrorRecordsAndDoesNotRecordFailure()
    {
        LocalDate bizDate = LocalDate.of(2026, 12, 15);

        EtlReconcile result = service.reconcile(101L, 500L, bizDate, 12500L, 0L);

        assertEquals(ReconcileService.PASS, result.getStatus());
        assertEquals(101L, result.getTid());
        assertEquals(500L, result.getExecutionId());
        assertEquals(bizDate, result.getBizDate());
        assertEquals(12500L, result.getSourceRows());
        assertEquals(12500L, result.getTargetRows());
        assertEquals(0L, result.getDiff());
        assertEquals(ReconcileService.DEFAULT_TOLERANCE, result.getTolerance());
        assertNull(result.getMessage());

        verify(reconcileRepo).save(result);
        verify(failureRecorder, never()).record(any(Long.class), anyString(), any());
    }

    @Test
    void reconcilePassesWhenBothReadAndErrorAreZero()
    {
        LocalDate bizDate = LocalDate.of(2026, 12, 15);

        EtlReconcile result = service.reconcile(102L, 501L, bizDate, 0L, 0L);

        assertEquals(ReconcileService.PASS, result.getStatus());
        assertEquals(0L, result.getSourceRows());
        assertEquals(0L, result.getTargetRows());
        assertEquals(0L, result.getDiff());
        verify(failureRecorder, never()).record(any(Long.class), anyString(), any());
    }

    @Test
    void reconcileFailsWhenErrorRecordsExceedToleranceAndRecordsFailureEvidence()
    {
        LocalDate bizDate = LocalDate.of(2026, 12, 15);

        EtlReconcile result = service.reconcile(103L, 502L, bizDate, 1000L, 7L);

        assertEquals(ReconcileService.FAIL, result.getStatus());
        assertEquals(1000L, result.getSourceRows());
        assertEquals(993L, result.getTargetRows());
        assertEquals(7L, result.getDiff());
        assertNotNull(result.getMessage());
        assertTrue(result.getMessage().contains("1000"));
        assertTrue(result.getMessage().contains("993"));
        assertTrue(result.getMessage().contains("7"));

        verify(reconcileRepo).save(result);
        ArgumentCaptor<FailureEvidence> evidenceCaptor = ArgumentCaptor.forClass(FailureEvidence.class);
        verify(failureRecorder).record(eq(103L), eq(result.getMessage()), evidenceCaptor.capture());

        FailureEvidence evidence = evidenceCaptor.getValue();
        assertEquals(502L, evidence.executionId());
        assertEquals(FailureStage.RECONCILE, evidence.stage());
        assertEquals("ReconcileMismatch", evidence.errorClass());
        assertEquals(bizDate, evidence.bizDate());
    }

    @Test
    void reconcileClampsTargetRowsToZeroWhenErrorsExceedReadCount()
    {
        LocalDate bizDate = LocalDate.of(2026, 12, 15);

        EtlReconcile result = service.reconcile(104L, 503L, bizDate, 5L, 8L);

        assertEquals(ReconcileService.FAIL, result.getStatus());
        assertEquals(5L, result.getSourceRows());
        assertEquals(0L, result.getTargetRows());
        assertEquals(8L, result.getDiff());
    }

    @Test
    void reconcileFromStatisticReturnsNullWhenNoRowOrMissingMetrics()
    {
        LocalDate bizDate = LocalDate.of(2026, 12, 15);
        when(jdbcTemplate.queryForList(anyString(), eq(200L), eq(bizDate))).thenReturn(List.of());

        assertNull(service.reconcileFromStatistic(200L, bizDate));

        Map<String, Object> missingError = new HashMap<>();
        missingError.put("total_recs", 100L);
        missingError.put("total_errors", null);
        missingError.put("execution_id", 99L);
        when(jdbcTemplate.queryForList(anyString(), eq(201L), eq(bizDate))).thenReturn(List.of(missingError));

        assertNull(service.reconcileFromStatistic(201L, bizDate));
        verify(reconcileRepo, never()).save(any());
    }

    @Test
    void reconcileFromStatisticDelegatesNumericTypesAndPreservesExecutionId()
    {
        LocalDate bizDate = LocalDate.of(2026, 12, 15);
        Map<String, Object> row = Map.of(
            "total_recs", BigDecimal.valueOf(500),
            "total_errors", 3,
            "execution_id", 777L
        );
        when(jdbcTemplate.queryForList(anyString(), eq(202L), eq(bizDate))).thenReturn(List.of(row));

        EtlReconcile result = service.reconcileFromStatistic(202L, bizDate);

        assertNotNull(result);
        assertEquals(ReconcileService.FAIL, result.getStatus());
        assertEquals(777L, result.getExecutionId());
        assertEquals(500L, result.getSourceRows());
        assertEquals(497L, result.getTargetRows());
        assertEquals(3L, result.getDiff());
        verify(reconcileRepo).save(result);
        verify(failureRecorder).record(eq(202L), eq(result.getMessage()), any(FailureEvidence.class));
    }
}
