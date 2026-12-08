package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.common.Constants;
import com.wgzhao.addax.admin.dto.TaskResultDto;
import com.wgzhao.addax.admin.model.EtlJobQueue;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.service.AlertService;
import com.wgzhao.addax.admin.service.EtlJobQueueService;
import com.wgzhao.addax.admin.service.ExecutionManager;
import com.wgzhao.addax.admin.service.FailureRecorder;
import com.wgzhao.addax.admin.service.TableService;
import com.wgzhao.addax.admin.service.UserNotificationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkerJobRunnerTest
{
    private EtlJobQueueService jobQueueService;
    private TableService tableService;
    private ExecutionManager executionManager;
    private StringRedisTemplate stringRedisTemplate;
    private AlertService alertService;
    private FailureRecorder failureRecorder;
    private UserNotificationService userNotificationService;
    private MasterElectionService electionService;
    private EtlExecutionPipeline executionPipeline;
    private WorkerJobRunner runner;

    @BeforeEach
    void setUp()
    {
        jobQueueService = mock(EtlJobQueueService.class);
        tableService = mock(TableService.class);
        executionManager = mock(ExecutionManager.class);
        stringRedisTemplate = mock(StringRedisTemplate.class);
        alertService = mock(AlertService.class);
        failureRecorder = mock(FailureRecorder.class);
        userNotificationService = mock(UserNotificationService.class);
        electionService = mock(MasterElectionService.class);
        executionPipeline = mock(EtlExecutionPipeline.class);
        when(electionService.getInstanceId()).thenReturn("worker-1");

        runner = new WorkerJobRunner(
            jobQueueService,
            tableService,
            executionManager,
            stringRedisTemplate,
            alertService,
            failureRecorder,
            userNotificationService,
            new ObjectMapper(),
            electionService,
            executionPipeline
        );
    }

    @AfterEach
    void tearDown()
    {
        runner.shutdown();
    }

    @Test
    void executeClaimedJobSkipsWhenLeaseConfirmationFails()
    {
        EtlJobQueue job = sampleJob();
        when(jobQueueService.renewLease(10L, "worker-1", JobRunLease.DEFAULT_LEASE_SECONDS)).thenReturn(false);
        AtomicBoolean completed = new AtomicBoolean(false);

        runner.executeClaimedJob(job, () -> completed.set(true));

        assertTrue(completed.get());
        assertEquals(0, runner.capacity().running());
        verify(executionPipeline, never()).execute(any(), any(), any(), anyInt(), anyInt(), any(), anyBoolean());
    }

    @Test
    void executeClaimedJobCancelsBeforeStartOnKillSignal()
    {
        EtlJobQueue job = sampleJob();
        when(jobQueueService.renewLease(10L, "worker-1", JobRunLease.DEFAULT_LEASE_SECONDS)).thenReturn(true);
        when(stringRedisTemplate.hasKey(Constants.TASK_KILL_SIGNAL_KEY_PREFIX + 99L)).thenReturn(true);

        runner.executeClaimedJob(job, null);

        verify(jobQueueService).completeCancelled(10L, "Killed by user request", "worker-1");
        assertEquals(0, runner.capacity().running());
    }

    @Test
    void executeClaimedJobReleasesCapacityAndRecordsQueueFailureWhenTableMissing()
    {
        EtlJobQueue job = sampleJob();
        when(jobQueueService.renewLease(10L, "worker-1", JobRunLease.DEFAULT_LEASE_SECONDS)).thenReturn(true);
        when(stringRedisTemplate.hasKey(Constants.TASK_KILL_SIGNAL_KEY_PREFIX + 99L)).thenReturn(false);
        when(tableService.getTable(99L)).thenReturn(null);
        when(executionManager.consumeKillRequested(eq(99L), any())).thenReturn(false);

        runner.executeClaimedJob(job, null);

        assertEquals(0, runner.capacity().running());
        verify(jobQueueService).failOrReschedule(eq(job), eq("Task not found tid=99"), any(Duration.class), eq("worker-1"));
        verify(failureRecorder).record(eq(99L), eq("Task not found tid=99"), any());
        verify(alertService).reportCollectionFailure(99L, null, null, "Task not found tid=99", 1, 3, false);
    }

    @Test
    void executeSyncAccountsForWorkerCapacityAndReleasesAfterCompletion()
    {
        EtlTable table = new EtlTable();
        table.setId(7L);
        table.setSid(3);
        VwEtlTableWithSource view = new VwEtlTableWithSource();
        view.setId(7L);
        view.setMaxConcurrency(2);
        when(tableService.getTableView(7L)).thenReturn(view);
        when(executionPipeline.execute(table)).thenAnswer(inv -> {
            assertEquals(1, runner.capacity().running());
            assertEquals(1, runner.capacity().sourceRunningCounters().get(3).get());
            return TaskResultDto.success("Success", 1);
        });

        TaskResultDto result = runner.executeSync(table);

        assertTrue(result.success());
        assertEquals(0, runner.capacity().running());
        assertFalse(runner.capacity().sourceRunningCounters().containsKey(3));
    }

    @Test
    void computeBackoffCapsAtMaximum()
    {
        assertEquals(Duration.ofSeconds(30), WorkerJobRunner.computeBackoff(1));
        assertEquals(Duration.ofSeconds(60), WorkerJobRunner.computeBackoff(2));
        assertEquals(Duration.ofSeconds(120), WorkerJobRunner.computeBackoff(3));
        assertEquals(Duration.ofSeconds(1800), WorkerJobRunner.computeBackoff(10));
    }

    private static EtlJobQueue sampleJob()
    {
        EtlJobQueue job = new EtlJobQueue();
        job.setId(10L);
        job.setTid(99L);
        job.setAttempts(1);
        job.setMaxAttempts(3);
        job.setBizDate(LocalDate.of(2026, 12, 7));
        return job;
    }
}
