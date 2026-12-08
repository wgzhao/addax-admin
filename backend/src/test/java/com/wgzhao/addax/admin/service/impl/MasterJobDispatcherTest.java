package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.model.EtlJobQueue;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService;
import com.wgzhao.addax.admin.service.EtlExecutionService;
import com.wgzhao.addax.admin.service.EtlJobQueueService;
import com.wgzhao.addax.admin.service.TableService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MasterJobDispatcherTest
{
    private WorkerHeartbeatService heartbeatService;
    private EtlJobQueueService jobQueueService;
    private TableService tableService;
    private EtlExecutionService executionService;
    private StringRedisTemplate stringRedisTemplate;
    private MasterJobDispatcher dispatcher;

    @BeforeEach
    void setUp()
    {
        heartbeatService = mock(WorkerHeartbeatService.class);
        jobQueueService = mock(EtlJobQueueService.class);
        tableService = mock(TableService.class);
        executionService = mock(EtlExecutionService.class);
        stringRedisTemplate = mock(StringRedisTemplate.class);
        dispatcher = new MasterJobDispatcher(
            heartbeatService,
            jobQueueService,
            tableService,
            executionService,
            stringRedisTemplate,
            new ObjectMapper()
        );
    }

    @Test
    void dispatchRespectsClusterSourceConcurrencyCapAcrossWorkers()
    {
        Instant now = Instant.now();
        WorkerHeartbeatService.WorkerInfo w1 = new WorkerHeartbeatService.WorkerInfo(
            "node-1", "host-1", 4, 0, 4, 1.0, Map.of(), null, now);
        WorkerHeartbeatService.WorkerInfo w2 = new WorkerHeartbeatService.WorkerInfo(
            "node-2", "host-2", 4, 0, 4, 1.0, Map.of(), null, now);

        EtlJobQueue j1 = job(1L, 101L);
        EtlJobQueue j2 = job(2L, 102L);

        when(heartbeatService.getAliveWorkers()).thenReturn(List.of(w1, w2));
        when(jobQueueService.peekPendingJobs(anyInt())).thenReturn(List.of(j1, j2));
        when(tableService.findTableSids(any())).thenReturn(Map.of(101L, 7, 102L, 7));
        when(tableService.findMaxConcurrency(any())).thenReturn(Map.of(101L, 1, 102L, 1));
        when(jobQueueService.assignSpecificJobToWorker(eq(1L), anyString(), eq(JobRunLease.CLAIM_LEASE_SECONDS)))
            .thenReturn(Optional.of(j1));
        when(stringRedisTemplate.convertAndSend(anyString(), anyString())).thenReturn(1L);

        dispatcher.dispatch();

        // Only one job may run for source 7 across both workers because maxConcurrency = 1.
        verify(jobQueueService, times(1)).assignSpecificJobToWorker(anyLong(), anyString(), anyInt());
        verify(stringRedisTemplate, times(1)).convertAndSend(anyString(), anyString());
    }

    @Test
    void dispatchReleasesClaimWhenWorkerChannelHasNoSubscriber()
    {
        Instant now = Instant.now();
        WorkerHeartbeatService.WorkerInfo deafWorker = new WorkerHeartbeatService.WorkerInfo(
            "deaf-1", "host-deaf", 2, 0, 2, 1.0, Map.of(), null, now);
        EtlJobQueue j1 = job(10L, 200L);

        when(heartbeatService.getAliveWorkers()).thenReturn(List.of(deafWorker));
        when(jobQueueService.peekPendingJobs(anyInt())).thenReturn(List.of(j1));
        when(tableService.findTableSids(any())).thenReturn(Map.of());
        when(tableService.findMaxConcurrency(any())).thenReturn(Map.of());
        when(jobQueueService.assignSpecificJobToWorker(10L, "deaf-1", JobRunLease.CLAIM_LEASE_SECONDS))
            .thenReturn(Optional.of(j1));
        when(stringRedisTemplate.convertAndSend(
            eq(MasterJobDispatcher.TASK_ASSIGN_CHANNEL_PREFIX + "deaf-1"), anyString())).thenReturn(0L);

        dispatcher.dispatch();

        verify(jobQueueService).releaseClaim(10L, 2, "deaf-1", JobRunLease.RELEASE_GUARD_SECONDS);
    }

    @Test
    void recoverExpiredLeasesAlwaysCleansOrphanedExecutions()
    {
        when(jobQueueService.recoverExpiredLeases()).thenReturn(0);
        assertFalse(dispatcher.recoverExpiredLeases());
        verify(executionService, times(1)).failOrphanedRunningExecutions();

        when(jobQueueService.recoverExpiredLeases()).thenReturn(2);
        assertTrue(dispatcher.recoverExpiredLeases());
        verify(executionService, times(2)).failOrphanedRunningExecutions();
    }

    private static EtlJobQueue job(long id, long tid)
    {
        EtlJobQueue q = new EtlJobQueue();
        q.setId(id);
        q.setTid(tid);
        q.setStatus("pending");
        return q;
    }
}
