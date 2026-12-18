package com.wgzhao.addax.admin.security;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.PrintStream;
import java.net.InetAddress;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Shared JDBC core for idempotent credential encryption/rotation, legacy job-cache cleanup,
 * optional job-snapshot scrubbing, and zero-decryption observability statistics.
 *
 * <p>Used identically by the standalone offline {@code rotate-secrets} CLI and the online
 * Spring service so both share one advisory lock, one per-record atomic transaction model,
 * and one set of classification/audit semantics.</p>
 */
public final class SecretMigrationEngine
{
    public static final long ADVISORY_LOCK_KEY = 662012025L;
    public static final String AUDIT_ACTION = "SECRETS_ROTATED";

    private SecretMigrationEngine()
    {
    }

    public enum Scope
    {
        ALL,
        SOURCE,
        TARGET,
        ALERT;

        public static Scope parse(String raw)
        {
            if (raw == null || raw.isBlank()) {
                return ALL;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "all" -> ALL;
                case "source", "sources" -> SOURCE;
                case "target", "targets" -> TARGET;
                case "alert", "alerts" -> ALERT;
                default -> throw new IllegalArgumentException(
                    "Invalid --scope value '" + raw + "'. Expected one of: all, source, target, alert.");
            };
        }

        public boolean includesSource()
        {
            return this == ALL || this == SOURCE;
        }

        public boolean includesTarget()
        {
            return this == ALL || this == TARGET;
        }

        public boolean includesAlert()
        {
            return this == ALL || this == ALERT;
        }
    }

    public record Options(boolean apply, Scope scope, boolean scrubJobSnapshots)
    {
    }

    public record TableStats(
        long scanned,
        long pendingMigrate,
        long pendingRotate,
        long updated,
        long skippedCurrent,
        long failed
    )
    {
        public static TableStats empty()
        {
            return new TableStats(0, 0, 0, 0, 0, 0);
        }
    }

    public record SecretBucketStats(
        long totalWithSecret,
        long currentKeyCount,
        long previousKeyCount,
        long otherKeyCount,
        long legacyV1Count,
        long plaintextCount,
        long invalidFormatCount
    )
    {
        public long pendingAttentionCount()
        {
            return previousKeyCount + otherKeyCount + legacyV1Count + plaintextCount + invalidFormatCount;
        }
    }

    public record ZeroDecryptStatus(
        SecretBucketStats sources,
        SecretBucketStats targets,
        SecretBucketStats alertChannels,
        long legacyPluginSecretTableCount,
        List<Long> legacyPluginSecretTableIds
    )
    {
    }

    public record RecordFailure(
        String resourceType,
        String resourceId,
        String resourceName,
        String errorCode,
        String ciphertextVersion,
        String ciphertextKeyFp,
        String message
    )
    {
    }

    public record MigrationReport(
        boolean apply,
        String scope,
        boolean scrubJobSnapshots,
        String activeKeyFingerprint,
        boolean previousKeyConfigured,
        String previousKeyFingerprint,
        TableStats sources,
        TableStats targets,
        TableStats alertChannels,
        long legacyJobCacheFound,
        long legacyJobCacheCleaned,
        long jobSnapshotsScanned,
        long jobSnapshotsPendingScrub,
        long jobSnapshotsScrubbed,
        long jobSnapshotsSkippedCurrent,
        long jobSnapshotsFailed,
        List<RecordFailure> failures
    )
    {
        public boolean hasFailures()
        {
            return !failures.isEmpty();
        }

        public long totalUpdated()
        {
            return sources.updated() + targets.updated() + alertChannels.updated()
                + legacyJobCacheCleaned + jobSnapshotsScrubbed;
        }
    }

    /**
     * Collects prefix-based secret counts and recursive plugin-config sensitive key table IDs
     * strictly without calling {@link SecretCipher#decrypt} or {@code Cipher.doFinal}.
     */
    public static ZeroDecryptStatus inspectStatusZeroDecrypt(
        Connection conn,
        SecretCipher cipher,
        ObjectMapper objectMapper,
        PluginConfigSecretValidator pluginValidator)
        throws SQLException
    {
        BucketCounter sourceCounter = new BucketCounter();
        try (PreparedStatement ps = conn.prepareStatement("SELECT pass FROM public.etl_source");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                sourceCounter.record(cipher.classify(rs.getString(1), false));
            }
        }

        BucketCounter targetCounter = new BucketCounter();
        try (PreparedStatement ps = conn.prepareStatement("SELECT connect_config FROM public.etl_target");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String rawJson = rs.getString(1);
                if (rawJson == null || rawJson.isBlank()) {
                    continue;
                }
                try {
                    JsonNode node = objectMapper.readTree(rawJson);
                    if (node != null && node.isObject()) {
                        JsonNode passNode = node.get("password");
                        if (passNode != null && !passNode.isNull()) {
                            targetCounter.record(cipher.classify(passNode.asText(), false));
                        }
                    }
                    else {
                        targetCounter.record(SecretCipher.SecretState.INVALID_FORMAT);
                    }
                }
                catch (Exception ex) {
                    targetCounter.record(SecretCipher.SecretState.INVALID_FORMAT);
                }
            }
        }

        BucketCounter alertCounter = new BucketCounter();
        try (PreparedStatement ps = conn.prepareStatement("SELECT config_ciphertext FROM public.alert_channel");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                alertCounter.record(cipher.classify(rs.getString(1), true));
            }
        }

        List<Long> legacyPluginTableIds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT id, reader_plugin_config, writer_plugin_config FROM public.etl_table "
                + "WHERE retired_at IS NULL AND (reader_plugin_config IS NOT NULL OR writer_plugin_config IS NOT NULL) "
                + "ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long tid = rs.getLong(1);
                JsonNode readerCfg = parseJsonQuietly(objectMapper, rs.getString(2));
                JsonNode writerCfg = parseJsonQuietly(objectMapper, rs.getString(3));
                if (pluginValidator.hasSensitiveKeys(readerCfg, writerCfg)) {
                    legacyPluginTableIds.add(tid);
                }
            }
        }

        return new ZeroDecryptStatus(
            sourceCounter.toStats(),
            targetCounter.toStats(),
            alertCounter.toStats(),
            legacyPluginTableIds.size(),
            List.copyOf(legacyPluginTableIds)
        );
    }

    public static MigrationReport execute(
        Connection conn,
        SecretCipher cipher,
        ObjectMapper objectMapper,
        JobCredentialInjector injector,
        Options options)
        throws SQLException
    {
        boolean locked = false;
        boolean pg = isPostgreSql(conn);
        if (options.apply() && pg) {
            locked = tryAcquireAdvisoryLock(conn);
            if (!locked) {
                throw new IllegalStateException(
                    "Another rotate-secrets or auto-migration job is currently running (PostgreSQL advisory lock "
                        + ADVISORY_LOCK_KEY + " is held).");
            }
        }

        try {
            List<RecordFailure> failures = new ArrayList<>();
            TableStats sourceStats = options.scope().includesSource()
                ? processSources(conn, cipher, options.apply(), failures)
                : TableStats.empty();
            TableStats targetStats = options.scope().includesTarget()
                ? processTargets(conn, cipher, objectMapper, options.apply(), failures)
                : TableStats.empty();
            TableStats alertStats = options.scope().includesAlert()
                ? processAlertChannels(conn, cipher, options.apply(), failures)
                : TableStats.empty();

            JobCacheStats jobCacheStats = options.scope() == Scope.ALL
                ? processLegacyJobCaches(conn, injector, options.apply(), failures)
                : new JobCacheStats(0, 0);

            SnapshotStats snapshotStats = options.scrubJobSnapshots()
                ? processJobSnapshots(conn, objectMapper, injector, options.apply(), pg, failures)
                : new SnapshotStats(0, 0, 0, 0, 0);

            return new MigrationReport(
                options.apply(),
                options.scope().name().toLowerCase(Locale.ROOT),
                options.scrubJobSnapshots(),
                cipher.getActiveKeyFingerprint(),
                cipher.isPreviousKeyConfigured(),
                cipher.getPreviousKeyFingerprint(),
                sourceStats,
                targetStats,
                alertStats,
                jobCacheStats.found(),
                jobCacheStats.cleaned(),
                snapshotStats.scanned(),
                snapshotStats.pendingScrub(),
                snapshotStats.scrubbed(),
                snapshotStats.skippedCurrent(),
                snapshotStats.failed(),
                List.copyOf(failures)
            );
        }
        finally {
            if (locked) {
                releaseAdvisoryLockQuietly(conn);
            }
        }
    }

    public static void recordAuditBestEffort(
        Connection conn,
        MigrationReport report,
        ObjectMapper objectMapper,
        Map<String, String> env,
        PrintStream err)
    {
        recordAuditBestEffort(conn, report, objectMapper, env, err, "cli", "rotate-secrets");
    }

    public static void recordAuditBestEffort(
        Connection conn,
        MigrationReport report,
        ObjectMapper objectMapper,
        Map<String, String> env,
        PrintStream err,
        String actorUsername,
        String resourceName)
    {
        String safeActor = (actorUsername == null || actorUsername.isBlank()) ? "cli" : actorUsername;
        String safeResource = (resourceName == null || resourceName.isBlank()) ? "rotate-secrets" : resourceName;
        String sql = isPostgreSql(conn)
            ? """
                INSERT INTO public.audit_event (
                    event_id, occurred_at, actor_type, actor_username, actor_roles,
                    action, category, severity, resource_type, resource_id, resource_name,
                    outcome, node_id, changed_fields, metadata
                ) VALUES (
                    ?, CURRENT_TIMESTAMP, 'SYSTEM', ?, cast('[]' as jsonb),
                    ?, 'SECURITY', 'CRITICAL', 'SECRET_KEY', ?, ?,
                    ?, ?, cast('[]' as jsonb), cast(? as jsonb)
                )
                """
            : """
                INSERT INTO public.audit_event (
                    event_id, occurred_at, actor_type, actor_username, actor_roles,
                    action, category, severity, resource_type, resource_id, resource_name,
                    outcome, node_id, changed_fields, metadata
                ) VALUES (
                    ?, CURRENT_TIMESTAMP, 'SYSTEM', ?, '[]',
                    ?, 'SECURITY', 'CRITICAL', 'SECRET_KEY', ?, ?,
                    ?, ?, '[]', ?
                )
                """;
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("activeKeyFp", report.activeKeyFingerprint());
        metadata.put("previousKeyConfigured", report.previousKeyConfigured());
        metadata.put("scope", report.scope());
        metadata.put("scrubJobSnapshots", report.scrubJobSnapshots());
        metadata.put("sourcesUpdated", report.sources().updated());
        metadata.put("targetsUpdated", report.targets().updated());
        metadata.put("alertChannelsUpdated", report.alertChannels().updated());
        metadata.put("legacyJobCacheCleaned", report.legacyJobCacheCleaned());
        metadata.put("jobSnapshotsScrubbed", report.jobSnapshotsScrubbed());
        metadata.put("failedCount", report.failures().size());

        try {
            if (!conn.getAutoCommit()) {
                conn.setAutoCommit(true);
            }
            String metaJson = objectMapper.writeValueAsString(metadata);
            String outcome = report.hasFailures() ? "PARTIAL_FAILURE" : "SUCCESS";
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setObject(1, UUID.randomUUID());
                stmt.setString(2, safeActor);
                stmt.setString(3, AUDIT_ACTION);
                stmt.setString(4, report.activeKeyFingerprint());
                stmt.setString(5, safeResource);
                stmt.setString(6, outcome);
                stmt.setString(7, resolveNodeId(env));
                stmt.setString(8, metaJson);
                stmt.executeUpdate();
            }
        }
        catch (Exception ex) {
            if (err != null) {
                err.println("Warning: secret rotation completed, but audit event could not be recorded: " + ex.getMessage());
            }
        }
    }

    private static TableStats processSources(
        Connection conn, SecretCipher cipher, boolean apply, List<RecordFailure> failures)
        throws SQLException
    {
        List<SourceRow> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT id, name, pass FROM public.etl_source ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(new SourceRow(rs.getInt(1), rs.getString(2), rs.getString(3)));
            }
        }

        long scanned = 0;
        long pendingMigrate = 0;
        long pendingRotate = 0;
        long updated = 0;
        long skippedCurrent = 0;
        long failed = 0;

        for (SourceRow row : rows) {
            scanned++;
            SecretCipher.SecretState state = cipher.classify(row.pass(), false);
            if (state == SecretCipher.SecretState.EMPTY || state == SecretCipher.SecretState.CURRENT_KEY) {
                skippedCurrent++;
                continue;
            }
            SecretResourceContext ctx = SecretResourceContext.of("ETL_SOURCE", row.id(), row.name());
            try {
                String plain = cipher.decrypt(row.pass(), ctx);
                if (state == SecretCipher.SecretState.PLAINTEXT) {
                    pendingMigrate++;
                }
                else {
                    pendingRotate++;
                }
                if (apply) {
                    String encrypted = cipher.encrypt(plain);
                    runInSingleRecordTx(conn, () -> {
                        // CAS guard prevents overwriting a newer credential saved concurrently online.
                        try (PreparedStatement upd = conn.prepareStatement(
                            "UPDATE public.etl_source SET pass = ? WHERE id = ? AND pass = ?")) {
                            upd.setString(1, encrypted);
                            upd.setInt(2, row.id());
                            upd.setString(3, row.pass());
                            int affected = upd.executeUpdate();
                            if (affected == 0) {
                                throw new ConcurrentRowModificationException(ctx);
                            }
                        }
                    });
                    updated++;
                }
            }
            catch (ConcurrentRowModificationException ex) {
                failed++;
                failures.add(toConflictFailure(ctx));
            }
            catch (SecretCryptoException ex) {
                failed++;
                failures.add(toFailure(ctx, ex));
            }
            catch (Exception ex) {
                failed++;
                failures.add(new RecordFailure(
                    ctx.resourceType(), ctx.resourceId(), ctx.resourceName(),
                    "UPDATE_FAILED", null, null, ex.getMessage()));
            }
        }
        return new TableStats(scanned, pendingMigrate, pendingRotate, updated, skippedCurrent, failed);
    }

    private static TableStats processTargets(
        Connection conn, SecretCipher cipher, ObjectMapper objectMapper, boolean apply, List<RecordFailure> failures)
        throws SQLException
    {
        List<TargetRow> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT id, name, connect_config FROM public.etl_target ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(new TargetRow(rs.getLong(1), rs.getString(2), rs.getString(3)));
            }
        }

        long scanned = 0;
        long pendingMigrate = 0;
        long pendingRotate = 0;
        long updated = 0;
        long skippedCurrent = 0;
        long failed = 0;

        for (TargetRow row : rows) {
            scanned++;
            if (row.connectConfig() == null || row.connectConfig().isBlank()) {
                skippedCurrent++;
                continue;
            }
            SecretResourceContext ctx = SecretResourceContext.of("ETL_TARGET", row.id(), row.name());
            try {
                JsonNode parsed = objectMapper.readTree(row.connectConfig());
                if (!(parsed instanceof ObjectNode obj)) {
                    throw new SecretCryptoException(
                        SecretErrorCode.CIPHERTEXT_CORRUPTED, ctx, "json", null,
                        "请检查目标端 connect_config JSON 格式",
                        "目标端配置非法 [CIPHERTEXT_CORRUPTED]: " + ctx.formatLabel() + "（connect_config 不是 JSON 对象）");
                }
                JsonNode passNode = obj.get("password");
                String rawPass = passNode == null || passNode.isNull() ? null : passNode.asText();
                SecretCipher.SecretState state = cipher.classify(rawPass, false);
                if (state == SecretCipher.SecretState.EMPTY || state == SecretCipher.SecretState.CURRENT_KEY) {
                    skippedCurrent++;
                    continue;
                }
                String plain = cipher.decrypt(rawPass, ctx);
                if (state == SecretCipher.SecretState.PLAINTEXT) {
                    pendingMigrate++;
                }
                else {
                    pendingRotate++;
                }
                if (apply) {
                    ObjectNode updatedNode = obj.deepCopy();
                    updatedNode.put("password", cipher.encrypt(plain));
                    String serialized = objectMapper.writeValueAsString(updatedNode);
                    runInSingleRecordTx(conn, () -> {
                        // CAS guard prevents overwriting concurrent online target edits.
                        try (PreparedStatement upd = conn.prepareStatement(
                            "UPDATE public.etl_target SET connect_config = ? WHERE id = ? AND connect_config = ?")) {
                            upd.setString(1, serialized);
                            upd.setLong(2, row.id());
                            upd.setString(3, row.connectConfig());
                            int affected = upd.executeUpdate();
                            if (affected == 0) {
                                throw new ConcurrentRowModificationException(ctx);
                            }
                        }
                    });
                    updated++;
                }
            }
            catch (ConcurrentRowModificationException ex) {
                failed++;
                failures.add(toConflictFailure(ctx));
            }
            catch (SecretCryptoException ex) {
                failed++;
                failures.add(toFailure(ctx, ex));
            }
            catch (Exception ex) {
                failed++;
                failures.add(new RecordFailure(
                    ctx.resourceType(), ctx.resourceId(), ctx.resourceName(),
                    SecretErrorCode.CIPHERTEXT_CORRUPTED.name(), "json", null,
                    "目标端配置解析或更新失败: " + ctx.formatLabel() + " (" + ex.getMessage() + ")"));
            }
        }
        return new TableStats(scanned, pendingMigrate, pendingRotate, updated, skippedCurrent, failed);
    }

    private static TableStats processAlertChannels(
        Connection conn, SecretCipher cipher, boolean apply, List<RecordFailure> failures)
        throws SQLException
    {
        List<AlertRow> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT id, name, config_ciphertext FROM public.alert_channel ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(new AlertRow(rs.getLong(1), rs.getString(2), rs.getString(3)));
            }
        }

        long scanned = 0;
        long pendingMigrate = 0;
        long pendingRotate = 0;
        long updated = 0;
        long skippedCurrent = 0;
        long failed = 0;

        for (AlertRow row : rows) {
            scanned++;
            SecretCipher.SecretState state = cipher.classify(row.ciphertext(), true);
            if (state == SecretCipher.SecretState.CURRENT_KEY) {
                skippedCurrent++;
                continue;
            }
            SecretResourceContext ctx = SecretResourceContext.of("ALERT_CHANNEL", row.id(), row.name());
            try {
                String plainJson = cipher.decryptAlertConfig(row.ciphertext(), ctx);
                if (state == SecretCipher.SecretState.LEGACY_V1) {
                    pendingMigrate++;
                }
                else {
                    pendingRotate++;
                }
                if (apply) {
                    String encrypted = cipher.encrypt(plainJson);
                    runInSingleRecordTx(conn, () -> {
                        // CAS guard prevents overwriting concurrent online alert channel edits.
                        try (PreparedStatement upd = conn.prepareStatement(
                            "UPDATE public.alert_channel SET config_ciphertext = ? WHERE id = ? AND config_ciphertext = ?")) {
                            upd.setString(1, encrypted);
                            upd.setLong(2, row.id());
                            upd.setString(3, row.ciphertext());
                            int affected = upd.executeUpdate();
                            if (affected == 0) {
                                throw new ConcurrentRowModificationException(ctx);
                            }
                        }
                    });
                    updated++;
                }
            }
            catch (ConcurrentRowModificationException ex) {
                failed++;
                failures.add(toConflictFailure(ctx));
            }
            catch (SecretCryptoException ex) {
                failed++;
                failures.add(toFailure(ctx, ex));
            }
            catch (Exception ex) {
                failed++;
                failures.add(new RecordFailure(
                    ctx.resourceType(), ctx.resourceId(), ctx.resourceName(),
                    "UPDATE_FAILED", null, null, ex.getMessage()));
            }
        }
        return new TableStats(scanned, pendingMigrate, pendingRotate, updated, skippedCurrent, failed);
    }

    private static JobCacheStats processLegacyJobCaches(
        Connection conn, JobCredentialInjector injector, boolean apply, List<RecordFailure> failures)
        throws SQLException
    {
        List<JobRow> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT tid, job FROM public.etl_job ORDER BY tid");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(new JobRow(rs.getLong(1), rs.getString(2)));
            }
        }

        long found = 0;
        long cleaned = 0;
        for (JobRow row : rows) {
            if (!injector.validateCachedTemplate(row.job()).valid()) {
                found++;
                if (apply) {
                    try {
                        runInSingleRecordTx(conn, () -> {
                            try (PreparedStatement del = conn.prepareStatement(
                                "DELETE FROM public.etl_job WHERE tid = ?")) {
                                del.setLong(1, row.tid());
                                del.executeUpdate();
                            }
                        });
                        cleaned++;
                    }
                    catch (Exception ex) {
                        failures.add(new RecordFailure(
                            "ETL_JOB", String.valueOf(row.tid()), "tid=" + row.tid(),
                            "CLEANUP_FAILED", null, null, ex.getMessage()));
                    }
                }
            }
        }
        return new JobCacheStats(found, cleaned);
    }

    private static SnapshotStats processJobSnapshots(
        Connection conn,
        ObjectMapper objectMapper,
        JobCredentialInjector injector,
        boolean apply,
        boolean pg,
        List<RecordFailure> failures)
        throws SQLException
    {
        List<SnapshotRow> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT id, tid, job_snapshot, job_digest, config_snapshot "
                + "FROM public.etl_execution "
                + "WHERE job_snapshot IS NOT NULL AND job_snapshot <> '' ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(new SnapshotRow(
                    rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5)));
            }
        }

        long scanned = 0;
        long pendingScrub = 0;
        long scrubbed = 0;
        long skippedCurrent = 0;
        long failed = 0;

        String updateSql = pg
            ? "UPDATE public.etl_execution SET job_snapshot = ?, job_digest = ?, config_snapshot = cast(? as jsonb) WHERE id = ?"
            : "UPDATE public.etl_execution SET job_snapshot = ?, job_digest = ?, config_snapshot = ? WHERE id = ?";
        String updateWithoutConfigSql =
            "UPDATE public.etl_execution SET job_snapshot = ?, job_digest = ? WHERE id = ?";

        for (SnapshotRow row : rows) {
            scanned++;
            try {
                boolean hasUnredacted = injector.hasUnredactedSensitiveValues(row.jobSnapshot());
                String redacted = hasUnredacted ? injector.redactJobJson(row.jobSnapshot()) : row.jobSnapshot();
                String expectedDigest = JobCredentialInjector.sha256(redacted);

                boolean digestMismatch = !Objects.equals(expectedDigest, row.jobDigest());
                String updatedConfigSnapshot = null;
                boolean configDigestMismatch = false;
                if (row.configSnapshot() != null && !row.configSnapshot().isBlank()) {
                    JsonNode cfg = objectMapper.readTree(row.configSnapshot());
                    if (cfg instanceof ObjectNode cfgObj
                        && cfgObj.get("execution") instanceof ObjectNode execObj) {
                        JsonNode existingDigestNode = execObj.get("jobDigest");
                        String existingCfgDigest = existingDigestNode == null || existingDigestNode.isNull()
                            ? null : existingDigestNode.asText();
                        if (!Objects.equals(expectedDigest, existingCfgDigest)) {
                            configDigestMismatch = true;
                            execObj.put("jobDigest", expectedDigest);
                            updatedConfigSnapshot = objectMapper.writeValueAsString(cfgObj);
                        }
                    }
                }

                if (!hasUnredacted && !digestMismatch && !configDigestMismatch) {
                    skippedCurrent++;
                    continue;
                }

                pendingScrub++;
                if (apply) {
                    String finalConfigSnapshot = updatedConfigSnapshot;
                    runInSingleRecordTx(conn, () -> {
                        if (finalConfigSnapshot != null) {
                            try (PreparedStatement upd = conn.prepareStatement(updateSql)) {
                                upd.setString(1, redacted);
                                upd.setString(2, expectedDigest);
                                upd.setString(3, finalConfigSnapshot);
                                upd.setLong(4, row.id());
                                upd.executeUpdate();
                            }
                        }
                        else {
                            try (PreparedStatement upd = conn.prepareStatement(updateWithoutConfigSql)) {
                                upd.setString(1, redacted);
                                upd.setString(2, expectedDigest);
                                upd.setLong(3, row.id());
                                upd.executeUpdate();
                            }
                        }
                    });
                    scrubbed++;
                }
            }
            catch (Exception ex) {
                failed++;
                failures.add(new RecordFailure(
                    "ETL_EXECUTION", String.valueOf(row.id()), "tid=" + row.tid(),
                    "SNAPSHOT_SCRUB_FAILED", null, null,
                    "清洗执行快照失败 (execution#" + row.id() + ", tid=" + row.tid() + "): " + ex.getMessage()));
            }
        }

        return new SnapshotStats(scanned, pendingScrub, scrubbed, skippedCurrent, failed);
    }

    private static void runInSingleRecordTx(Connection conn, SqlAction action) throws SQLException
    {
        boolean originalAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            action.run();
            conn.commit();
        }
        catch (SQLException | RuntimeException ex) {
            try {
                conn.rollback();
            }
            catch (SQLException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
        finally {
            try {
                conn.setAutoCommit(originalAutoCommit);
            }
            catch (SQLException ignored) {
                // Connection cleanup handled by caller.
            }
        }
    }

    private static boolean isPostgreSql(Connection conn)
    {
        try {
            DatabaseMetaData meta = conn.getMetaData();
            return meta != null && meta.getDatabaseProductName() != null
                && meta.getDatabaseProductName().toLowerCase(Locale.ROOT).contains("postgresql");
        }
        catch (SQLException ex) {
            return false;
        }
    }

    private static boolean tryAcquireAdvisoryLock(Connection conn) throws SQLException
    {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
            ps.setLong(1, ADVISORY_LOCK_KEY);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static void releaseAdvisoryLockQuietly(Connection conn)
    {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_unlock(?)")) {
            ps.setLong(1, ADVISORY_LOCK_KEY);
            ps.executeQuery();
        }
        catch (SQLException ignored) {
            // Session close releases PostgreSQL advisory locks automatically.
        }
    }

    private static RecordFailure toConflictFailure(SecretResourceContext ctx)
    {
        return new RecordFailure(
            ctx.resourceType(),
            ctx.resourceId(),
            ctx.resourceName(),
            "CONCURRENT_MODIFICATION",
            null,
            null,
            "记录在迁移期间被在线并发修改，已跳过覆盖以防丢失新凭据 (" + ctx.formatLabel()
                + ")，请重新执行 rotate-secrets --apply"
        );
    }

    private static final class ConcurrentRowModificationException extends RuntimeException
    {
        ConcurrentRowModificationException(SecretResourceContext ctx)
        {
            super("Concurrent modification detected for " + ctx.formatLabel());
        }
    }

    private static RecordFailure toFailure(SecretResourceContext ctx, SecretCryptoException ex)
    {
        return new RecordFailure(
            ctx.resourceType(),
            ctx.resourceId(),
            ctx.resourceName(),
            ex.getErrorCode() == null ? "CRYPTO_ERROR" : ex.getErrorCode().name(),
            ex.getCiphertextVersion(),
            ex.getCiphertextKeyFp(),
            ex.getMessage()
        );
    }

    private static JsonNode parseJsonQuietly(ObjectMapper mapper, String raw)
    {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(raw);
        }
        catch (Exception ex) {
            return null;
        }
    }

    private static String resolveNodeId(Map<String, String> env)
    {
        String hostname = env == null ? null : env.get("HOSTNAME");
        if (hostname != null && !hostname.isBlank()) {
            return hostname.trim();
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        }
        catch (Exception ex) {
            return "addax-admin-cli";
        }
    }

    @FunctionalInterface
    private interface SqlAction
    {
        void run() throws SQLException;
    }

    private record SourceRow(int id, String name, String pass)
    {
    }

    private record TargetRow(long id, String name, String connectConfig)
    {
    }

    private record AlertRow(long id, String name, String ciphertext)
    {
    }

    private record JobRow(long tid, String job)
    {
    }

    private record SnapshotRow(long id, long tid, String jobSnapshot, String jobDigest, String configSnapshot)
    {
    }

    private record JobCacheStats(long found, long cleaned)
    {
    }

    private record SnapshotStats(long scanned, long pendingScrub, long scrubbed, long skippedCurrent, long failed)
    {
    }

    private static final class BucketCounter
    {
        private long totalWithSecret;
        private long currentKeyCount;
        private long previousKeyCount;
        private long otherKeyCount;
        private long legacyV1Count;
        private long plaintextCount;
        private long invalidFormatCount;

        void record(SecretCipher.SecretState state)
        {
            if (state == SecretCipher.SecretState.EMPTY) {
                return;
            }
            totalWithSecret++;
            switch (state) {
                case CURRENT_KEY -> currentKeyCount++;
                case PREVIOUS_KEY -> previousKeyCount++;
                case OTHER_KEY -> otherKeyCount++;
                case LEGACY_V1 -> legacyV1Count++;
                case PLAINTEXT -> plaintextCount++;
                case INVALID_FORMAT -> invalidFormatCount++;
                case EMPTY -> {
                }
            }
        }

        SecretBucketStats toStats()
        {
            return new SecretBucketStats(
                totalWithSecret,
                currentKeyCount,
                previousKeyCount,
                otherKeyCount,
                legacyV1Count,
                plaintextCount,
                invalidFormatCount
            );
        }
    }
}
