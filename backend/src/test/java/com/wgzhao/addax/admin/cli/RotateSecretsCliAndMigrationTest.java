package com.wgzhao.addax.admin.cli;

import com.wgzhao.addax.admin.controller.ClusterController;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService.WorkerInfo;
import com.wgzhao.addax.admin.security.JobCredentialInjector;
import com.wgzhao.addax.admin.security.PluginConfigSecretValidator;
import com.wgzhao.addax.admin.security.SecretCipher;
import com.wgzhao.addax.admin.security.SecretMigrationEngine;
import com.wgzhao.addax.admin.security.SecretMigrationService;
import com.wgzhao.addax.admin.service.AuthzService;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RotateSecretsCliAndMigrationTest
{
    private static final String KEY_OLD = "t9K4mQ8xR2vN7pL5wZ1jH6cF3bY0sD9eA4uG8nP2qX5mW7kT";
    private static final String KEY_NEW = "pQ7nV3wM9rX6zK2jH5dG8fS1aE4yU0bN9cL3mW6tR8vP2xJ";

    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    @Test
    void detectsCommandAndParsesArgumentsWithStrictExitCode2Validation()
    {
        assertTrue(RotateSecretsCli.isRotateSecretsCommand(new String[] {"--rotate-secrets"}));
        assertTrue(RotateSecretsCli.isRotateSecretsCommand(new String[] {"rotate-secrets", "--apply"}));
        assertFalse(RotateSecretsCli.isRotateSecretsCommand(new String[] {"--reset-password"}));

        var defaults = RotateSecretsCli.parseArgs(new String[] {"--rotate-secrets"});
        assertFalse(defaults.apply());
        assertFalse(defaults.json());
        assertFalse(defaults.scrubJobSnapshots());
        assertEquals(SecretMigrationEngine.Scope.ALL, defaults.scope());

        var full = RotateSecretsCli.parseArgs(new String[] {
            "--rotate-secrets", "--apply", "--json", "--scope=target", "--scrub-job-snapshots"
        });
        assertTrue(full.apply());
        assertTrue(full.json());
        assertTrue(full.scrubJobSnapshots());
        assertEquals(SecretMigrationEngine.Scope.TARGET, full.scope());

        assertThrows(IllegalArgumentException.class, () ->
            RotateSecretsCli.parseArgs(new String[] {"--rotate-secrets", "--dry-run", "--apply"}));
        assertThrows(IllegalArgumentException.class, () ->
            RotateSecretsCli.parseArgs(new String[] {"--rotate-secrets", "--scope=bogus"}));
        assertThrows(IllegalArgumentException.class, () ->
            RotateSecretsCli.parseArgs(new String[] {"--rotate-secrets", "--unknown-flag"}));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = RotateSecretsCli.run(
            new String[] {"--rotate-secrets", "--unknown"},
            Map.of(), new Properties(), null, new PrintStream(out), new PrintStream(err), cfg -> mock(Connection.class));
        assertEquals(2, code);
    }

    @Test
    void returnsExitCode3WhenSecretKeyMissingOrInvalidAndPrintsHelpWithIrreversibleNotice()
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int helpCode = RotateSecretsCli.run(
            new String[] {"--rotate-secrets", "--help"},
            Map.of(), new Properties(), null, new PrintStream(out), new PrintStream(err), cfg -> mock(Connection.class));
        assertEquals(0, helpCode);
        String helpText = out.toString(StandardCharsets.UTF_8);
        assertTrue(helpText.contains("不可逆"));
        assertTrue(helpText.contains("pg_dump"));

        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ByteArrayOutputStream err2 = new ByteArrayOutputStream();
        int missingKeyCode = RotateSecretsCli.run(
            new String[] {"--rotate-secrets"},
            Map.of(), new Properties(), null, new PrintStream(out2), new PrintStream(err2), cfg -> mock(Connection.class));
        assertEquals(3, missingKeyCode);
        assertTrue(err2.toString(StandardCharsets.UTF_8).contains("ADDAX_SECRET_KEY"));
    }

    @Test
    void zeroDecryptStatusNeverCallsDecryptAndCountsLegacyPluginSecretTables() throws Exception
    {
        SecretCipher cipherSpy = spy(SecretCipher.fromRawKeys(KEY_NEW, KEY_OLD, null, null));
        SecretCipher oldCipher = SecretCipher.fromRawKeys(KEY_OLD, null, null, null);
        String curCt = cipherSpy.encrypt("p1");
        String prevCt = oldCipher.encrypt("p2");

        Connection conn = mockStatusConnection(
            List.of(curCt, prevCt, "plaintext-pass", "enc:v9:broken"),
            List.of(
                "{\"url\":\"jdbc:mysql://h/d\",\"password\":\"" + curCt + "\"}",
                "{\"url\":\"jdbc:mysql://h/d\",\"password\":\"plain-target\"}"
            ),
            List.of("v1:AAAAAAAAAAAAAAAA:BBBBBBBBBBBBBBBBBBBBBBBB", curCt),
            List.of(
                new Object[] {101L, "{\"fetchSize\":100}", "{\"nested\":{\"password\":\"x\"}}"},
                new Object[] {102L, "{\"fetchSize\":200}", "{\"batchSize\":500}"}
            )
        );

        var status = SecretMigrationEngine.inspectStatusZeroDecrypt(
            conn, cipherSpy, objectMapper, new PluginConfigSecretValidator());

        verify(cipherSpy, never()).decrypt(any(), any());
        verify(cipherSpy, never()).decryptAlertConfig(any(), any());

        assertEquals(4, status.sources().totalWithSecret());
        assertEquals(1, status.sources().currentKeyCount());
        assertEquals(1, status.sources().previousKeyCount());
        assertEquals(1, status.sources().plaintextCount());
        assertEquals(1, status.sources().invalidFormatCount());

        assertEquals(2, status.targets().totalWithSecret());
        assertEquals(1, status.targets().currentKeyCount());
        assertEquals(1, status.targets().plaintextCount());

        assertEquals(2, status.alertChannels().totalWithSecret());
        assertEquals(1, status.alertChannels().legacyV1Count());
        assertEquals(1, status.alertChannels().currentKeyCount());

        assertEquals(1, status.legacyPluginSecretTableCount());
        assertEquals(List.of(101L), status.legacyPluginSecretTableIds());
    }

    @Test
    void autoMigrationRespectsFlagAndBlocksWhenLegacyNodeOnlineOrRedisUnreachable()
    {
        SecretCipher cipher = SecretCipher.fromRawKeys(KEY_NEW, KEY_OLD, null, null);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        WorkerHeartbeatService heartbeat = mock(WorkerHeartbeatService.class);
        MasterElectionService election = mock(MasterElectionService.class);
        when(election.getInstanceId()).thenReturn("node-new");

        // Prepare status with 1 pending plaintext source
        SecretMigrationEngine.ZeroDecryptStatus pendingStatus = new SecretMigrationEngine.ZeroDecryptStatus(
            new SecretMigrationEngine.SecretBucketStats(1, 0, 0, 0, 0, 1, 0),
            new SecretMigrationEngine.SecretBucketStats(0, 0, 0, 0, 0, 0, 0),
            new SecretMigrationEngine.SecretBucketStats(0, 0, 0, 0, 0, 0, 0),
            0, List.of()
        );
        when(jdbc.execute(any(ConnectionCallback.class))).thenReturn(pendingStatus);

        // Default autoMigrate=false does not touch Redis or write DB
        MockEnvironment envOff = new MockEnvironment();
        SecretMigrationService serviceOff = new SecretMigrationService(
            jdbc, cipher, objectMapper, new PluginConfigSecretValidator(),
            new JobCredentialInjector(objectMapper), heartbeat, election, envOff);
        assertFalse(serviceOff.isAutoMigrateEnabled());
        serviceOff.runStartupCheckAndOptionalMigration();
        verify(heartbeat, never()).getAliveWorkersStrict();

        // autoMigrate=true with legacy peer (secretCipherVersion=0) refuses migration
        MockEnvironment envOn = new MockEnvironment().withProperty("ADDAX_SECRET_AUTO_MIGRATE", "true");
        SecretMigrationService serviceOn = new SecretMigrationService(
            jdbc, cipher, objectMapper, new PluginConfigSecretValidator(),
            new JobCredentialInjector(objectMapper), heartbeat, election, envOn);
        assertTrue(serviceOn.isAutoMigrateEnabled());
        when(heartbeat.getAliveWorkersStrict()).thenReturn(List.of(
            new WorkerInfo("node-new", "host-new", 4, 0, 4, 1.0, Map.of(), Map.of(),
                Instant.now(), SecretCipher.CURRENT_VERSION, cipher.getActiveKeyFingerprint()),
            new WorkerInfo("node-old", "host-old", 4, 0, 4, 1.0, Map.of(), Map.of(), Instant.now())
        ));
        serviceOn.runStartupCheckAndOptionalMigration();
        var summary = serviceOn.getEncryptionStatus().lastAutoMigration();
        assertNotNull(summary);
        assertFalse(summary.executed());
        assertTrue(summary.blockedReason().contains("host-old"));

        // Redis unreachable also fails closed
        when(heartbeat.getAliveWorkersStrict()).thenThrow(new RuntimeException("Redis down"));
        serviceOn.runStartupCheckAndOptionalMigration();
        var redisBlocked = serviceOn.getEncryptionStatus().lastAutoMigration();
        assertFalse(redisBlocked.executed());
        assertTrue(redisBlocked.blockedReason().contains("Redis"));
    }

    @Test
    void clusterNodesIncludesFingerprintsOnlyForAdminAndOmitsForNonAdmin()
    {
        WorkerHeartbeatService heartbeat = mock(WorkerHeartbeatService.class);
        MasterElectionService election = mock(MasterElectionService.class);
        AuthzService authz = mock(AuthzService.class);
        when(election.getMasterInstanceId()).thenReturn("inst-1");
        when(heartbeat.getAliveWorkers()).thenReturn(List.of(
            new WorkerInfo("inst-1", "host-1", 3, 1, 4, 1.0, Map.of(), Map.of(),
                Instant.now(), 2, "a1b2c3d4")
        ));

        ClusterController controller = new ClusterController(heartbeat, election, authz);

        when(authz.isAdmin()).thenReturn(true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> adminNodes = (List<Map<String, Object>>) controller.nodes().getBody().get("nodes");
        assertEquals("a1b2c3d4", adminNodes.get(0).get("secretKeyFingerprint"));
        assertEquals(2, adminNodes.get(0).get("secretCipherVersion"));

        when(authz.isAdmin()).thenReturn(false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nonAdminNodes = (List<Map<String, Object>>) controller.nodes().getBody().get("nodes");
        assertFalse(nonAdminNodes.get(0).containsKey("secretKeyFingerprint"));
        assertFalse(nonAdminNodes.get(0).containsKey("secretCipherVersion"));
    }

    @Test
    void v0013MigrationDropsViewWidensPassAndPurgesLegacyJobCache() throws Exception
    {
        ClassPathResource migration = new ClassPathResource(
            "db/migration/V0013__widen_source_pass_for_encryption.sql");
        assertTrue(migration.exists());
        String sql = new String(migration.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(sql.contains("drop view if exists public.vw_etl_table_with_source"));
        assertTrue(sql.contains("alter table public.etl_source alter column pass type text"));
        assertTrue(sql.contains("delete from public.etl_job"));
    }

    @Test
    void scrubJobSnapshotsRecomputesDigestAndConfigSnapshotIdempotently() throws Exception
    {
        SecretCipher cipher = SecretCipher.fromRawKeys(KEY_NEW, null, null, null);
        JobCredentialInjector injector = new JobCredentialInjector(objectMapper);

        String unredactedSnap = "{\"job\":{\"content\":{\"reader\":{\"parameter\":{\"password\":\"OldSecret!\"}},\"writer\":{\"parameter\":{}}}}}";
        String oldDigest = JobCredentialInjector.sha256(unredactedSnap);
        String oldConfig = "{\"execution\":{\"bizDate\":\"2026-12-17\",\"jobPresent\":true,\"jobDigest\":\"" + oldDigest + "\"}}";

        Map<Long, String> snapStore = new LinkedHashMap<>();
        Map<Long, String> digestStore = new LinkedHashMap<>();
        Map<Long, String> configStore = new LinkedHashMap<>();
        snapStore.put(50L, unredactedSnap);
        digestStore.put(50L, oldDigest);
        configStore.put(50L, oldConfig);

        Connection conn = mockScrubConnection(snapStore, digestStore, configStore);

        // 1. Dry-run reports 1 pending scrub without writing
        var dryReport = SecretMigrationEngine.execute(
            conn, cipher, objectMapper, injector,
            new SecretMigrationEngine.Options(false, SecretMigrationEngine.Scope.ALL, true));
        assertEquals(1, dryReport.jobSnapshotsPendingScrub());
        assertEquals(0, dryReport.jobSnapshotsScrubbed());
        assertTrue(snapStore.get(50L).contains("OldSecret!"));

        // 2. Apply redacts snapshot and recomputes both job_digest and config_snapshot.execution.jobDigest
        var applyReport = SecretMigrationEngine.execute(
            conn, cipher, objectMapper, injector,
            new SecretMigrationEngine.Options(true, SecretMigrationEngine.Scope.ALL, true));
        assertEquals(1, applyReport.jobSnapshotsScrubbed());
        assertFalse(snapStore.get(50L).contains("OldSecret!"));
        assertTrue(snapStore.get(50L).contains("[REDACTED]"));
        String expectedDigest = JobCredentialInjector.sha256(snapStore.get(50L));
        assertEquals(expectedDigest, digestStore.get(50L));
        JsonNode updatedCfg = objectMapper.readTree(configStore.get(50L));
        assertEquals(expectedDigest, updatedCfg.at("/execution/jobDigest").asText());

        // 3. Second run is completely idempotent (skippedCurrent=1, scrubbed=0)
        var secondRun = SecretMigrationEngine.execute(
            conn, cipher, objectMapper, injector,
            new SecretMigrationEngine.Options(true, SecretMigrationEngine.Scope.ALL, true));
        assertEquals(0, secondRun.jobSnapshotsScrubbed());
        assertEquals(1, secondRun.jobSnapshotsSkippedCurrent());
    }

    @Test
    void cliDryRunApplyIdempotencyAndPartialFailureExitCode1() throws Exception
    {
        SecretCipher oldCipher = SecretCipher.fromRawKeys(KEY_OLD, null, null, null);
        SecretCipher newCipher = SecretCipher.fromRawKeys(KEY_NEW, KEY_OLD, null, null);

        Map<Integer, String> sourcePasses = new LinkedHashMap<>();
        sourcePasses.put(1, "plain-src-pass");
        sourcePasses.put(2, oldCipher.encrypt("old-key-pass"));
        sourcePasses.put(3, "enc:v2:deadbeef:corrupted:payload"); // corrupted -> isolated failure

        Map<Long, String> jobStore = new LinkedHashMap<>();
        jobStore.put(9L, "{\"job\":{\"content\":{\"reader\":{\"parameter\":{\"password\":\"legacy-plain\"}},\"writer\":{\"parameter\":{}}}}}");

        Map<String, String> env = Map.of(
            "ADDAX_SECRET_KEY", KEY_NEW,
            "ADDAX_SECRET_KEY_PREVIOUS", KEY_OLD
        );

        // 1. Dry-run: exit 1 due to corrupted source #3, zero DB writes, valid JSON output
        ByteArrayOutputStream dryOut = new ByteArrayOutputStream();
        ByteArrayOutputStream dryErr = new ByteArrayOutputStream();
        int dryCode = RotateSecretsCli.run(
            new String[] {"--rotate-secrets", "--json"},
            env, new Properties(), null, new PrintStream(dryOut), new PrintStream(dryErr),
            cfg -> mockRotationConnection(sourcePasses, jobStore));
        assertEquals(1, dryCode);
        assertEquals("plain-src-pass", sourcePasses.get(1));
        assertTrue(jobStore.containsKey(9L));
        JsonNode dryJson = objectMapper.readTree(dryOut.toString(StandardCharsets.UTF_8));
        assertEquals("dry-run", dryJson.get("mode").asText());
        assertEquals(1, dryJson.get("legacyJobCacheFound").asInt());
        assertEquals(1, dryJson.get("failures").size());
        assertFalse(dryOut.toString(StandardCharsets.UTF_8).contains(KEY_NEW));
        assertFalse(dryOut.toString(StandardCharsets.UTF_8).contains("plain-src-pass"));

        // 2. Apply: valid sources #1/#2 encrypted to KEY_NEW, legacy job #9 purged, corrupted #3 stays untouched
        ByteArrayOutputStream applyOut = new ByteArrayOutputStream();
        ByteArrayOutputStream applyErr = new ByteArrayOutputStream();
        int applyCode = RotateSecretsCli.run(
            new String[] {"--rotate-secrets", "--apply", "--json"},
            env, new Properties(), null, new PrintStream(applyOut), new PrintStream(applyErr),
            cfg -> mockRotationConnection(sourcePasses, jobStore));
        assertEquals(1, applyCode);
        assertTrue(sourcePasses.get(1).startsWith("enc:v2:" + newCipher.getActiveKeyFingerprint() + ":"));
        assertTrue(sourcePasses.get(2).startsWith("enc:v2:" + newCipher.getActiveKeyFingerprint() + ":"));
        assertEquals("enc:v2:deadbeef:corrupted:payload", sourcePasses.get(3));
        assertFalse(jobStore.containsKey(9L));
        assertEquals("plain-src-pass", newCipher.decrypt(sourcePasses.get(1), null));
        assertEquals("old-key-pass", newCipher.decrypt(sourcePasses.get(2), null));

        // 3. After fixing source #3, re-run is idempotent and exits 0 (sources #1/#2 skippedCurrent)
        sourcePasses.put(3, "fixed-pass");
        ByteArrayOutputStream rerunOut = new ByteArrayOutputStream();
        int rerunCode = RotateSecretsCli.run(
            new String[] {"--rotate-secrets", "--apply", "--json"},
            env, new Properties(), null, new PrintStream(rerunOut), new PrintStream(applyErr),
            cfg -> mockRotationConnection(sourcePasses, jobStore));
        assertEquals(0, rerunCode);
        JsonNode rerunJson = objectMapper.readTree(rerunOut.toString(StandardCharsets.UTF_8));
        assertEquals(2, rerunJson.at("/sources/skippedCurrent").asInt());
        assertEquals(1, rerunJson.at("/sources/updated").asInt());
        assertEquals(0, rerunJson.get("failures").size());
    }

    @Test
    void securityConfigurationRegistersEncryptionStatusBeforeWildcardGet() throws Exception
    {
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
            "src/main/java/com/wgzhao/addax/admin/config/SecurityConfiguration.java"));
        int encIdx = src.indexOf("/system/encryption-status");
        int wildcardGetIdx = src.indexOf("HttpMethod.GET, \"/**\"");
        assertTrue(encIdx > 0 && wildcardGetIdx > 0 && encIdx < wildcardGetIdx,
            "/system/encryption-status must be registered before GET /** in SecurityConfiguration");
        assertTrue(src.substring(encIdx, wildcardGetIdx).contains("hasAuthority(\"admin\")"));
    }

    @Test
    void casGuardDetectsConcurrentModificationWithoutOverwritingNewerValue() throws Exception
    {
        SecretCipher newCipher = SecretCipher.fromRawKeys(KEY_NEW, KEY_OLD, null, null);
        String concurrentlySaved = newCipher.encrypt("NewerOnlinePass!9");

        Map<Integer, String> sourcePasses = new LinkedHashMap<>();
        sourcePasses.put(1, "old-plain-pass");

        Connection conn = mockRotationConnection(sourcePasses, new LinkedHashMap<>(), () -> {
            // Simulate an online save modifying source #1 after SELECT and before UPDATE.
            sourcePasses.put(1, concurrentlySaved);
        }, null);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exitCode = RotateSecretsCli.run(
            new String[] {"--rotate-secrets", "--apply", "--json"},
            Map.of("ADDAX_SECRET_KEY", KEY_NEW, "ADDAX_SECRET_KEY_PREVIOUS", KEY_OLD),
            new Properties(), null, new PrintStream(out), new PrintStream(err),
            cfg -> conn);

        assertEquals(1, exitCode);
        assertEquals(concurrentlySaved, sourcePasses.get(1), "CAS must not overwrite newer concurrent credential");
        JsonNode json = objectMapper.readTree(out.toString(StandardCharsets.UTF_8));
        assertEquals(0, json.at("/sources/updated").asInt());
        assertEquals(1, json.at("/sources/failed").asInt());
        assertEquals("CONCURRENT_MODIFICATION", json.at("/failures/0/errorCode").asText());
        verify(conn).rollback();
    }

    @Test
    void startupAutoMigrationRecordsSanitizedAuditEventAndInvalidatesCache() throws Exception
    {
        SecretCipher cipher = SecretCipher.fromRawKeys(KEY_NEW, KEY_OLD, null, null);
        Map<Integer, String> sourcePasses = new LinkedHashMap<>();
        sourcePasses.put(1, "legacy-plain-secret");
        List<Map<Integer, String>> capturedAuditParams = new ArrayList<>();

        Connection conn = mockRotationConnection(sourcePasses, new LinkedHashMap<>(), null, capturedAuditParams);

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AtomicInteger statusScans = new AtomicInteger(0);
        when(jdbc.execute(any(ConnectionCallback.class))).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            ConnectionCallback<Object> cb = inv.getArgument(0);
            Object result = cb.doInConnection(conn);
            if (result instanceof SecretMigrationEngine.ZeroDecryptStatus) {
                statusScans.incrementAndGet();
            }
            return result;
        });

        WorkerHeartbeatService heartbeat = mock(WorkerHeartbeatService.class);
        MasterElectionService election = mock(MasterElectionService.class);
        when(election.getInstanceId()).thenReturn("node-new");
        when(heartbeat.getAliveWorkersStrict()).thenReturn(List.of(
            new WorkerInfo("node-new", "host-new", 4, 0, 4, 1.0, Map.of(), Map.of(),
                Instant.now(), SecretCipher.CURRENT_VERSION, cipher.getActiveKeyFingerprint())
        ));

        MockEnvironment envOn = new MockEnvironment().withProperty("ADDAX_SECRET_AUTO_MIGRATE", "true");
        SecretMigrationService service = new SecretMigrationService(
            jdbc, cipher, objectMapper, new PluginConfigSecretValidator(),
            new JobCredentialInjector(objectMapper), heartbeat, election, envOn);

        service.runStartupCheckAndOptionalMigration();

        assertTrue(sourcePasses.get(1).startsWith("enc:v2:" + cipher.getActiveKeyFingerprint() + ":"));
        assertEquals("legacy-plain-secret", cipher.decrypt(sourcePasses.get(1), null));
        assertEquals(1, capturedAuditParams.size(), "Startup auto-migration must record an audit_event");
        Map<Integer, String> auditRow = capturedAuditParams.get(0);
        assertEquals("startup-auto-migrate", auditRow.get(2));
        assertEquals(SecretMigrationEngine.AUDIT_ACTION, auditRow.get(3));
        assertEquals(cipher.getActiveKeyFingerprint(), auditRow.get(4));
        assertEquals("startup-auto-migrate", auditRow.get(5));
        assertEquals("SUCCESS", auditRow.get(6));
        assertFalse(auditRow.get(8).contains("legacy-plain-secret"));
        assertFalse(auditRow.get(8).contains(KEY_NEW));

        // Cache was invalidated after auto-migration so the next status call re-scans and sees 0 plaintext.
        var freshStatus = service.getEncryptionStatus();
        assertEquals(2, statusScans.get());
        assertEquals(0, freshStatus.sources().plaintextCount());
        assertEquals(1, freshStatus.sources().currentKeyCount());
        assertNotNull(freshStatus.lastAutoMigration());
        assertTrue(freshStatus.lastAutoMigration().executed());
        assertEquals(1, freshStatus.lastAutoMigration().succeededCount());
    }

    private static Connection mockRotationConnection(
        Map<Integer, String> sourcePasses,
        Map<Long, String> jobStore)
        throws java.sql.SQLException
    {
        return mockRotationConnection(sourcePasses, jobStore, null, null);
    }

    private static Connection mockRotationConnection(
        Map<Integer, String> sourcePasses,
        Map<Long, String> jobStore,
        Runnable beforeSourceUpdate,
        List<Map<Integer, String>> capturedAuditParams)
        throws java.sql.SQLException
    {
        Connection conn = mock(Connection.class);
        DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(conn.getMetaData()).thenReturn(meta);
        when(conn.getAutoCommit()).thenReturn(true);

        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            PreparedStatement ps = mock(PreparedStatement.class);
            if (sql.contains("SELECT pass FROM public.etl_source")) {
                List<Object[]> rows = new ArrayList<>();
                sourcePasses.values().forEach(pass -> rows.add(new Object[] {pass}));
                ResultSet rs = multiColumnRs(rows);
                when(ps.executeQuery()).thenReturn(rs);
            }
            else if (sql.contains("FROM public.etl_source")) {
                List<Object[]> rows = new ArrayList<>();
                sourcePasses.forEach((id, pass) -> rows.add(new Object[] {id, "src-" + id, pass}));
                ResultSet rs = multiColumnRs(rows);
                when(ps.executeQuery()).thenReturn(rs);
            }
            else if (sql.startsWith("UPDATE public.etl_source")) {
                String[] newPass = new String[1];
                String[] expectedOldPass = new String[1];
                int[] idHolder = new int[1];
                doAnswer(a -> {
                    int idx = a.getArgument(0);
                    String val = a.getArgument(1);
                    if (idx == 1) {
                        newPass[0] = val;
                    }
                    else if (idx == 3) {
                        expectedOldPass[0] = val;
                    }
                    return null;
                }).when(ps).setString(anyInt(), anyString());
                doAnswer(a -> {
                    idHolder[0] = a.getArgument(1);
                    return null;
                }).when(ps).setInt(anyInt(), anyInt());
                when(ps.executeUpdate()).thenAnswer(a -> {
                    if (beforeSourceUpdate != null) {
                        beforeSourceUpdate.run();
                    }
                    if (!Objects.equals(sourcePasses.get(idHolder[0]), expectedOldPass[0])) {
                        return 0;
                    }
                    sourcePasses.put(idHolder[0], newPass[0]);
                    return 1;
                });
            }
            else if (sql.startsWith("DELETE FROM public.etl_job")) {
                long[] tidHolder = new long[1];
                doAnswer(a -> {
                    tidHolder[0] = a.getArgument(1);
                    return null;
                }).when(ps).setLong(anyInt(), anyLong());
                when(ps.executeUpdate()).thenAnswer(a -> {
                    jobStore.remove(tidHolder[0]);
                    return 1;
                });
            }
            else if (sql.contains("FROM public.etl_job")) {
                List<Object[]> rows = new ArrayList<>();
                jobStore.forEach((tid, job) -> rows.add(new Object[] {tid, job}));
                ResultSet rs = multiColumnRs(rows);
                when(ps.executeQuery()).thenReturn(rs);
            }
            else if (sql.trim().startsWith("INSERT INTO public.audit_event")) {
                Map<Integer, String> params = new LinkedHashMap<>();
                doAnswer(a -> {
                    params.put(a.getArgument(0), a.getArgument(1));
                    return null;
                }).when(ps).setString(anyInt(), anyString());
                when(ps.executeUpdate()).thenAnswer(a -> {
                    if (capturedAuditParams != null) {
                        capturedAuditParams.add(params);
                    }
                    return 1;
                });
            }
            else {
                ResultSet rs = multiColumnRs(List.of());
                when(ps.executeQuery()).thenReturn(rs);
            }
            return ps;
        });
        return conn;
    }

    private static Connection mockStatusConnection(
        List<String> sourcePasses,
        List<String> targetConfigs,
        List<String> alertCts,
        List<Object[]> tablePluginRows)
        throws Exception
    {
        Connection conn = mock(Connection.class);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            PreparedStatement ps = mock(PreparedStatement.class);
            if (sql.contains("FROM public.etl_source")) {
                ResultSet rs = singleColumnRs(sourcePasses);
                when(ps.executeQuery()).thenReturn(rs);
            }
            else if (sql.contains("FROM public.etl_target")) {
                ResultSet rs = singleColumnRs(targetConfigs);
                when(ps.executeQuery()).thenReturn(rs);
            }
            else if (sql.contains("FROM public.alert_channel")) {
                ResultSet rs = singleColumnRs(alertCts);
                when(ps.executeQuery()).thenReturn(rs);
            }
            else if (sql.contains("FROM public.etl_table")) {
                ResultSet rs = multiColumnRs(tablePluginRows);
                when(ps.executeQuery()).thenReturn(rs);
            }
            return ps;
        });
        return conn;
    }

    private static Connection mockScrubConnection(
        Map<Long, String> snapStore,
        Map<Long, String> digestStore,
        Map<Long, String> configStore)
        throws Exception
    {
        Connection conn = mock(Connection.class);
        DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(conn.getMetaData()).thenReturn(meta);
        when(conn.getAutoCommit()).thenReturn(true);

        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            PreparedStatement ps = mock(PreparedStatement.class);
            if (sql.contains("FROM public.etl_execution")) {
                List<Object[]> rows = new ArrayList<>();
                snapStore.forEach((id, snap) ->
                    rows.add(new Object[] {id, 10L, snap, digestStore.get(id), configStore.get(id)}));
                ResultSet rs = multiColumnRs(rows);
                when(ps.executeQuery()).thenReturn(rs);
            }
            else if (sql.startsWith("UPDATE public.etl_execution")) {
                String[] capturedStr = new String[3];
                long[] capturedId = new long[1];
                doAnswer(a -> {
                    int idx = a.getArgument(0);
                    capturedStr[idx - 1] = a.getArgument(1);
                    return null;
                }).when(ps).setString(anyInt(), anyString());
                doAnswer(a -> {
                    capturedId[0] = a.getArgument(1);
                    return null;
                }).when(ps).setLong(anyInt(), anyLong());
                when(ps.executeUpdate()).thenAnswer(a -> {
                    snapStore.put(capturedId[0], capturedStr[0]);
                    digestStore.put(capturedId[0], capturedStr[1]);
                    if (capturedStr[2] != null) {
                        configStore.put(capturedId[0], capturedStr[2]);
                    }
                    return 1;
                });
            }
            else {
                ResultSet rs = multiColumnRs(List.of());
                when(ps.executeQuery()).thenReturn(rs);
            }
            return ps;
        });
        return conn;
    }

    private static ResultSet singleColumnRs(List<String> values) throws Exception
    {
        List<Object[]> rows = new ArrayList<>();
        for (String v : values) {
            rows.add(new Object[] {v});
        }
        return multiColumnRs(rows);
    }

    private static ResultSet multiColumnRs(List<Object[]> rows) throws java.sql.SQLException
    {
        ResultSet rs = mock(ResultSet.class);
        int[] idx = {-1};
        when(rs.next()).thenAnswer(inv -> ++idx[0] < rows.size());
        when(rs.getString(anyInt())).thenAnswer(inv -> {
            Object val = rows.get(idx[0])[inv.<Integer>getArgument(0) - 1];
            return val == null ? null : String.valueOf(val);
        });
        when(rs.getLong(anyInt())).thenAnswer(inv -> {
            Object val = rows.get(idx[0])[inv.<Integer>getArgument(0) - 1];
            return ((Number) val).longValue();
        });
        when(rs.getInt(anyInt())).thenAnswer(inv -> {
            Object val = rows.get(idx[0])[inv.<Integer>getArgument(0) - 1];
            return ((Number) val).intValue();
        });
        return rs;
    }
}
