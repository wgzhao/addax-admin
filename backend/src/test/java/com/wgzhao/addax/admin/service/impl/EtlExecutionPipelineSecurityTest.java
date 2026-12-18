package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.common.TargetFamily;
import com.wgzhao.addax.admin.dto.TaskResultDto;
import com.wgzhao.addax.admin.model.EtlExecution;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.model.EtlTarget;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.repository.EtlTargetRepo;
import com.wgzhao.addax.admin.security.CredentialCipherService;
import com.wgzhao.addax.admin.security.JobCredentialInjector;
import com.wgzhao.addax.admin.security.SecretCipher;
import com.wgzhao.addax.admin.service.CalendarService;
import com.wgzhao.addax.admin.service.EtlExecutionService;
import com.wgzhao.addax.admin.service.FailureRecorder;
import com.wgzhao.addax.admin.service.JobContentService;
import com.wgzhao.addax.admin.service.RunDateContext;
import com.wgzhao.addax.admin.service.TableService;
import com.wgzhao.addax.admin.service.TargetContractService;
import com.wgzhao.addax.admin.service.target.TargetAdapter;
import com.wgzhao.addax.admin.service.target.TargetAdapterRegistry;
import com.wgzhao.addax.admin.service.target.TargetPreparationResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.File;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EtlExecutionPipelineSecurityTest
{
    private static final String TEST_KEY = "t9K4mQ8xR2vN7pL5wZ1jH6cF3bY0sD9eA4uG8nP2qX5mW7kT";
    private static final String PLACEHOLDER_TEMPLATE = """
        {
          "job": {
            "content": {
              "reader": {
                "name": "mysqlreader",
                "parameter": {
                  "username": "src_user",
                  "password": "${__ADDAX_SOURCE_PASSWORD__}"
                }
              },
              "writer": {
                "name": "postgresqlwriter",
                "parameter": {
                  "username": "dst_user",
                  "password": "${__ADDAX_TARGET_PASSWORD__}"
                }
              }
            }
          }
        }
        """;

    private String previousAppHome;
    private ObjectMapper objectMapper;
    private SecretCipher secretCipher;
    private CredentialCipherService credentialCipherService;
    private JobCredentialInjector jobCredentialInjector;

    @BeforeEach
    void setUp()
    {
        previousAppHome = System.getProperty("app.home");
        objectMapper = JsonMapper.builder().build();
        secretCipher = SecretCipher.fromRawKeys(TEST_KEY, null, null, null);
        credentialCipherService = new CredentialCipherService(secretCipher, objectMapper);
        jobCredentialInjector = new JobCredentialInjector(objectMapper);
    }

    @AfterEach
    void tearDown()
    {
        if (previousAppHome == null) {
            System.clearProperty("app.home");
        }
        else {
            System.setProperty("app.home", previousAppHome);
        }
    }

    @Test
    void writes0600TempFileWithInjectedSecretsAndDeletesAfterSuccess(@TempDir Path tempDir)
    {
        System.setProperty("app.home", tempDir.toString());
        AddaxProcessRunner runner = mock(AddaxProcessRunner.class);
        EtlExecutionPipeline pipeline = buildPipeline(runner);
        EtlTable task = buildTask();

        AtomicReference<File> observedFile = new AtomicReference<>();
        when(runner.run(any(), any(), any(File.class), anyString(), any(), anyInt(), anyInt(), anyBoolean()))
            .thenAnswer(inv -> {
                File tempFile = inv.getArgument(2);
                observedFile.set(tempFile);
                assertTrue(tempFile.exists(), "Temp job file must exist while Addax process runs");
                assertTempFileSecurityAndContent(tempFile.toPath());
                return TaskResultDto.success("Success", 1);
            });

        TaskResultDto result = pipeline.execute(task);
        assertTrue(result.success());
        assertNotNull(observedFile.get());
        assertFalse(observedFile.get().exists(), "Temp job file must be deleted in finally after success");
    }

    @Test
    void deletesTempFileInFinallyEvenWhenRunnerThrowsException(@TempDir Path tempDir)
    {
        System.setProperty("app.home", tempDir.toString());
        AddaxProcessRunner runner = mock(AddaxProcessRunner.class);
        EtlExecutionPipeline pipeline = buildPipeline(runner);
        EtlTable task = buildTask();

        AtomicReference<File> observedFile = new AtomicReference<>();
        when(runner.run(any(), any(), any(File.class), anyString(), any(), anyInt(), anyInt(), anyBoolean()))
            .thenAnswer(inv -> {
                File tempFile = inv.getArgument(2);
                observedFile.set(tempFile);
                assertTrue(tempFile.exists());
                assertTempFileSecurityAndContent(tempFile.toPath());
                throw new IllegalStateException("Simulated Addax launch crash");
            });

        TaskResultDto result = pipeline.execute(task);
        assertFalse(result.success());
        assertNotNull(observedFile.get());
        assertFalse(observedFile.get().exists(), "Temp job file must be deleted in finally even on exception");
    }

    private void assertTempFileSecurityAndContent(Path tempPath) throws Exception
    {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(tempPath);
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms,
                "Ephemeral Addax job file must have 0600 permissions");
        }
        String content = Files.readString(tempPath);
        assertFalse(content.contains(JobCredentialInjector.SOURCE_PASSWORD_PLACEHOLDER));
        assertFalse(content.contains(JobCredentialInjector.TARGET_PASSWORD_PLACEHOLDER));
        JsonNode root = objectMapper.readTree(content);
        assertEquals("SrcRealPass!1", root.at("/job/content/reader/parameter/password").asText());
        assertEquals("TgtRealPass!2", root.at("/job/content/writer/parameter/password").asText());
    }

    private EtlExecutionPipeline buildPipeline(AddaxProcessRunner runner)
    {
        TableService tableService = mock(TableService.class);
        CalendarService calendarService = mock(CalendarService.class);
        JobContentService jobContentService = mock(JobContentService.class);
        TargetContractService targetContractService = mock(TargetContractService.class);
        EtlExecutionService executionService = mock(EtlExecutionService.class);
        TargetAdapterRegistry targetAdapterRegistry = mock(TargetAdapterRegistry.class);
        FailureRecorder failureRecorder = mock(FailureRecorder.class);
        EtlTargetRepo etlTargetRepo = mock(EtlTargetRepo.class);

        VwEtlTableWithSource tableView = new VwEtlTableWithSource();
        tableView.setId(88L);
        tableView.setSid(10);
        tableView.setSourceDb("src_db");
        tableView.setSourceTable("orders");
        tableView.setTargetId(5L);
        tableView.setTargetDb("ods_db");
        tableView.setTargetTable("ods_orders");
        tableView.setPass(secretCipher.encrypt("SrcRealPass!1"));
        when(tableService.getTableView(88L)).thenReturn(tableView);

        LocalDate bizDate = LocalDate.of(2026, 12, 18);
        RunDateContext ctx = new RunDateContext(bizDate, bizDate, bizDate, bizDate);
        when(calendarService.contextForTable(any())).thenReturn(ctx);

        when(jobContentService.isCacheValid(88L, bizDate, null)).thenReturn(true);
        when(jobContentService.getJobContent(88L)).thenReturn(PLACEHOLDER_TEMPLATE);
        when(jobContentService.freezeDateVariables(anyString(), any(), any(), anyLong()))
            .thenAnswer(inv -> inv.getArgument(0));

        EtlTarget target = new EtlTarget();
        target.setId(5L);
        target.setTargetType("POSTGRESQL");
        target.setConnectConfig("{\"url\":\"jdbc:postgresql://pg:5432/ods\",\"username\":\"dst_user\",\"password\":\""
            + secretCipher.encrypt("TgtRealPass!2") + "\"}");
        when(etlTargetRepo.findById(5L)).thenReturn(Optional.of(target));

        TargetAdapter targetAdapter = mock(TargetAdapter.class);
        when(targetAdapter.getFamily()).thenReturn(TargetFamily.RDBMS);
        when(targetAdapter.prepareBeforeRun(anyLong(), any(), any(), any()))
            .thenReturn(TargetPreparationResult.ok());
        when(targetAdapterRegistry.resolve(tableView)).thenReturn(targetAdapter);

        EtlExecution exec = new EtlExecution();
        exec.setId(901L);
        when(executionService.start(any(), any(), any(), any(), anyInt(), any())).thenReturn(exec);

        return new EtlExecutionPipeline(
            tableService,
            calendarService,
            jobContentService,
            targetContractService,
            executionService,
            targetAdapterRegistry,
            failureRecorder,
            runner,
            etlTargetRepo,
            credentialCipherService,
            jobCredentialInjector
        );
    }

    private static EtlTable buildTask()
    {
        EtlTable task = new EtlTable();
        task.setId(88L);
        task.setSourceDb("src_db");
        task.setSourceTable("orders");
        task.setTargetDb("ods_db");
        task.setTargetTable("ods_orders");
        return task;
    }
}
