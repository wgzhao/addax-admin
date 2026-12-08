package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.common.Constants;
import com.wgzhao.addax.admin.dto.AddaxReportDto;
import com.wgzhao.addax.admin.model.EtlExecution;
import com.wgzhao.addax.admin.model.EtlStatistic;
import com.wgzhao.addax.admin.model.EtlTable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JobReportServiceTest
{
    private StatService statService;
    private EtlExecutionService executionService;
    private TableService tableService;
    private CalendarService calendarService;
    private ReconcileService reconcileService;
    private DataQualityService dataQualityService;
    private CollectionSignalService collectionSignalService;
    private EtlJobQueueService jobQueueService;
    private JobReportTokenService jobReportTokenService;
    private JobReportService service;

    @BeforeEach
    void setUp()
    {
        statService = mock(StatService.class);
        executionService = mock(EtlExecutionService.class);
        tableService = mock(TableService.class);
        calendarService = mock(CalendarService.class);
        reconcileService = mock(ReconcileService.class);
        dataQualityService = mock(DataQualityService.class);
        collectionSignalService = mock(CollectionSignalService.class);
        jobQueueService = mock(EtlJobQueueService.class);
        jobReportTokenService = mock(JobReportTokenService.class);
        service = new JobReportService(
            statService,
            executionService,
            tableService,
            calendarService,
            reconcileService,
            dataQualityService,
            collectionSignalService,
            jobQueueService,
            jobReportTokenService
        );
    }

    @Test
    void parseReportJobNameHandlesProductionSmokeAndInvalidFormats()
    {
        JobReportService.ReportJobName prod = JobReportService.parseReportJobName("42:1001:secret-tok");
        assertNotNull(prod);
        assertEquals(42L, prod.tid());
        assertEquals(1001L, prod.executionId());
        assertEquals("secret-tok", prod.token());

        JobReportService.ReportJobName smoke = JobReportService.parseReportJobName("-1:smoke-tok");
        assertNotNull(smoke);
        assertEquals(-1L, smoke.tid());
        assertNull(smoke.executionId());
        assertEquals("smoke-tok", smoke.token());

        assertNull(JobReportService.parseReportJobName(null));
        assertNull(JobReportService.parseReportJobName("   "));
        assertNull(JobReportService.parseReportJobName("42"));
        assertNull(JobReportService.parseReportJobName("bad:1001:tok"));
        assertNull(JobReportService.parseReportJobName("42:bad:tok"));
    }

    @Test
    void handleReportSavesStatisticAndTriggersDownstreamHooks()
    {
        LocalDate bizDate = LocalDate.of(2026, 12, 7);
        EtlExecution execution = new EtlExecution();
        execution.setId(55L);
        execution.setTid(10L);
        execution.setBizDate(bizDate);
        execution.setReportToken("valid-token");
        execution.setStartedAt(LocalDateTime.now().minusMinutes(5));

        when(executionService.findReportTarget(55L, 10L)).thenReturn(Optional.of(execution));
        when(tableService.getTable(10L)).thenReturn(new EtlTable());
        when(executionService.claimReport(55L)).thenReturn(true);
        when(statService.saveOrUpdate(any(EtlStatistic.class))).thenReturn(true);

        AddaxReportDto dto = new AddaxReportDto(
            "10:55:valid-token", 1700000000L, 1700000010L, 10L, 10240L, 1024L, 100L, 1000L, 2L);

        assertTrue(service.handleReport(dto));
        verify(statService).saveOrUpdate(any(EtlStatistic.class));
        verify(reconcileService).reconcile(10L, 55L, bizDate, 1000L, 2L);
        verify(dataQualityService).checkRowCountDrift(10L, 55L, bizDate, 1000L);
        verify(collectionSignalService).signalComplete(10L, bizDate, 1000L, 2L);
    }

    @Test
    void handleReportRejectsTokenMismatchAndDuplicateClaim()
    {
        EtlExecution execution = new EtlExecution();
        execution.setId(55L);
        execution.setTid(10L);
        execution.setBizDate(LocalDate.of(2026, 12, 7));
        execution.setReportToken("expected-token");
        execution.setStartedAt(LocalDateTime.now().minusMinutes(2));

        when(executionService.findReportTarget(55L, 10L)).thenReturn(Optional.of(execution));

        AddaxReportDto wrongToken = new AddaxReportDto(
            "10:55:wrong-token", 1700000000L, 1700000010L, 10L, 0L, 0L, 0L, 0L, 0L);
        assertFalse(service.handleReport(wrongToken));
        verify(executionService, never()).claimReport(anyLong());

        when(tableService.getTable(10L)).thenReturn(new EtlTable());
        when(executionService.claimReport(55L)).thenReturn(false);

        AddaxReportDto replay = new AddaxReportDto(
            "10:55:expected-token", 1700000000L, 1700000010L, 10L, 0L, 0L, 0L, 0L, 0L);
        assertFalse(service.handleReport(replay));
        verify(statService, never()).saveOrUpdate(any());
    }

    @Test
    void handleReportAcceptsSmokeTokenWithoutDownstreamHooks()
    {
        when(jobReportTokenService.consumeSmokeToken(Constants.SMOKE_TEST_TID, "smoke-tok")).thenReturn(true);
        when(statService.saveOrUpdate(any(EtlStatistic.class))).thenReturn(true);

        AddaxReportDto dto = new AddaxReportDto(
            Constants.SMOKE_TEST_TID + ":smoke-tok", 1700000000L, 1700000005L, 5L, 500L, 100L, 10L, 50L, 0L);

        assertTrue(service.handleReport(dto));
        verify(statService).saveOrUpdate(any(EtlStatistic.class));
        verify(reconcileService, never()).reconcile(anyLong(), anyLong(), any(), anyLong(), anyLong());
        verify(dataQualityService, never()).checkRowCountDrift(anyLong(), anyLong(), any(), anyLong());
        verify(collectionSignalService, never()).signalComplete(anyLong(), any(), anyLong(), anyLong());
    }
}
