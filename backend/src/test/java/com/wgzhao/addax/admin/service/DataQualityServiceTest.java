package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.common.FailureStage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataQualityServiceTest
{
    private JdbcTemplate jdbcTemplate;
    private FailureRecorder failureRecorder;
    private DataQualityService service;

    @BeforeEach
    void setUp()
    {
        jdbcTemplate = mock(JdbcTemplate.class);
        failureRecorder = mock(FailureRecorder.class);
        service = new DataQualityService(jdbcTemplate, failureRecorder);
    }

    @Test
    void checkRowCountDriftSkipsWhenNoNonZeroBaselineExists()
    {
        LocalDate bizDate = LocalDate.of(2026, 12, 15);
        stubBaseline(10L, bizDate, List.of());

        service.checkRowCountDrift(10L, 100L, bizDate, 0L);

        verify(failureRecorder, never()).record(any(Long.class), anyString(), any());
    }

    @Test
    void checkRowCountDriftFlagsZeroRowsAsEmptyCollection()
    {
        LocalDate bizDate = LocalDate.of(2026, 12, 15);
        stubBaseline(11L, bizDate, List.of(1000L, 1200L, 800L));

        service.checkRowCountDrift(11L, 101L, bizDate, 0L);

        ArgumentCaptor<String> msgCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<FailureEvidence> evidenceCaptor = ArgumentCaptor.forClass(FailureEvidence.class);
        verify(failureRecorder).record(eq(11L), msgCaptor.capture(), evidenceCaptor.capture());

        assertTrue(msgCaptor.getValue().contains("疑似空采"));
        assertTrue(msgCaptor.getValue().contains("近 3 天基线均值 1000 行"));
        assertEquals(101L, evidenceCaptor.getValue().executionId());
        assertEquals(FailureStage.DATA_QUALITY, evidenceCaptor.getValue().stage());
        assertEquals("RowCountDrift", evidenceCaptor.getValue().errorClass());
        assertEquals(bizDate, evidenceCaptor.getValue().bizDate());
    }

    @Test
    void checkRowCountDriftFlagsStrictDropBelowFivePercentBoundary()
    {
        LocalDate bizDate = LocalDate.of(2026, 12, 15);
        // Baseline average is 1000; 5% threshold is 50.
        stubBaseline(12L, bizDate, List.of(1000L, 1000L));

        // Exactly at 5% boundary (50 rows) must NOT trigger a false-positive drift failure.
        service.checkRowCountDrift(12L, 102L, bizDate, 50L);
        verify(failureRecorder, never()).record(any(Long.class), anyString(), any());

        // One row below 5% boundary (49 rows) must flag probable missed collection.
        service.checkRowCountDrift(12L, 103L, bizDate, 49L);

        ArgumentCaptor<String> msgCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<FailureEvidence> evidenceCaptor = ArgumentCaptor.forClass(FailureEvidence.class);
        verify(failureRecorder).record(eq(12L), msgCaptor.capture(), evidenceCaptor.capture());

        assertTrue(msgCaptor.getValue().contains("疑似漏采"));
        assertTrue(msgCaptor.getValue().contains("5%"));
        assertEquals(103L, evidenceCaptor.getValue().executionId());
        assertEquals(FailureStage.DATA_QUALITY, evidenceCaptor.getValue().stage());
        assertEquals("RowCountDrift", evidenceCaptor.getValue().errorClass());
        assertEquals(bizDate, evidenceCaptor.getValue().bizDate());
    }

    @Test
    void checkRowCountDriftAllowsNormalDailyVolumeFluctuation()
    {
        LocalDate bizDate = LocalDate.of(2026, 12, 15);
        stubBaseline(13L, bizDate, List.of(10_000L, 9_500L, 10_500L, 10_000L));

        service.checkRowCountDrift(13L, 104L, bizDate, 600L);

        verify(failureRecorder, never()).record(any(Long.class), anyString(), any());
    }

    @Test
    void checkRowCountDriftTreatsNegativeRowCountAsEmptyCollection()
    {
        LocalDate bizDate = LocalDate.of(2026, 12, 15);
        stubBaseline(14L, bizDate, List.of(500L));

        service.checkRowCountDrift(14L, 105L, bizDate, -1L);

        ArgumentCaptor<String> msgCaptor = ArgumentCaptor.forClass(String.class);
        verify(failureRecorder).record(eq(14L), msgCaptor.capture(), any(FailureEvidence.class));
        assertTrue(msgCaptor.getValue().contains("疑似空采"));
    }

    @SuppressWarnings("unchecked")
    private void stubBaseline(long tid, LocalDate bizDate, List<Long> history)
    {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(tid), eq(bizDate), eq(7)))
            .thenReturn(history);
    }
}
