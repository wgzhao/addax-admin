package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.repository.EtlTableRepo;
import com.wgzhao.addax.admin.repository.VwEtlTableWithSourceRepo;
import com.wgzhao.addax.admin.security.PluginConfigSecretValidator;
import com.wgzhao.addax.admin.security.SecretMigrationService;
import com.wgzhao.addax.admin.service.collection.CollectionScopeService;
import com.wgzhao.addax.admin.service.target.TargetAdapterRegistry;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Date;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TableServiceUpdateTableTest
{
    @Test
    void staleEditSubmissionDoesNotOverwriteRuntimeCompletionState()
    {
        EtlTableRepo tableRepo = mock(EtlTableRepo.class);
        EntityManager entityManager = mockEntityManager();

        Date started = new Date(1_000_000L);
        Date finished = new Date(2_000_000L);
        LocalDateTime createdAt = LocalDateTime.of(2026, 12, 25, 15, 44);
        LocalDateTime updatedAt = LocalDateTime.of(2026, 12, 25, 15, 55);

        EtlTable existing = routeTable();
        existing.setStatus("Y");
        existing.setRetryCnt(3);
        existing.setStartTime(started);
        existing.setEndTime(finished);
        existing.setDuration(506L);
        existing.setCreatedAt(createdAt);
        existing.setUpdatedAt(updatedAt);
        existing.setSplitPk("ts_bucket_start");
        existing.setTargetSchemaFingerprint("fp-current");

        // Untouched status/retryCnt are omitted (null) by the edit form.
        EtlTable stale = routeTable();
        stale.setStatus(null);
        stale.setRetryCnt(null);
        stale.setStartTime(started);
        stale.setEndTime(null);
        stale.setDuration(0L);
        stale.setCreatedAt(createdAt);
        stale.setUpdatedAt(updatedAt);
        stale.setSplitPk("ts_bucket_start");
        stale.setTargetSchemaFingerprint("fp-stale");

        when(tableRepo.findById(1L)).thenReturn(Optional.of(existing));
        when(tableRepo.save(any(EtlTable.class))).thenAnswer(invocation -> invocation.getArgument(0));

        EtlTable saved = service(tableRepo, entityManager).updateTable(stale, "admin");

        assertEquals("Y", saved.getStatus());
        assertEquals(506L, saved.getDuration());
        assertEquals(started, saved.getStartTime());
        assertEquals(finished, saved.getEndTime());
        assertEquals(3, saved.getRetryCnt());
        assertEquals(createdAt, saved.getCreatedAt());
        assertEquals(updatedAt, saved.getUpdatedAt());
        assertEquals("fp-current", saved.getTargetSchemaFingerprint());
        assertEquals("ts_bucket_start", saved.getSplitPk());
    }

    @Test
    void explicitStatusAndRetryChangeIsAppliedWhileRuntimeFieldsStayServerOwned()
    {
        EtlTableRepo tableRepo = mock(EtlTableRepo.class);
        EntityManager entityManager = mockEntityManager();

        Date started = new Date(1_000_000L);
        Date finished = new Date(2_000_000L);

        EtlTable existing = routeTable();
        existing.setStatus("X");
        existing.setRetryCnt(3);
        existing.setStartTime(started);
        existing.setEndTime(finished);
        existing.setDuration(120L);

        EtlTable edit = routeTable();
        edit.setStatus("N");
        edit.setRetryCnt(5);
        edit.setEndTime(null);
        edit.setDuration(0L);

        when(tableRepo.findById(1L)).thenReturn(Optional.of(existing));
        when(tableRepo.save(any(EtlTable.class))).thenAnswer(invocation -> invocation.getArgument(0));

        EtlTable saved = service(tableRepo, entityManager).updateTable(edit, "admin");

        assertEquals("N", saved.getStatus());
        assertEquals(5, saved.getRetryCnt());
        assertEquals(started, saved.getStartTime());
        assertEquals(finished, saved.getEndTime());
        assertEquals(120L, saved.getDuration());
    }

    private static EntityManager mockEntityManager()
    {
        EntityManager entityManager = mock(EntityManager.class);
        Query query = mock(Query.class);
        when(entityManager.createNativeQuery(anyString())).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.getSingleResult()).thenReturn("");
        return entityManager;
    }

    private static TableService service(EtlTableRepo tableRepo, EntityManager entityManager)
    {
        return new TableService(
            tableRepo,
            mock(ColumnService.class),
            mock(JobContentService.class),
            mock(DictService.class),
            mock(VwEtlTableWithSourceRepo.class),
            mock(TargetAdapterRegistry.class),
            mock(JdbcConnectionManager.class),
            mock(SystemConfigService.class),
            mock(UserNotificationService.class),
            entityManager,
            mock(EtlJobQueueService.class),
            mock(CalendarService.class),
            mock(TargetContractService.class),
            mock(CollectionScopeService.class),
            mock(FailureRecorder.class),
            mock(PluginConfigSecretValidator.class),
            mock(SecretMigrationService.class)
        );
    }

    private static EtlTable routeTable()
    {
        EtlTable table = new EtlTable();
        table.setId(1L);
        table.setSid(53);
        table.setSourceDb("signoz_logs");
        table.setSourceTable("logs_v2");
        table.setTargetId(2L);
        table.setTargetDb("odslog");
        table.setTargetTable("logs_v2");
        return table;
    }
}
