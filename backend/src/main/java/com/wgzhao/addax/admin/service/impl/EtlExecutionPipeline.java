package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.common.FailureStage;
import com.wgzhao.addax.admin.common.SchemaManagementMode;
import com.wgzhao.addax.admin.common.TargetFamily;
import com.wgzhao.addax.admin.dto.TargetContractReport;
import com.wgzhao.addax.admin.dto.TaskResultDto;
import com.wgzhao.addax.admin.exception.IncrementalPositionUnavailableException;
import com.wgzhao.addax.admin.exception.TargetContractViolationException;
import com.wgzhao.addax.admin.model.EtlExecution;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.model.EtlTarget;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.repository.EtlTargetRepo;
import com.wgzhao.addax.admin.security.CredentialCipherService;
import com.wgzhao.addax.admin.security.JobCredentialInjector;
import com.wgzhao.addax.admin.security.PluginSecretConflictException;
import com.wgzhao.addax.admin.security.SecretCryptoException;
import com.wgzhao.addax.admin.security.SecureTempFiles;
import com.wgzhao.addax.admin.service.CalendarService;
import com.wgzhao.addax.admin.service.EtlExecutionService;
import com.wgzhao.addax.admin.service.FailureEvidence;
import com.wgzhao.addax.admin.service.FailureRecorder;
import com.wgzhao.addax.admin.service.JobContentService;
import com.wgzhao.addax.admin.service.RunDateContext;
import com.wgzhao.addax.admin.service.TableService;
import com.wgzhao.addax.admin.service.TargetContractService;
import com.wgzhao.addax.admin.service.target.TargetAdapterRegistry;
import com.wgzhao.addax.admin.service.target.TargetPreparationResult;
import com.wgzhao.addax.admin.utils.FailureText;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import static com.wgzhao.addax.admin.common.Constants.DEFAULT_PART_FORMAT;
import static com.wgzhao.addax.admin.common.Constants.shortSdf;
import static java.lang.Math.max;

/**
 * Runs the per-table ETL execution pipeline: transitions table status under lease fencing,
 * resolves/renders the job template, validates external target contracts, prepares target
 * partitions/tables, writes the job JSON to disk, and delegates execution to {@link AddaxProcessRunner}.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class EtlExecutionPipeline
{
    private final TableService tableService;
    private final CalendarService calendarService;
    private final JobContentService jobContentService;
    private final TargetContractService targetContractService;
    private final EtlExecutionService executionService;
    private final TargetAdapterRegistry targetAdapterRegistry;
    private final FailureRecorder failureRecorder;
    private final AddaxProcessRunner addaxProcessRunner;
    private final EtlTargetRepo etlTargetRepo;
    private final CredentialCipherService credentialCipherService;
    private final JobCredentialInjector jobCredentialInjector;

    /**
     * Execute a single table synchronously without queue lease ownership.
     */
    public TaskResultDto execute(EtlTable task)
    {
        return execute(task, null, null, 1, 1, null, false);
    }

    /**
     * Execute one table attempt with full status transitions and lease ownership checks.
     */
    public TaskResultDto execute(EtlTable task, LocalDate overrideBizDate, Long queueId,
        int attemptNo, int maxAttempts, JobRunLease lease, boolean forceRegenerate)
    {
        long tid = task.getId();
        long startTime = System.currentTimeMillis();
        if (lease != null && lease.fenceReason() != null) {
            return TaskResultDto.failure("Ownership lost: " + lease.fenceReason(), 0);
        }
        try {
            tableService.setRunning(tid);
            TaskResultDto logicResult = runPipelineSteps(task, overrideBizDate, queueId, attemptNo,
                maxAttempts, lease, forceRegenerate);
            long duration = max((System.currentTimeMillis() - startTime) / 1000, 0);
            log.info("Task {}.{}({}) completed, elapsed={}s, result={}",
                task.getSourceDb(), task.getSourceTable(), tid, duration, logicResult.success());
            // A run that no longer owns its queue row must not write a table state that belongs to
            // the successor run. stillOwned() also renews the lease, closing the expiry race.
            if (lease != null && !lease.stillOwned()) {
                log.warn("Task {}.{}({}) lost queue ownership before status update: {}",
                    task.getSourceDb(), task.getSourceTable(), tid, lease.fenceReason());
                return TaskResultDto.failure("Ownership lost: " + lease.fenceReason(), duration);
            }
            if (logicResult.success()) {
                tableService.setFinished(tid, duration);
                return TaskResultDto.success("Success", duration);
            }
            else {
                tableService.setFailed(tid, duration);
                return TaskResultDto.failure(logicResult.message(), duration);
            }
        }
        catch (Exception e) {
            long duration = (System.currentTimeMillis() - startTime) / 1000;
            if (lease != null && !lease.stillOwned()) {
                log.warn("Task {}.{}({}) lost queue ownership during failure handling: {}",
                    task.getSourceDb(), task.getSourceTable(), tid, lease.fenceReason());
                return TaskResultDto.failure("Ownership lost: " + lease.fenceReason(), duration);
            }
            if (e instanceof TargetContractViolationException contractViolation) {
                tableService.setUpdateSchema(tid);
                String contractSummary = "Target contract blocked: " + contractViolation.getReport().summary();
                failureRecorder.record(tid, contractSummary,
                    baseEvidence(queueId, attemptNo, maxAttempts, forceRegenerate, overrideBizDate)
                        .execution(contractViolation.getExecutionId())
                        .stage(FailureStage.TARGET_SCHEMA)
                        .errorClass("TargetContractViolation")
                        .detail(FailureText.stackTrace(e))
                        .occurredAt(LocalDateTime.now()));
                return TaskResultDto.failure(contractSummary, duration);
            }
            log.error("Task {}.{}({}) failed, elapsed={}s", task.getSourceDb(), task.getSourceTable(), tid, duration, e);
            tableService.setFailed(tid, duration);
            String msg = e.getMessage() == null ? "Internal error" : e.getMessage();
            failureRecorder.record(tid, "Exception: " + msg,
                baseEvidence(null, attemptNo, maxAttempts, forceRegenerate, overrideBizDate)
                    .stage(FailureStage.PREPARE)
                    .errorClass(e.getClass().getSimpleName())
                    .detail(FailureText.stackTrace(e))
                    .occurredAt(LocalDateTime.now()));
            return TaskResultDto.failure("Exception: " + msg, duration);
        }
    }

    private TaskResultDto runPipelineSteps(EtlTable task, LocalDate overrideBizDate, Long queueId,
        int attemptNo, int maxAttempts, JobRunLease lease, boolean forceRegenerate)
    {
        long taskId = task.getId();
        log.info("Executing task: taskId={}, destDB={}, tableName={}", taskId, task.getTargetDb(), task.getTargetTable());

        if (lease != null && lease.fenceReason() != null) {
            log.warn("Not executing tid={}: {}", taskId, lease.fenceReason());
            return TaskResultDto.failure("Ownership lost: " + lease.fenceReason(), 0);
        }

        VwEtlTableWithSource tableView = tableService.getTableView(taskId);
        if (tableView == null) {
            log.warn("Table view not found, taskId={}", taskId);
            failureRecorder.record(taskId, "Table view not found",
                baseEvidence(queueId, attemptNo, maxAttempts, forceRegenerate, overrideBizDate)
                    .stage(FailureStage.PREPARE)
                    .errorClass("TableNotFound"));
            return TaskResultDto.failure("Table view not found", 0);
        }

        // The run belongs to the queue row's date. A synchronous/manual run without one follows the
        // table's own calendar instead of a system-wide anchor, so a natural-day source and a
        // trading-day source are never compared against the same date.
        RunDateContext executionContext = overrideBizDate != null
            ? calendarService.contextForRun(task.getSourceCalendar(), overrideBizDate)
            : calendarService.contextForTable(task.getSourceCalendar());
        LocalDate executionBizDate = executionContext.effective();

        JobContentResolution resolution = resolveJobContent(task, tableView, executionContext, queueId,
            attemptNo, maxAttempts, forceRegenerate);
        if (resolution.failureMessage() != null) {
            return TaskResultDto.failure(resolution.failureMessage(), 0);
        }
        String templateJob = resolution.job();

        // Late credential injection via JSON AST happens after all config merges and date freezing,
        // right before execution snapshot redaction and ephemeral 0600 temp file creation.
        String executableJob;
        try {
            executableJob = injectRuntimeCredentials(templateJob, tableView);
        }
        catch (SecretCryptoException e) {
            log.warn("Failed to decrypt credentials for tid={}: {}", taskId, e.getMessage());
            EtlExecution failedExec = executionService.start(
                tableView, null, executionBizDate, queueId, attemptNo);
            executionService.finish(failedExec, false, e.getMessage());
            failureRecorder.record(taskId, e.getMessage(),
                baseEvidence(queueId, attemptNo, maxAttempts, forceRegenerate, executionBizDate)
                    .execution(failedExec.getId())
                    .stage(FailureStage.PREPARE)
                    .errorClass(e.getErrorCode().name()));
            return TaskResultDto.failure(e.getMessage(), 0);
        }

        TargetContractReport contractReport = null;
        if (tableView.getSchemaManagementMode() == SchemaManagementMode.EXTERNAL) {
            contractReport = targetContractService.check(tableView);
        }
        EtlExecution execution = executionService.start(
            tableView, executableJob, executionBizDate, queueId, attemptNo, contractReport);
        if (contractReport != null && contractReport.blocked()) {
            executionService.finish(execution, false, contractReport.summary());
            throw new TargetContractViolationException(contractReport, execution.getId());
        }

        String bizDateStr = formatBizDate(task.getPartFormat(), executionBizDate);
        File tempFile = null;
        try {
            TargetPreparationResult preparation = targetAdapterRegistry.resolve(tableView)
                .prepareBeforeRun(taskId, execution.getId(), tableView, executionContext);
            if (!preparation.success()) {
                // One logical failure, one fact: the adapter returns the most specific stage and
                // reason, and this is the only place that records it. Recording a generic PREPARE
                // duplicate here would sort above the real cause in the error center.
                String summary = preparation.summary() == null || preparation.summary().isBlank()
                    ? "Target preparation failed" : preparation.summary();
                executionService.finish(execution, false, summary);
                failureRecorder.record(taskId, summary,
                    baseEvidence(queueId, attemptNo, maxAttempts, forceRegenerate, executionBizDate)
                        .execution(execution.getId())
                        .stage(preparation.stage() == null ? FailureStage.PREPARE : preparation.stage())
                        .errorClass(preparation.errorClass())
                        .detail(preparation.detail()));
                return TaskResultDto.failure(summary, 0);
            }

            try {
                tempFile = writeTempJobFile(task, bizDateStr, executableJob);
            }
            catch (IOException e) {
                log.error("Failed to write temp job file for tid={} ({}.{})",
                    taskId, task.getTargetDb(), task.getTargetTable(), e);
                String msg = "Failed to write temp job file: " + e.getMessage();
                executionService.finish(execution, false, msg);
                failureRecorder.record(taskId, msg,
                    baseEvidence(queueId, attemptNo, maxAttempts, forceRegenerate, executionBizDate)
                        .execution(execution.getId())
                        .stage(FailureStage.JOB_TEMPLATE)
                        .errorClass(e.getClass().getSimpleName())
                        .detail(FailureText.stackTrace(e)));
                return TaskResultDto.failure(msg, 0);
            }

            TaskResultDto addaxResult = addaxProcessRunner.run(
                task, execution, tempFile, bizDateStr, lease, attemptNo, maxAttempts, forceRegenerate);
            executionService.finish(execution, addaxResult.success(),
                addaxResult.success() ? null : addaxResult.message());
            return addaxResult;
        }
        catch (RuntimeException e) {
            executionService.finish(execution, false, e.getMessage());
            throw e;
        }
        finally {
            deleteTempFileQuietly(tempFile);
        }
    }

    private record JobContentResolution(String job, String failureMessage)
    {
    }

    private JobContentResolution resolveJobContent(EtlTable task, VwEtlTableWithSource tableView,
        RunDateContext executionContext, Long queueId, int attemptNo, int maxAttempts, boolean forceRegenerate)
    {
        long taskId = task.getId();
        LocalDate executionBizDate = executionContext.effective();
        // Reuse the cached template only when it was rendered for exactly this date. A fillback always
        // renders; a cache left over from a missed day-cut is regenerated (and the replacement is
        // persisted) so a run never executes another period's partition path and frozen dates.
        boolean cacheValid = !forceRegenerate
            && jobContentService.isCacheValid(taskId, executionBizDate, task.getSourceCalendar());
        String job = null;
        boolean cacheRejected = false;
        if (cacheValid) {
            String cached = jobContentService.getJobContent(taskId);
            JobCredentialInjector.CacheValidationResult validation =
                jobCredentialInjector.validateCachedTemplate(cached);
            if (validation.valid()) {
                job = cached;
            }
            else {
                // Never fall back to a cached template that holds legacy plaintext or disallowed sensitive keys.
                cacheRejected = true;
                log.warn("Rejected cached job template for tid={}: {}; re-rendering placeholder template",
                    taskId, validation.reason());
            }
        }
        if (job == null) {
            log.info("Task {} rendering job for date {} (fillback={}, cacheValid={}, cacheRejected={})",
                taskId, executionBizDate, forceRegenerate, cacheValid, cacheRejected);
            try {
                job = jobContentService.getJobContentForContext(taskId, executionContext,
                    LocalDateTime.now(), !forceRegenerate);
            }
            catch (IncrementalPositionUnavailableException e) {
                // No position to resume from: refuse to degrade the table into a full reload. The
                // next refresh marks the table as waiting for an update; this run just reports the
                // refusal with the template stage so it is not mistaken for a collect failure.
                EtlExecution execution = executionService.start(
                    tableView, null, executionBizDate, queueId, attemptNo);
                executionService.finish(execution, false, e.getMessage());
                failureRecorder.record(taskId, e.getMessage(),
                    baseEvidence(queueId, attemptNo, maxAttempts, forceRegenerate, executionBizDate)
                        .execution(execution.getId())
                        .stage(FailureStage.JOB_TEMPLATE)
                        .errorClass("IncrementalPositionUnavailable"));
                return new JobContentResolution(null, e.getMessage());
            }
            catch (PluginSecretConflictException e) {
                EtlExecution execution = executionService.start(
                    tableView, null, executionBizDate, queueId, attemptNo);
                executionService.finish(execution, false, e.getMessage());
                failureRecorder.record(taskId, e.getMessage(),
                    baseEvidence(queueId, attemptNo, maxAttempts, forceRegenerate, executionBizDate)
                        .execution(execution.getId())
                        .stage(FailureStage.JOB_TEMPLATE)
                        .errorClass("PluginSecretConflict"));
                return new JobContentResolution(null, e.getMessage());
            }
            catch (SecretCryptoException e) {
                EtlExecution execution = executionService.start(
                    tableView, null, executionBizDate, queueId, attemptNo);
                executionService.finish(execution, false, e.getMessage());
                failureRecorder.record(taskId, e.getMessage(),
                    baseEvidence(queueId, attemptNo, maxAttempts, forceRegenerate, executionBizDate)
                        .execution(execution.getId())
                        .stage(FailureStage.JOB_TEMPLATE)
                        .errorClass(e.getErrorCode().name()));
                return new JobContentResolution(null, e.getMessage());
            }
            catch (RuntimeException e) {
                String msg = e.getMessage() == null ? "Failed to render job template" : e.getMessage();
                if (cacheRejected) {
                    msg = msg + "。请到采集表重新保存一次以重建模板（或清除插件配置中的敏感键后保存，仅影响该表，其他表照常调度）。";
                }
                EtlExecution execution = executionService.start(
                    tableView, null, executionBizDate, queueId, attemptNo);
                executionService.finish(execution, false, msg);
                failureRecorder.record(taskId, msg,
                    baseEvidence(queueId, attemptNo, maxAttempts, forceRegenerate, executionBizDate)
                        .execution(execution.getId())
                        .stage(FailureStage.JOB_TEMPLATE)
                        .errorClass(e.getClass().getSimpleName()));
                return new JobContentResolution(null, msg);
            }
        }
        if (job == null || job.isEmpty()) {
            String msg = cacheRejected
                ? "缓存任务模板包含遗留凭据已拒绝复用，且重建模板为空。请到采集表重新保存一次以重建模板（或清除该键后保存，仅影响该表，其他表照常调度）。"
                : "Job template not generated";
            log.warn("Job template not generated, taskId={}", taskId);
            EtlExecution execution = executionService.start(
                tableView, null, executionBizDate, queueId, attemptNo);
            executionService.finish(execution, false, msg);
            failureRecorder.record(taskId, msg,
                baseEvidence(queueId, attemptNo, maxAttempts, forceRegenerate, executionBizDate)
                    .execution(execution.getId())
                    .stage(FailureStage.JOB_TEMPLATE)
                    .errorClass("JobTemplateMissing"));
            return new JobContentResolution(null, msg);
        }
        // Guard for templates stored before dates were frozen: addax no longer resolves variables,
        // so anything still in the cached JSON must be resolved here or it runs literally.
        String frozenJob = jobContentService.freezeDateVariables(job, executionContext,
            LocalDateTime.now(), taskId);
        if (!frozenJob.equals(job)) {
            log.warn("Task {} job template still contained date variables; resolved them at dispatch. "
                + "Refresh the table to persist the frozen values.", taskId);
            job = frozenJob;
        }
        return new JobContentResolution(job, null);
    }

    private static String formatBizDate(String partFormat, LocalDate executionBizDate)
    {
        DateTimeFormatter dtf = shortSdf;
        if (partFormat != null && !partFormat.isBlank() && !DEFAULT_PART_FORMAT.equals(partFormat)) {
            dtf = DateTimeFormatter.ofPattern(partFormat);
        }
        return executionBizDate.format(dtf);
    }

    private String injectRuntimeCredentials(String templateJob, VwEtlTableWithSource tableView)
    {
        String sourcePlain = credentialCipherService.decryptSourcePassword(tableView);
        String targetPlain = "";
        if (tableView.getTargetId() != null
            && targetAdapterRegistry.resolve(tableView).getFamily() != TargetFamily.HDFS) {
            EtlTarget target = etlTargetRepo.findById(tableView.getTargetId()).orElse(null);
            if (target != null) {
                targetPlain = credentialCipherService.extractTargetPasswordPlain(target);
            }
        }
        return jobCredentialInjector.injectCredentials(templateJob, sourcePlain, targetPlain);
    }

    private static File writeTempJobFile(EtlTable task, String bizDateStr, String job) throws IOException
    {
        String curDate = LocalDate.now().toString();
        // app.home falls back to the working directory so container deployments that only
        // set the working directory still get a writable job/lease home.
        String appHome = System.getProperty("app.home", System.getProperty("user.dir"));
        Path jobsDir = Path.of(appHome).resolve("job").resolve(curDate);
        Files.createDirectories(jobsDir);
        // Include bizDateStr in the file name to prevent concurrent fillback tasks
        // for the same table from overwriting each other's job files.
        Path tempPath = jobsDir.resolve(task.getTargetDb() + "." + task.getTargetTable() + "_" + bizDateStr + ".json");
        SecureTempFiles.writeRestrictedFile(tempPath, job);
        return tempPath.toFile();
    }

    private static void deleteTempFileQuietly(File tempFile)
    {
        if (tempFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(tempFile.toPath());
        }
        catch (IOException e) {
            log.warn("Failed to remove temporary job file {}: {}", tempFile.getName(), e.getMessage());
        }
    }

    private static FailureEvidence baseEvidence(Long queueId, int attemptNo, int maxAttempts,
        boolean forceRegenerate, LocalDate bizDate)
    {
        FailureEvidence evidence = FailureEvidence.create()
            .attempt(attemptNo, maxAttempts)
            .finalAttempt(AddaxProcessRunner.isFinalAttempt(attemptNo, maxAttempts))
            .runType(forceRegenerate ? "FILLBACK" : "NORMAL")
            .bizDate(bizDate);
        if (queueId != null) {
            evidence.queue(queueId);
        }
        return evidence;
    }
}
