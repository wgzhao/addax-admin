package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.model.EtlExecution;
import com.wgzhao.addax.admin.repository.EtlExecutionRepo;
import com.wgzhao.addax.admin.security.JobCredentialInjector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Query;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class EtlExecutionServiceTest
{
    private EtlExecutionRepo executionRepo;
    private EtlExecutionService service;

    @BeforeEach
    void setUp()
    {
        executionRepo = mock(EtlExecutionRepo.class);
        ObjectMapper objectMapper = new ObjectMapper();
        service = new EtlExecutionService(
            executionRepo,
            mock(ColumnMappingService.class),
            objectMapper,
            new JobCredentialInjector(objectMapper)
        );
    }

    @Test
    void finishUsesTargetedUpdateInsteadOfMergingDetachedEntity()
    {
        EtlExecution execution = new EtlExecution();
        execution.setId(1115L);
        execution.setStatus(EtlExecutionService.RUNNING);
        // Detached start-time snapshot has null reportReceivedAt even after /log/job-report stamped it.
        execution.setReportReceivedAt(null);

        service.finish(execution, true, null);

        verify(executionRepo).finishExecution(eq(1115L), eq(EtlExecutionService.SUCCEEDED), any(LocalDateTime.class), isNull());
        verify(executionRepo, never()).save(any());
        assertEquals(EtlExecutionService.SUCCEEDED, execution.getStatus());
        assertNotNull(execution.getFinishedAt());
        assertNull(execution.getErrorMessage());
    }

    @Test
    void finishFailureRecordsErrorMessageViaTargetedUpdate()
    {
        EtlExecution execution = new EtlExecution();
        execution.setId(1116L);
        execution.setStatus(EtlExecutionService.RUNNING);

        service.finish(execution, false, "exit code: 137");

        verify(executionRepo).finishExecution(eq(1116L), eq(EtlExecutionService.FAILED), any(LocalDateTime.class), eq("exit code: 137"));
        verify(executionRepo, never()).save(any());
        assertEquals(EtlExecutionService.FAILED, execution.getStatus());
        assertEquals("exit code: 137", execution.getErrorMessage());
    }

    @Test
    void finishIgnoresNullExecutionOrMissingId()
    {
        service.finish(null, true, null);
        service.finish(new EtlExecution(), false, "ignored");

        verify(executionRepo, never()).finishExecution(anyLong(), any(), any(), any());
        verify(executionRepo, never()).save(any());
    }

    @Test
    void finishExecutionQueryDoesNotTouchReportReceivedAt() throws Exception
    {
        Method method = EtlExecutionRepo.class.getMethod(
            "finishExecution", long.class, String.class, LocalDateTime.class, String.class);
        Query query = method.getAnnotation(Query.class);
        assertNotNull(query);
        String jpql = query.value();
        assertFalse(jpql.contains("reportReceivedAt"), "finishExecution must not overwrite reportReceivedAt");
        assertFalse(jpql.contains("report_received_at"), "finishExecution must not overwrite report_received_at");
    }
}
