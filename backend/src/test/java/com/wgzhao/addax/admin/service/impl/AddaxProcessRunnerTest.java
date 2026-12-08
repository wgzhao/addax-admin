package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.dto.TaskResultDto;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AddaxProcessRunnerTest
{
    @Test
    void buildsJvmPropsAndQuotesCommandArgs()
    {
        String props = AddaxProcessRunner.buildJvmProps("10:20:tok", "ods.tbl_10_20261207.log");
        assertEquals("-DjobName=10:20:tok -Dlog.file.name=ods.tbl_10_20261207.log", props);

        String cmd = AddaxProcessRunner.toCommandString(List.of("/opt/addax/bin/addax.sh", "-p", props, "/tmp/job.json"));
        assertEquals("/opt/addax/bin/addax.sh -p '-DjobName=10:20:tok -Dlog.file.name=ods.tbl_10_20261207.log' /tmp/job.json", cmd);
    }

    @Test
    void classifiesAddaxErrorsAndCodes()
    {
        TaskResultDto timeout = TaskResultDto.failure("Process timed out after 3600s", 3600);
        assertEquals("AddaxTimeout", AddaxProcessRunner.addaxErrorClass(timeout, "log"));
        assertEquals("TIMEOUT", AddaxProcessRunner.addaxErrorCode(timeout, "log"));

        TaskResultDto nonZero = TaskResultDto.failure("exit code: 137", 12);
        assertEquals("AddaxNonZeroExit", AddaxProcessRunner.addaxErrorClass(nonZero, "log"));
        assertEquals("EXIT_137", AddaxProcessRunner.addaxErrorCode(nonZero, "log"));

        TaskResultDto noLog = TaskResultDto.failure("launch failed", 0);
        assertEquals("AddaxLaunchFailed", AddaxProcessRunner.addaxErrorClass(noLog, null));
        assertEquals("NO_LOG", AddaxProcessRunner.addaxErrorCode(noLog, null));

        assertTrue(AddaxProcessRunner.isOwnershipLost("Ownership lost: lease expired"));
        assertFalse(AddaxProcessRunner.isOwnershipLost("exit code: 1"));
    }

    @Test
    void readAndRedactLogMasksReportToken(@TempDir Path tempDir) throws Exception
    {
        Path logFile = tempDir.resolve("sample.log");
        Files.writeString(logFile, "INFO report jobName=10:20:secret-token-xyz done\n");

        String redacted = AddaxProcessRunner.readAndRedactLog(logFile, "secret-token-xyz");
        assertEquals("INFO report jobName=10:20:*** done\n", redacted);
        assertNull(AddaxProcessRunner.readAndRedactLog(tempDir.resolve("missing.log"), "secret-token-xyz"));
    }
}
