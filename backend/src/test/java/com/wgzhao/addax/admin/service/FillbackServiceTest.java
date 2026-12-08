package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.dto.FillbackProgressDto;
import com.wgzhao.addax.admin.dto.FillbackResultDto;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.model.EtlJour;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.service.source.SourceAdapter;
import com.wgzhao.addax.admin.service.source.SourceAdapterRegistry;
import com.wgzhao.addax.admin.service.target.TargetAdapter;
import com.wgzhao.addax.admin.service.target.TargetAdapterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FillbackServiceTest
{
    private TaskQueueManager queueManager;
    private TableService tableService;
    private JdbcTemplate jdbcTemplate;
    private EtlJourService jourService;
    private SystemConfigService configService;
    private ObjectMapper objectMapper;
    private EtlJobQueueService jobQueueService;
    private TargetAdapterRegistry targetAdapterRegistry;
    private SourceAdapterRegistry sourceAdapterRegistry;
    private FillbackService service;

    @BeforeEach
    void setUp()
    {
        queueManager = mock(TaskQueueManager.class);
        tableService = mock(TableService.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        jourService = mock(EtlJourService.class);
        configService = mock(SystemConfigService.class);
        objectMapper = new ObjectMapper();
        jobQueueService = mock(EtlJobQueueService.class);
        targetAdapterRegistry = mock(TargetAdapterRegistry.class);
        sourceAdapterRegistry = mock(SourceAdapterRegistry.class);
        service = new FillbackService(
            queueManager,
            tableService,
            jdbcTemplate,
            jourService,
            configService,
            objectMapper,
            jobQueueService,
            targetAdapterRegistry,
            sourceAdapterRegistry
        );
    }

    @Test
    void fillbackRejectsFutureDateAndEnqueuesValidDates()
    {
        when(configService.getBizDateAsDate()).thenReturn(LocalDate.of(2026, 12, 7));

        assertThrows(ApiException.class, () -> service.fillback(
            List.of(1L), LocalDate.of(2026, 12, 8), LocalDate.of(2026, 12, 8), null, "alice"));

        EtlTable table = new EtlTable();
        table.setId(1L);
        VwEtlTableWithSource view = new VwEtlTableWithSource();
        view.setId(1L);
        view.setTargetDb("ods");
        view.setTargetTable("orders");
        view.setFilter("dt = '${bizdate}'");

        SourceAdapter sourceAdapter = mock(SourceAdapter.class);
        TargetAdapter targetAdapter = mock(TargetAdapter.class);
        when(tableService.getTable(1L)).thenReturn(table);
        when(tableService.getTableView(1L)).thenReturn(view);
        when(sourceAdapterRegistry.resolve(view)).thenReturn(sourceAdapter);
        when(sourceAdapter.isIncrementalFilter(anyString())).thenReturn(false);
        when(targetAdapterRegistry.resolve(view)).thenReturn(targetAdapter);
        when(targetAdapter.hasDateDimension(view)).thenReturn(true);
        when(queueManager.isRefreshing()).thenReturn(false);
        when(queueManager.addFillbackTaskToQueue(eq(table), any(LocalDate.class), anyString())).thenReturn(true);
        when(jourService.addFillbackJour(anyLong(), anyString(), anyString(), anyString(), anyList(), anyInt()))
            .thenReturn(new EtlJour());

        FillbackResultDto result = service.fillback(
            List.of(1L),
            LocalDate.of(2026, 12, 5),
            LocalDate.of(2026, 12, 6),
            null,
            "alice"
        );

        assertEquals(2, result.totalEnqueued());
        assertEquals(0, result.skipped());
        assertEquals(1, result.details().size());
        assertFalse(result.details().getFirst().skipped());
        verify(jourService).successJour(any(EtlJour.class));
    }

    @Test
    void getFillbackProgressParsesPayloadMetadataOnceAndComputesState()
    {
        String batchId = UUID.randomUUID().toString();
        Instant submittedAt = Instant.parse("2026-12-07T02:00:00Z");
        LocalDate d1 = LocalDate.of(2026, 12, 5);
        LocalDate d2 = LocalDate.of(2026, 12, 6);
        String payload = """
            {"submitter":"alice","action":"fillback","batch_id":"%s","submitted_at":"%s","requested_dates":["2026-12-05","2026-12-06"]}
            """.formatted(batchId, submittedAt);

        VwEtlTableWithSource view = new VwEtlTableWithSource();
        view.setId(9L);
        view.setTargetDb("ods");
        view.setTargetTable("trades");
        view.setEnabled(true);
        view.setStatus("Y");

        TargetAdapter targetAdapter = mock(TargetAdapter.class);
        when(configService.getBizDateAsDate()).thenReturn(LocalDate.of(2026, 12, 7));
        when(tableService.getTableView(9L)).thenReturn(view);
        when(targetAdapterRegistry.resolve(view)).thenReturn(targetAdapter);
        when(targetAdapter.hasDateDimension(view)).thenReturn(true);
        when(jobQueueService.findFillbackBatchRows(9L, batchId)).thenReturn(List.of(
            new EtlJobQueueService.FillbackJobRow(
                101L, 9L, d1, "completed", payload, 1, 3, null, submittedAt, null, null, null, null, 1)
        ));

        FillbackProgressDto progress = service.getFillbackProgress(9L, batchId);

        assertTrue(progress.found());
        assertEquals("alice", progress.submitter());
        assertEquals(submittedAt, progress.submittedAt());
        assertEquals("PARTIAL_SUCCESS", progress.state());
        assertEquals(2, progress.counts().total());
        assertEquals(1, progress.counts().completed());
        assertEquals(1, progress.counts().unresolved());
        assertEquals(d1, progress.startDate());
        assertEquals(d2, progress.endDate());
    }
}
