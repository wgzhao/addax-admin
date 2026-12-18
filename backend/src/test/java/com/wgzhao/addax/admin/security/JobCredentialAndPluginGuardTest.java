package com.wgzhao.addax.admin.security;

import com.wgzhao.addax.admin.audit.AuditSanitizer;
import com.wgzhao.addax.admin.controller.TableController;
import com.wgzhao.addax.admin.dto.AddaxJobView;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.model.EtlExecution;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService;
import com.wgzhao.addax.admin.repository.EtlExecutionRepo;
import com.wgzhao.addax.admin.service.AuthzService;
import com.wgzhao.addax.admin.service.ColumnMappingService;
import com.wgzhao.addax.admin.service.EtlExecutionService;
import com.wgzhao.addax.admin.service.JobContentService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JobCredentialAndPluginGuardTest
{
    private final ObjectMapper objectMapper = JsonMapper.builder().build();
    private final PluginConfigSecretValidator validator = new PluginConfigSecretValidator();
    private final JobCredentialInjector injector = new JobCredentialInjector(objectMapper);

    @Test
    void rejectsSensitiveKeysRecursivelyOnSaveWithExactPaths() throws Exception
    {
        JsonNode reader = objectMapper.readTree("{\"fetchSize\":1000,\"auth\":{\"accessKey\":\"ak123\"}}");
        JsonNode writer = objectMapper.readTree("{\"batchSize\":500,\"password\":\"p1\",\"nested\":[{\"secretKey\":\"sk\"}]}");

        ApiException ex = assertThrows(ApiException.class, () -> validator.validateForSave(reader, writer));
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("reader_plugin_config.auth.accessKey"));
        assertTrue(ex.getMessage().contains("writer_plugin_config.password"));
        assertTrue(ex.getMessage().contains("writer_plugin_config.nested[0].secretKey"));
        assertTrue(ex.getMessage().contains("密码等敏感凭据只能填在采集源或目标端配置中"));
        assertFalse(ex.getMessage().contains("ak123"));
        assertFalse(ex.getMessage().contains("p1"));
        assertFalse(AuditSanitizer.isSensitiveKey("hasStoredPassword"));
    }

    @Test
    void reconcilesLegacyPluginSecretsWithConstantTimeExactMatchAndZeroSideEffects() throws Exception
    {
        JsonNode original = objectMapper.readTree("{\"fetchSize\":2000,\"password\":\"ExactPass!1\"}");
        JsonNode reconciled = validator.reconcileForRender(
            original, PluginConfigSecretValidator.READER_ROOT, "ExactPass!1", 42L, "db.t1 -> ods.t1");

        // Working copy drops the redundant sensitive key while original entity node stays intact.
        assertFalse(reconciled.has("password"));
        assertEquals(2000, reconciled.get("fetchSize").asInt());
        assertTrue(original.has("password"));

        // Leading/trailing space or case difference must NOT match (strict constant-time byte equality).
        PluginSecretConflictException spaceMismatch = assertThrows(
            PluginSecretConflictException.class,
            () -> validator.reconcileForRender(
                objectMapper.readTree("{\"password\":\"ExactPass!1 \"}"),
                PluginConfigSecretValidator.WRITER_ROOT,
                "ExactPass!1",
                42L,
                "db.t1 -> ods.t1"));
        assertEquals(400, spaceMismatch.getCode());
        assertTrue(spaceMismatch.getMessage().contains("writer_plugin_config.password"));
        assertTrue(spaceMismatch.getMessage().contains("仅影响该表"));
        assertFalse(spaceMismatch.getMessage().contains("ExactPass!1"));

        // Missing managed credential (e.g. HDFS writer) also rejects.
        assertThrows(
            PluginSecretConflictException.class,
            () -> validator.reconcileForRender(
                objectMapper.readTree("{\"password\":\"anything\"}"),
                PluginConfigSecretValidator.WRITER_ROOT,
                (String) null,
                42L,
                "db.t1 -> ods.t1"));
    }

    @Test
    void injectsSpecialCharacterPasswordsViaJsonAstWithoutSecondarySubstitution() throws Exception
    {
        String template = """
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
                    "name": "doriswriter",
                    "parameter": {
                      "username": "dst_user",
                      "password": "${__ADDAX_TARGET_PASSWORD__}"
                    }
                  }
                }
              }
            }
            """;

        assertTrue(injector.validateCachedTemplate(template).valid());

        String specialSourcePass = "p@ss${biz_date}\\\"line1\nline2${__ADDAX_TARGET_PASSWORD__}";
        String specialTargetPass = "tgt\\\"${curr_date}\n\\end";

        String executable = injector.injectCredentials(template, specialSourcePass, specialTargetPass);
        JsonNode parsed = objectMapper.readTree(executable);
        assertEquals(specialSourcePass, parsed.at("/job/content/reader/parameter/password").asText());
        assertEquals(specialTargetPass, parsed.at("/job/content/writer/parameter/password").asText());

        // Elasticsearch accessKey slot also injects cleanly via AST.
        String esTemplate = """
            {"job":{"content":{"reader":{"name":"elasticsearchreader","parameter":{"accessId":"u","accessKey":"${__ADDAX_SOURCE_PASSWORD__}"}},"writer":{"name":"hdfswriter","parameter":{}}}}}
            """;
        assertTrue(injector.validateCachedTemplate(esTemplate).valid());
        String esExec = injector.injectCredentials(esTemplate, specialSourcePass, "");
        assertEquals(specialSourcePass, objectMapper.readTree(esExec).at("/job/content/reader/parameter/accessKey").asText());
    }

    @Test
    void rejectsLegacyPlaintextOrUnexpectedSensitiveKeysInCachedTemplate()
    {
        String legacyPlaintextCache = """
            {"job":{"content":{"reader":{"parameter":{"password":"plain-pass"}},"writer":{"parameter":{"password":"${__ADDAX_TARGET_PASSWORD__}"}}}}}
            """;
        assertFalse(injector.validateCachedTemplate(legacyPlaintextCache).valid());

        String rogueNestedSecret = """
            {"job":{"content":{"reader":{"parameter":{"password":"${__ADDAX_SOURCE_PASSWORD__}","extra":{"secretKey":"leaked"}}},"writer":{"parameter":{"password":"${__ADDAX_TARGET_PASSWORD__}"}}}}}
            """;
        assertFalse(injector.validateCachedTemplate(rogueNestedSecret).valid());
    }

    @Test
    void executionServiceRedactsJobSnapshotRecursivelyAndComputesSingleDigest() throws Exception
    {
        EtlExecutionRepo repo = mock(EtlExecutionRepo.class);
        when(repo.save(any(EtlExecution.class))).thenAnswer(inv -> inv.getArgument(0));
        ColumnMappingService mappingService = mock(ColumnMappingService.class);
        when(mappingService.resolve(100L)).thenReturn(List.of());

        EtlExecutionService execService = new EtlExecutionService(repo, mappingService, objectMapper, injector);
        VwEtlTableWithSource table = new VwEtlTableWithSource();
        table.setId(100L);
        table.setSid(1);
        table.setSourceDb("src");
        table.setSourceTable("t1");
        table.setTargetDb("ods");
        table.setTargetTable("t1");

        String executableJob = """
            {"job":{"content":{"reader":{"parameter":{"password":"RealSourcePass!","nested":{"token":"Tok999"}}},"writer":{"parameter":{"password":"RealTargetPass!"}}}}}
            """;

        execService.start(table, executableJob, LocalDate.of(2026, 12, 18), 10L, 1);

        ArgumentCaptor<EtlExecution> captor = ArgumentCaptor.forClass(EtlExecution.class);
        org.mockito.Mockito.verify(repo).save(captor.capture());
        EtlExecution saved = captor.getValue();

        assertFalse(saved.getJobSnapshot().contains("RealSourcePass!"));
        assertFalse(saved.getJobSnapshot().contains("RealTargetPass!"));
        assertFalse(saved.getJobSnapshot().contains("Tok999"));
        JsonNode snapTree = objectMapper.readTree(saved.getJobSnapshot());
        assertEquals("[REDACTED]", snapTree.at("/job/content/reader/parameter/password").asText());
        assertEquals("[REDACTED]", snapTree.at("/job/content/reader/parameter/nested/token").asText());
        assertEquals("[REDACTED]", snapTree.at("/job/content/writer/parameter/password").asText());

        String expectedDigest = JobCredentialInjector.sha256(saved.getJobSnapshot());
        assertEquals(expectedDigest, saved.getJobDigest());
        assertEquals(expectedDigest, saved.getConfigSnapshot().at("/execution/jobDigest").asText());
    }

    @Test
    void creates0600TempFilesAndCleansStaleLeftovers(@TempDir Path tempDir) throws Exception
    {
        Path restricted = SecureTempFiles.writeRestrictedFile(tempDir.resolve("run.json"), "{\"ok\":true}");
        assertTrue(Files.exists(restricted));
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(restricted);
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms);
        }

        // Simulate past-day directory leftover + stale today file + fresh active today file.
        LocalDate today = LocalDate.of(2026, 12, 18);
        Instant now = Instant.parse("2026-12-18T10:00:00Z");
        Path jobRoot = tempDir.resolve("job");
        Path pastDir = jobRoot.resolve("2026-12-17");
        Path todayDir = jobRoot.resolve("2026-12-18");
        Files.createDirectories(pastDir);
        Files.createDirectories(todayDir);

        Path pastFile = Files.writeString(pastDir.resolve("old.json"), "{}");
        Path staleToday = Files.writeString(todayDir.resolve("stale.json"), "{}");
        Files.setLastModifiedTime(staleToday, FileTime.from(now.minus(8, ChronoUnit.HOURS)));
        Path freshToday = Files.writeString(todayDir.resolve("active.json"), "{}");
        Files.setLastModifiedTime(freshToday, FileTime.from(now.minus(10, ChronoUnit.MINUTES)));

        TempJobFileCleaner cleaner = new TempJobFileCleaner(6);
        int removed = cleaner.cleanup(jobRoot, today, now);
        assertEquals(2, removed);
        assertFalse(Files.exists(pastFile));
        assertFalse(Files.exists(pastDir));
        assertFalse(Files.exists(staleToday));
        assertTrue(Files.exists(freshToday));
    }

    @Test
    void getAddaxJobReturnsStructuredSnapshotOrOnDemandTemplate()
    {
        AuthzService authz = mock(AuthzService.class);
        EtlExecutionService execService = mock(EtlExecutionService.class);
        JobContentService jobContentService = mock(JobContentService.class);

        TableController controller = new TableController(
            null, authz, null, null, null, null, null, null, null, null, null, null,
            jobContentService, null, execService, null);

        // 1. Table with at least one non-blank snapshot returns kind="snapshot".
        when(execService.latestJobSnapshot(1L)).thenReturn(Optional.of("{\"job\":{\"snapshot\":true}}"));
        AddaxJobView snapResp = controller.getAddaxJob(1L).getBody();
        assertNotNull(snapResp);
        assertEquals(AddaxJobView.KIND_SNAPSHOT, snapResp.kind());
        assertEquals("{\"job\":{\"snapshot\":true}}", snapResp.job());

        // 2. Table with no snapshot at all (never executed OR legacy executions without snapshots) falls back to template.
        when(execService.latestJobSnapshot(2L)).thenReturn(Optional.empty());
        when(jobContentService.resolveOrRenderPlaceholderTemplate(2L))
            .thenReturn("{\"job\":{\"template\":true}}");
        AddaxJobView tplResp = controller.getAddaxJob(2L).getBody();
        assertNotNull(tplResp);
        assertEquals(AddaxJobView.KIND_TEMPLATE, tplResp.kind());
        assertEquals("{\"job\":{\"template\":true}}", tplResp.job());

        // 3. Render failure (e.g. legacy plugin secret conflict) surfaces Chinese actionable error with key path.
        when(execService.latestJobSnapshot(3L)).thenReturn(Optional.empty());
        when(jobContentService.resolveOrRenderPlaceholderTemplate(3L))
            .thenThrow(new PluginSecretConflictException(
                3L, "src.t3 -> ods.t3", List.of("reader_plugin_config.password")));
        ApiException conflictEx = assertThrows(ApiException.class, () -> controller.getAddaxJob(3L));
        assertEquals(400, conflictEx.getCode());
        assertTrue(conflictEx.getMessage().contains("reader_plugin_config.password"));

        // 4. Incremental position unavailable and missing table surface Chinese actionable errors.
        when(execService.latestJobSnapshot(4L)).thenReturn(Optional.empty());
        when(jobContentService.resolveOrRenderPlaceholderTemplate(4L))
            .thenThrow(new ApiException(400, "目标端增量位点不可用，请检查目标端连接或按业务日期补采"));
        ApiException incEx = assertThrows(ApiException.class, () -> controller.getAddaxJob(4L));
        assertEquals(400, incEx.getCode());
        assertEquals("目标端增量位点不可用，请检查目标端连接或按业务日期补采", incEx.getMessage());

        when(execService.latestJobSnapshot(5L)).thenReturn(Optional.empty());
        when(jobContentService.resolveOrRenderPlaceholderTemplate(5L))
            .thenThrow(new ApiException(404, "采集表不存在"));
        ApiException notFoundEx = assertThrows(ApiException.class, () -> controller.getAddaxJob(5L));
        assertEquals(404, notFoundEx.getCode());
        assertEquals("采集表不存在", notFoundEx.getMessage());

        // 5. Per-execution job endpoint returns Chinese 404 when that execution has no snapshot.
        when(execService.jobSnapshot(1L, 99L)).thenReturn(Optional.empty());
        var execJobResp = controller.getExecutionJob(1L, 99L);
        assertEquals(404, execJobResp.getStatusCode().value());
        assertEquals("该次执行没有保存任务快照", execJobResp.getBody());
    }

    @Test
    void latestJobSnapshotInspectsOnlyMostRecentExecutionSoStaleSnapshotsNeverMaskNewFailures()
    {
        EtlExecutionRepo repo = mock(EtlExecutionRepo.class);
        EtlExecutionService execService = new EtlExecutionService(
            repo, mock(ColumnMappingService.class), objectMapper, injector);

        EtlExecution withSnapshot = new EtlExecution();
        withSnapshot.setJobSnapshot("{\"job\":{\"ok\":true}}");
        when(repo.findTop1ByTidOrderByStartedAtDescIdDesc(84L)).thenReturn(Optional.of(withSnapshot));
        assertEquals(Optional.of("{\"job\":{\"ok\":true}}"), execService.latestJobSnapshot(84L));

        // Latest execution lacks a snapshot (e.g. pre-upgrade row or template-stage failure) -> Optional.empty().
        EtlExecution withoutSnapshot = new EtlExecution();
        withoutSnapshot.setJobSnapshot(null);
        when(repo.findTop1ByTidOrderByStartedAtDescIdDesc(85L)).thenReturn(Optional.of(withoutSnapshot));
        assertEquals(Optional.empty(), execService.latestJobSnapshot(85L));

        EtlExecution blankSnapshot = new EtlExecution();
        blankSnapshot.setJobSnapshot("   ");
        when(repo.findTop1ByTidOrderByStartedAtDescIdDesc(86L)).thenReturn(Optional.of(blankSnapshot));
        assertEquals(Optional.empty(), execService.latestJobSnapshot(86L));
    }

    @Test
    void encryptionStatusCacheSharesScanWithinTtlAndRefreshesOnInvalidationOrExpiry()
    {
        SecretCipher cipher = SecretCipher.fromRawKeys(
            "t9K4mQ8xR2vN7pL5wZ1jH6cF3bY0sD9eA4uG8nP2qX5mW7kT", null, null, null);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        SecretMigrationEngine.ZeroDecryptStatus firstStatus = new SecretMigrationEngine.ZeroDecryptStatus(
            new SecretMigrationEngine.SecretBucketStats(1, 1, 0, 0, 0, 0, 0),
            new SecretMigrationEngine.SecretBucketStats(0, 0, 0, 0, 0, 0, 0),
            new SecretMigrationEngine.SecretBucketStats(0, 0, 0, 0, 0, 0, 0),
            1, List.of(101L)
        );
        when(jdbc.execute(any(ConnectionCallback.class))).thenReturn(firstStatus);

        AtomicReference<Instant> currentInstant = new AtomicReference<>(Instant.parse("2026-12-18T10:00:00Z"));
        Clock mutableClock = new Clock()
        {
            @Override
            public ZoneId getZone()
            {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone)
            {
                return this;
            }

            @Override
            public Instant instant()
            {
                return currentInstant.get();
            }
        };

        SecretMigrationService service = new SecretMigrationService(
            jdbc, cipher, objectMapper, validator, injector,
            mock(WorkerHeartbeatService.class), mock(MasterElectionService.class),
            new MockEnvironment(), Duration.ofSeconds(30), mutableClock);

        // Initial call populates cache; subsequent status + legacy table ID calls within 30s reuse it.
        assertEquals(1, service.getEncryptionStatus().legacyPluginSecretTableCount());
        currentInstant.set(currentInstant.get().plusSeconds(15));
        assertEquals(1, service.getEncryptionStatus().legacyPluginSecretTableCount());
        assertEquals(List.of(101L), service.findLegacyPluginSecretTableIds());
        verify(jdbc, times(1)).execute(any(ConnectionCallback.class));

        // Active invalidation event forces a fresh DB scan immediately.
        service.onEncryptionStatusInvalidated(new EncryptionStatusInvalidatedEvent("source_updated"));
        assertEquals(1, service.getEncryptionStatus().legacyPluginSecretTableCount());
        verify(jdbc, times(2)).execute(any(ConnectionCallback.class));

        // Advancing past 30s TTL also expires the cache.
        currentInstant.set(currentInstant.get().plusSeconds(31));
        assertEquals(List.of(101L), service.findLegacyPluginSecretTableIds());
        verify(jdbc, times(3)).execute(any(ConnectionCallback.class));
    }

    @Test
    void tempJobFileCleanerExtendsThresholdForLongRunningJobsAndProtectsActiveLeases(@TempDir Path tempDir)
        throws Exception
    {
        LocalDate today = LocalDate.of(2026, 12, 18);
        Instant now = Instant.parse("2026-12-18T12:00:00Z");
        Path jobRoot = tempDir.resolve("job");
        Path todayDir = jobRoot.resolve("2026-12-18");
        Files.createDirectories(todayDir);

        // max_runtime = 8h -> effective stale cutoff = max(6h, 8h + 1h) = 9h
        Path withinRuntime = Files.writeString(todayDir.resolve("ods.t_long_20261218.json"), "{}");
        Files.setLastModifiedTime(withinRuntime, FileTime.from(now.minus(7, ChronoUnit.HOURS)));

        Path activeLeaseFile = Files.writeString(todayDir.resolve("ods.t_running_20261218.json"), "{}");
        Files.setLastModifiedTime(activeLeaseFile, FileTime.from(now.minus(10, ChronoUnit.HOURS)));

        Path orphanedStale = Files.writeString(todayDir.resolve("ods.t_orphan_20261218.json"), "{}");
        Files.setLastModifiedTime(orphanedStale, FileTime.from(now.minus(10, ChronoUnit.HOURS)));

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(28_800L); // 8 hours
        doAnswer(inv -> {
            RowCallbackHandler handler = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn("ods");
            when(rs.getString(2)).thenReturn("t_running");
            handler.processRow(rs);
            return null;
        }).when(jdbc).query(anyString(), any(RowCallbackHandler.class));

        TempJobFileCleaner cleaner = new TempJobFileCleaner(6, jdbc);
        assertEquals(Duration.ofHours(9), cleaner.resolveEffectiveStaleAge());

        int removed = cleaner.cleanup(jobRoot, today, now);
        assertEquals(1, removed);
        assertTrue(Files.exists(withinRuntime), "File within max_runtime + 1h must survive");
        assertTrue(Files.exists(activeLeaseFile), "File belonging to active running lease must survive");
        assertFalse(Files.exists(orphanedStale), "Orphaned file older than effective threshold must be cleaned");

        // Fail-safe: if active running leases query fails, today's dir must be skipped completely.
        Path anotherStale = Files.writeString(todayDir.resolve("ods.t_stale2_20261218.json"), "{}");
        Files.setLastModifiedTime(anotherStale, FileTime.from(now.minus(12, ChronoUnit.HOURS)));
        doThrow(new RuntimeException("DB unavailable"))
            .when(jdbc).query(anyString(), any(RowCallbackHandler.class));

        assertEquals(0, cleaner.cleanup(jobRoot, today, now));
        assertTrue(Files.exists(anotherStale), "Today's files must be preserved when running lease query fails");
    }
}
