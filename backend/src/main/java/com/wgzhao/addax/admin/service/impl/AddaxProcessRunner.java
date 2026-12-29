package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.common.FailureStage;
import com.wgzhao.addax.admin.common.JourKind;
import com.wgzhao.addax.admin.dto.TaskResultDto;
import com.wgzhao.addax.admin.model.EtlExecution;
import com.wgzhao.addax.admin.model.EtlJour;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.service.AddaxLogService;
import com.wgzhao.addax.admin.service.DictService;
import com.wgzhao.addax.admin.service.EtlJourService;
import com.wgzhao.addax.admin.service.ExecutionManager;
import com.wgzhao.addax.admin.service.FailureEvidence;
import com.wgzhao.addax.admin.service.FailureRecorder;
import com.wgzhao.addax.admin.utils.AddaxExecutable;
import com.wgzhao.addax.admin.utils.CommandExecutor;
import com.wgzhao.addax.admin.utils.FailureText;
import com.wgzhao.addax.admin.utils.ProcessGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.wgzhao.addax.admin.common.Constants.ADDAX_EXECUTE_TIME_OUT_SECONDS;

/**
 * Executes a single Addax OS subprocess under {@link ProcessGuard}, captures and redacts its log,
 * writes the {@code COLLECT} journal row, and classifies/records collection failures.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class AddaxProcessRunner
{
    private static final Pattern EXIT_CODE_PATTERN = Pattern.compile("exit code:\\s*(\\d+)");
    private static final Pattern SAFE_LOG_ARG_PATTERN = Pattern.compile("[A-Za-z0-9_./:=@+-]+");

    private final DictService dictService;
    private final AddaxLogService addaxLogService;
    private final EtlJourService jourService;
    private final FailureRecorder failureRecorder;
    private final ExecutionManager executionManager;
    private final MasterElectionService electionService;

    /**
     * Launch Addax for the given prepared job file, wait for completion (honoring timeout and lease
     * fencing), persist the redacted log, and update journal/failure records.
     */
    public TaskResultDto run(EtlTable task, EtlExecution execution, File jobFile, String bizDateStr,
        JobRunLease lease, int attemptNo, int maxAttempts, boolean fillback)
    {
        long tid = task.getId();
        long executionId = execution.getId();
        String addaxHome = dictService.getAddaxHome();
        String logName = String.format("%s.%s_%d_%s.log", task.getTargetDb(), task.getTargetTable(), tid, bizDateStr);
        Path homePath = Path.of(addaxHome);
        Path resolved = AddaxExecutable.resolve(homePath).orElse(null);
        String addaxScript = (resolved != null ? resolved
            : homePath.resolve("bin").resolve(AddaxExecutable.SCRIPT_NAME)).toString();

        // The third segment is the one-time report credential; the report endpoint runs outside
        // authentication and would otherwise accept forged statistics for any tid.
        String reportToken = execution.getReportToken();
        String jobName = tid + ":" + executionId + (reportToken == null ? "" : ":" + reportToken);

        // Date variables are frozen into the job JSON at generation time; the file on disk is
        // the record of what this run uses. Only the job name and log file name still travel
        // to the child JVM.
        String jvmProps = buildJvmProps(jobName, logName);
        List<String> commandArgs = List.of(addaxScript, "-p", jvmProps, jobFile.getAbsolutePath());

        // The command is persisted in etl_jour and written to logs; keep the one-time report
        // credential out of both.
        String commandForLog = toCommandString(commandArgs);
        if (reportToken != null) {
            commandForLog = commandForLog.replace(reportToken, "***");
        }

        long maxRuntimeSeconds = task.getMaxRuntime() == null
            ? ADDAX_EXECUTE_TIME_OUT_SECONDS : task.getMaxRuntime();
        EtlJour etlJour = jourService.addJour(tid, executionId, JourKind.COLLECT, commandForLog);
        Process process = null;
        TaskResultDto taskResult;
        long pid = -1;
        String instanceId = electionService.getInstanceId();
        try {
            if (lease != null && lease.fenceReason() != null) {
                log.warn("Not starting addax for tid={}: {}", tid, lease.fenceReason());
                taskResult = TaskResultDto.failure("Ownership lost: " + lease.fenceReason(), 0);
            }
            else if (resolved == null) {
                throw new IOException(AddaxExecutable.missingMessage(homePath));
            }
            else {
                // The wrapper ties addax to this JVM and to the lease heartbeat file, so a crash
                // or a hung/fenced owner cannot leave a second writer behind.
                process = ProcessGuard.start(commandArgs, lease == null ? null : lease.leaseFile());
                try {
                    pid = process.pid();
                }
                catch (UnsupportedOperationException ignored) {
                }
                try {
                    executionManager.register(tid, executionId, process, pid, instanceId);
                }
                catch (Exception e) {
                    log.warn("Failed to register process in ExecutionManager tid={} pid={}", tid, pid, e);
                }
                taskResult = CommandExecutor.waitForProcessWithResult(process, maxRuntimeSeconds, commandForLog,
                    lease == null ? null : lease::fenceReason);
            }
        }
        catch (IOException ioe) {
            log.error("Failed to start process for command: {}", commandForLog, ioe);
            taskResult = TaskResultDto.failure(ioe.getMessage(), 0);
        }
        finally {
            if (process != null) {
                try {
                    executionManager.unregister(tid, executionId);
                }
                catch (Exception ignored) {
                }
            }
        }

        Path logPath = Path.of(addaxHome, "log", logName);
        String logContent = readAndRedactLog(logPath, reportToken);
        Long logId = logContent == null ? null : addaxLogService.insertLog(tid, executionId, logContent);
        if (logContent == null) {
            addaxLogService.insertLog(tid, executionId, null);
        }

        etlJour.setDuration(taskResult.durationSeconds());
        if (taskResult.success()) {
            etlJour.setStatus(true);
        }
        else {
            // The exit code alone ("Addax non-zero exit") gives an operator nothing to act on.
            // The addax log is already in hand, so surface the first actionable line from it.
            String reason = FailureText.summarizeAddaxFailure(logContent, taskResult.message());
            log.error("Addax task {} failed: {}", tid, reason);
            etlJour.setStatus(false);
            etlJour.setErrorMsg(reason);
            taskResult = TaskResultDto.failure(reason, taskResult.durationSeconds());
            // A fenced run no longer owns the outcome; the successor's run will report it.
            if (!isOwnershipLost(reason)) {
                failureRecorder.record(tid, reason, FailureEvidence.create()
                    .execution(executionId)
                    .queue(execution.getJobQueueId())
                    .log(logId, logName)
                    .occurredAt(LocalDateTime.now())
                    .stage(FailureStage.COLLECT)
                    .errorClass(addaxErrorClass(taskResult, logContent))
                    .errorCode(addaxErrorCode(taskResult, logContent))
                    .detail(FailureText.extractFailureExcerpt(logContent, taskResult.message()))
                    .attempt(attemptNo, maxAttempts)
                    .finalAttempt(isFinalAttempt(attemptNo, maxAttempts))
                    .runType(fillback ? "FILLBACK" : "NORMAL")
                    .bizDate(execution.getBizDate()));
            }
        }
        jourService.saveJour(etlJour);
        log.debug("Task {} log written to: {}", tid, logName);
        return taskResult;
    }

    static String readAndRedactLog(Path path, String reportToken)
    {
        String logContent;
        try {
            // Decode leniently instead of Files.readString: a torn multibyte char at EOF
            // (e.g. addax killed mid-write) would otherwise discard the whole log as null.
            // NUL bytes (invalid in PG text) are stripped later in AddaxLogService.insertLog.
            logContent = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        }
        catch (IOException e) {
            log.error("Failed to read Addax log: {}", path, e);
            return null;
        }
        // Addax logs its report payload at INFO, which includes jobName and therefore the one-time
        // token. It has usually been consumed by now, but a failed report would leave it usable to
        // anyone who can read the stored log.
        if (reportToken != null) {
            logContent = logContent.replace(reportToken, "***");
        }
        return logContent;
    }

    /**
     * Build the {@code -p} argument for one addax process.
     *
     * <p>Date variables are already literal values in the job JSON, so passing them again would be
     * dead weight — and a trap, because a launch-time value silently disagrees with the frozen one.
     * {@code jobName} feeds addax's job report and {@code log.file.name} names the log the admin
     * reads back.</p>
     */
    static String buildJvmProps(String jobName, String logName)
    {
        return "-DjobName=" + jobName + " -Dlog.file.name=" + logName;
    }

    static boolean isFinalAttempt(int attemptNo, int maxAttempts)
    {
        return maxAttempts <= 0 || attemptNo >= maxAttempts;
    }

    static boolean isOwnershipLost(String message)
    {
        return message != null && message.startsWith("Ownership lost");
    }

    static String addaxErrorClass(TaskResultDto result, String logContent)
    {
        String message = result.message() == null ? "" : result.message();
        if (message.startsWith("Process timed out")) {
            return "AddaxTimeout";
        }
        if (message.startsWith("exit code")) {
            return "AddaxNonZeroExit";
        }
        return logContent == null ? "AddaxLaunchFailed" : "AddaxFailure";
    }

    static String addaxErrorCode(TaskResultDto result, String logContent)
    {
        String message = result.message() == null ? "" : result.message();
        Matcher matcher = EXIT_CODE_PATTERN.matcher(message);
        if (matcher.find()) {
            return "EXIT_" + matcher.group(1);
        }
        if (message.startsWith("Process timed out")) {
            return "TIMEOUT";
        }
        return logContent == null ? "NO_LOG" : null;
    }

    static String toCommandString(List<String> args)
    {
        return args.stream().map(AddaxProcessRunner::quoteForLog).collect(Collectors.joining(" "));
    }

    static String quoteForLog(String arg)
    {
        if (arg == null || arg.isBlank()) {
            return "''";
        }
        if (SAFE_LOG_ARG_PATTERN.matcher(arg).matches()) {
            return arg;
        }
        return "'" + arg.replace("'", "'\"'\"'") + "'";
    }
}
