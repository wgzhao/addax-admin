package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.common.CalendarType;
import com.wgzhao.addax.admin.dto.TaskResultDto;
import com.wgzhao.addax.admin.model.EtlColumn;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.model.SysItem;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.redis.RedisLockService;
import com.wgzhao.addax.admin.repository.EtlColumnRepo;
import com.wgzhao.addax.admin.repository.EtlTableRepo;
import com.wgzhao.addax.admin.repository.SysItemRepo;
import com.wgzhao.addax.admin.repository.VwEtlTableWithSourceRepo;
import com.wgzhao.addax.admin.service.collection.CollectionScopeService;
import com.wgzhao.addax.admin.service.source.SourceAdapterRegistry;
import com.wgzhao.addax.admin.service.target.TargetAdapterRegistry;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReviewBugFixesTest
{
    @Test
    void calendarAndDictBusinessDateDoNotRollBackDuring2359()
    {
        CalendarService calendarService = new CalendarService(
            mock(SysItemRepo.class),
            mock(DictService.class),
            mock(StringRedisTemplate.class),
            mock(AlertService.class)
        );
        LocalDate today = LocalDate.of(2026, 12, 7);
        LocalTime switchTime = LocalTime.of(16, 30);

        assertEquals(LocalDate.of(2026, 12, 6),
            calendarService.businessDate(CalendarType.NATURAL_DAY, switchTime, today, LocalTime.of(16, 29, 59)));
        assertEquals(today,
            calendarService.businessDate(CalendarType.NATURAL_DAY, switchTime, today, LocalTime.of(16, 30, 0)));
        assertEquals(today,
            calendarService.businessDate(CalendarType.NATURAL_DAY, switchTime, today, LocalTime.of(23, 59, 0)));
        assertEquals(today,
            calendarService.businessDate(CalendarType.NATURAL_DAY, switchTime, today, LocalTime.of(23, 59, 59)));

        assertEquals(today, DictService.computeBizDateCursor(today, LocalTime.of(16, 29, 59), switchTime));
        assertEquals(today.plusDays(1), DictService.computeBizDateCursor(today, LocalTime.of(16, 30, 0), switchTime));
        assertEquals(today.plusDays(1), DictService.computeBizDateCursor(today, LocalTime.of(23, 59, 30), switchTime));
    }

    @Test
    void saveSysConfigComparesValuesAndHandlesNullWithoutNpe()
    {
        SysItemRepo repo = mock(SysItemRepo.class);
        DictService dictService = new DictService(repo, mock(ObjectMapper.class), mock(StringRedisTemplate.class));

        SysItem unchanged = new SysItem();
        unchanged.setDictCode(1000);
        unchanged.setItemKey("SWITCH_TIME");
        unchanged.setItemValue("16:30");

        SysItem cleared = new SysItem();
        cleared.setDictCode(1000);
        cleared.setItemKey("OPTIONAL_KEY");
        cleared.setItemValue("old");

        when(repo.findByDictCodeAndItemKey(1000, "SWITCH_TIME")).thenReturn(Optional.of(unchanged));
        when(repo.findByDictCodeAndItemKey(1000, "OPTIONAL_KEY")).thenReturn(Optional.of(cleared));

        Map<String, Object> payload = new HashMap<>();
        payload.put("SWITCH_TIME", new String("16:30"));
        payload.put("OPTIONAL_KEY", null);

        dictService.saveSysConfig(payload);

        verify(repo, never()).save(unchanged);
        verify(repo).save(cleared);
        assertNull(cleared.getItemValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void systemConfigFallsBackToDictWhenRedisKeyIsMissing()
    {
        DictService dictService = mock(DictService.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(ops);
        when(ops.get("system:config:SWITCH_TIME")).thenReturn(null);
        when(ops.get("system:config:BIZ_DATE")).thenReturn("   ");
        when(dictService.getSwitchTime()).thenReturn("16:30");
        when(dictService.getBizDate()).thenReturn("20261207");

        SystemConfigService configService = new SystemConfigService(
            dictService, redisTemplate, mock(Environment.class), mock(ObjectMapper.class));

        assertEquals("16:30", configService.getSwitchTime());
        assertEquals(LocalTime.of(16, 30), configService.getSwitchTimeAsTime());
        assertEquals("20261207", configService.getBizDate());
    }

    @Test
    void resetQueueReportsPendingInDatabaseInsteadOfNull()
    {
        TaskQueueManager queueManager = mock(TaskQueueManager.class);
        when(queueManager.clearQueue()).thenReturn(3);
        when(queueManager.getQueueStatus()).thenReturn(Map.of(
            "pendingInDatabase", 7L,
            "runningTasks", 1
        ));

        TaskService taskService = new TaskService(
            queueManager,
            mock(TargetContractService.class),
            mock(TableService.class),
            mock(JdbcTemplate.class),
            mock(EtlJourService.class),
            mock(SystemConfigService.class),
            mock(ExecutionManager.class),
            mock(StringRedisTemplate.class),
            mock(ObjectMapper.class),
            mock(RedisLockService.class),
            mock(MasterElectionService.class),
            mock(EtlJobQueueService.class),
            mock(TargetAdapterRegistry.class),
            mock(SourceAdapterRegistry.class),
            mock(DayCutAlerter.class),
            mock(DailyBatchService.class)
        );

        String message = taskService.resetQueue();
        assertTrue(message.contains("清空了 3 个任务"));
        assertTrue(message.contains("队列大小: 7"));
        assertFalse(message.contains("null"));
    }

    @Test
    void refreshUpdatedTableResourcesRunsConcurrentlyAndWaitsForAllTables()
    {
        EtlTableRepo tableRepo = mock(EtlTableRepo.class);
        EtlTable t1 = new EtlTable();
        t1.setId(1L);
        EtlTable t2 = new EtlTable();
        t2.setId(2L);
        when(tableRepo.findByStatusAndRetiredAtIsNull("U")).thenReturn(List.of(t1, t2));

        TableService tableService = spy(new TableService(
            tableRepo,
            mock(ColumnService.class),
            mock(JobContentService.class),
            mock(DictService.class),
            mock(VwEtlTableWithSourceRepo.class),
            mock(TargetAdapterRegistry.class),
            mock(JdbcConnectionManager.class),
            mock(SystemConfigService.class),
            mock(UserNotificationService.class),
            mock(EntityManager.class),
            mock(EtlJobQueueService.class),
            mock(CalendarService.class),
            mock(TargetContractService.class),
            mock(CollectionScopeService.class),
            mock(FailureRecorder.class)
        ));

        CountDownLatch bothEntered = new CountDownLatch(2);
        AtomicInteger completed = new AtomicInteger();
        doAnswer(invocation -> {
            bothEntered.countDown();
            assertTrue(bothEntered.await(5, TimeUnit.SECONDS),
                "Expected concurrent execution instead of serial self-invocation");
            completed.incrementAndGet();
            return TaskResultDto.success("ok", 0);
        }).when(tableService).refreshTableResources(any(EtlTable.class));

        tableService.refreshUpdatedTableResourcesInternal();

        assertEquals(2, completed.get());
    }

    @Test
    void tradeCalendarReusesHttpClientAndClosesOnDestroy() throws Exception
    {
        TradeCalendarService service = new TradeCalendarService(mock(SysItemRepo.class), mock(ObjectMapper.class));
        try
        {
            HttpClient first = service.httpClient();
            HttpClient second = service.httpClient();
            assertSame(first, second);

            service.closeHttpClient();
            HttpClient recreated = service.httpClient();
            assertNotSame(first, recreated);
        }
        finally
        {
            service.closeHttpClient();
        }
    }

    @Test
    void hiveColumnDdlUsesBackslashEscapingForComments()
    {
        ColumnMappingService mappingService = mock(ColumnMappingService.class);
        EtlColumn column = new EtlColumn();
        column.setColumnName("note");
        column.setTargetTypeFull("string");
        column.setColComment("O'Reilly \\ path\nline2");
        when(mappingService.resolve(42L)).thenReturn(List.of(
            new ColumnMappingService.ResolvedColumnMapping(1L, "note", "note", 1, true, column, null)
        ));

        ColumnService columnService = new ColumnService(
            mock(EtlColumnRepo.class),
            mappingService,
            mock(EtlJourService.class),
            mock(SourceAdapterRegistry.class),
            mock(VwEtlTableWithSourceRepo.class),
            mock(SchemaChangeLogService.class),
            mock(AlertService.class),
            mock(ObjectMapper.class)
        );

        assertEquals(
            List.of("`note` string COMMENT 'O\\'Reilly \\\\ path line2'"),
            columnService.getHiveColumnsAsDDL(42L)
        );
    }
}
