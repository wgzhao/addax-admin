package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService;
import com.wgzhao.addax.admin.service.AlertService;
import com.wgzhao.addax.admin.service.CalendarService;
import com.wgzhao.addax.admin.service.EtlJobQueueService;
import com.wgzhao.addax.admin.service.SystemConfigService;
import com.wgzhao.addax.admin.service.TableService;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskQueueManagerV2ImplTest
{
    @Test
    void scanEnqueuesAllRunnableTablesRegardlessOfExistingPendingBacklog()
    {
        AlertService alertService = mock(AlertService.class);
        TableService tableService = mock(TableService.class);
        SystemConfigService configService = mock(SystemConfigService.class);
        EtlJobQueueService jobQueueService = mock(EtlJobQueueService.class);
        CalendarService calendarService = mock(CalendarService.class);
        TaskQueueManagerV2Impl manager = new TaskQueueManagerV2Impl(
            alertService,
            tableService,
            configService,
            jobQueueService,
            new ObjectMapper(),
            mock(MasterElectionService.class),
            mock(WorkerHeartbeatService.class),
            mock(RedisMessageListenerContainer.class),
            calendarService,
            mock(MasterJobDispatcher.class),
            mock(WorkerJobRunner.class)
        );

        List<EtlTable> runnable = new ArrayList<>();
        for (long id = 1; id <= 45; id++) {
            EtlTable table = new EtlTable();
            table.setId(id);
            runnable.add(table);
        }
        when(tableService.getRunnableTasks()).thenReturn(runnable);
        when(calendarService.businessDate(any())).thenReturn(LocalDate.of(2026, 12, 17));
        when(jobQueueService.enqueue(any(EtlTable.class), any(LocalDate.class), anyInt())).thenReturn(1);
        // The old QUEUE_SIZE cap (seed value 40) would have skipped the remaining tables once pending
        // backlog was full; enqueueing must not consult any pending-count ceiling.
        when(jobQueueService.countPending()).thenReturn(1000L);

        manager.scanAndEnqueueEtlTasks();

        verify(jobQueueService, times(45)).enqueue(any(EtlTable.class), any(LocalDate.class), anyInt());
        verify(jobQueueService, times(1)).countPending();
        verify(alertService, times(0)).sendToWeComRobot(anyString());
    }
}
