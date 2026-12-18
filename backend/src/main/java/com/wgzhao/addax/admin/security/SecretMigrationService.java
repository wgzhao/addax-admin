package com.wgzhao.addax.admin.security;

import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Online observability and optional startup auto-migration service backed by
 * {@link SecretMigrationEngine}.
 *
 * <p>Default startup mode is read-only ({@code ADDAX_SECRET_AUTO_MIGRATE=false}): it logs a single
 * non-sensitive summary line with active/previous fingerprints and prefix counts without calling
 * any decryption primitive. When explicitly enabled, it verifies via Redis heartbeats that no
 * legacy node ({@code secretCipherVersion < 2}) is online before acquiring the shared PostgreSQL
 * advisory lock and migrating idempotently.</p>
 */
@Service
@Slf4j
public class SecretMigrationService
{
    public static final String HOST_ROTATE_CMD = "bin/service.sh rotate-secrets --apply";
    public static final String DOCKER_ROTATE_CMD = "docker compose exec app addax-rotate-secrets --apply";
    public static final Duration DEFAULT_STATUS_CACHE_TTL = Duration.ofSeconds(30);

    private final JdbcTemplate jdbcTemplate;
    private final SecretCipher secretCipher;
    private final ObjectMapper objectMapper;
    private final PluginConfigSecretValidator pluginValidator;
    private final JobCredentialInjector jobCredentialInjector;
    private final WorkerHeartbeatService heartbeatService;
    private final MasterElectionService electionService;
    private final boolean autoMigrateEnabled;
    private final Duration statusCacheTtl;
    private final Clock clock;

    private final AtomicReference<AutoMigrationSummary> lastAutoMigration = new AtomicReference<>();
    private final AtomicReference<CachedZeroDecryptStatus> statusCache = new AtomicReference<>();

    private record CachedZeroDecryptStatus(SecretMigrationEngine.ZeroDecryptStatus status, Instant expiresAt)
    {
    }

    @Autowired
    public SecretMigrationService(
        JdbcTemplate jdbcTemplate,
        SecretCipher secretCipher,
        ObjectMapper objectMapper,
        PluginConfigSecretValidator pluginValidator,
        JobCredentialInjector jobCredentialInjector,
        WorkerHeartbeatService heartbeatService,
        MasterElectionService electionService,
        Environment environment)
    {
        this(jdbcTemplate, secretCipher, objectMapper, pluginValidator, jobCredentialInjector,
            heartbeatService, electionService, environment, DEFAULT_STATUS_CACHE_TTL, Clock.systemUTC());
    }

    SecretMigrationService(
        JdbcTemplate jdbcTemplate,
        SecretCipher secretCipher,
        ObjectMapper objectMapper,
        PluginConfigSecretValidator pluginValidator,
        JobCredentialInjector jobCredentialInjector,
        WorkerHeartbeatService heartbeatService,
        MasterElectionService electionService,
        Environment environment,
        Duration statusCacheTtl,
        Clock clock)
    {
        this.jdbcTemplate = jdbcTemplate;
        this.secretCipher = secretCipher;
        this.objectMapper = objectMapper;
        this.pluginValidator = pluginValidator;
        this.jobCredentialInjector = jobCredentialInjector;
        this.heartbeatService = heartbeatService;
        this.electionService = electionService;
        this.autoMigrateEnabled = resolveAutoMigrateFlag(environment);
        this.statusCacheTtl = statusCacheTtl == null ? DEFAULT_STATUS_CACHE_TTL : statusCacheTtl;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public record AutoMigrationSummary(
        Instant executedAt,
        boolean executed,
        String blockedReason,
        long succeededCount,
        long failedCount,
        List<SecretMigrationEngine.RecordFailure> failures
    )
    {
    }

    public record EncryptionStatusDto(
        String activeKeyFingerprint,
        boolean previousKeyConfigured,
        String previousKeyFingerprint,
        boolean autoMigrateEnabled,
        SecretMigrationEngine.SecretBucketStats sources,
        SecretMigrationEngine.SecretBucketStats targets,
        SecretMigrationEngine.SecretBucketStats alertChannels,
        long legacyPluginSecretTableCount,
        AutoMigrationSummary lastAutoMigration,
        Map<String, String> commands
    )
    {
    }

    public boolean isAutoMigrateEnabled()
    {
        return autoMigrateEnabled;
    }

    /**
     * Strictly zero-decryption status summary for {@code GET /system/encryption-status}, backed by
     * a short-TTL cache (30s) so 15s frontend polling does not trigger repeated full-table scans.
     */
    public EncryptionStatusDto getEncryptionStatus()
    {
        SecretMigrationEngine.ZeroDecryptStatus zeroDecrypt = getCachedZeroDecryptStatus();
        return new EncryptionStatusDto(
            secretCipher.getActiveKeyFingerprint(),
            secretCipher.isPreviousKeyConfigured(),
            secretCipher.getPreviousKeyFingerprint(),
            autoMigrateEnabled,
            zeroDecrypt.sources(),
            zeroDecrypt.targets(),
            zeroDecrypt.alertChannels(),
            zeroDecrypt.legacyPluginSecretTableCount(),
            lastAutoMigration.get(),
            Map.of(
                "host", HOST_ROTATE_CMD,
                "docker", DOCKER_ROTATE_CMD
            )
        );
    }

    /**
     * Returns IDs of non-retired tables whose {@code reader_plugin_config} or
     * {@code writer_plugin_config} recursively contains any sensitive key. Reuses the same
     * short-TTL zero-decrypt cache as {@link #getEncryptionStatus()}.
     */
    public List<Long> findLegacyPluginSecretTableIds()
    {
        return getCachedZeroDecryptStatus().legacyPluginSecretTableIds();
    }

    public void invalidateStatusCache()
    {
        statusCache.set(null);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onEncryptionStatusInvalidated(EncryptionStatusInvalidatedEvent event)
    {
        invalidateStatusCache();
    }

    private SecretMigrationEngine.ZeroDecryptStatus getCachedZeroDecryptStatus()
    {
        Instant now = clock.instant();
        CachedZeroDecryptStatus cached = statusCache.get();
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.status();
        }
        SecretMigrationEngine.ZeroDecryptStatus fresh = jdbcTemplate.execute(
            (ConnectionCallback<SecretMigrationEngine.ZeroDecryptStatus>) conn ->
                SecretMigrationEngine.inspectStatusZeroDecrypt(conn, secretCipher, objectMapper, pluginValidator));
        if (fresh == null) {
            throw new IllegalStateException("Failed to inspect encryption status");
        }
        if (!statusCacheTtl.isZero() && !statusCacheTtl.isNegative()) {
            statusCache.set(new CachedZeroDecryptStatus(fresh, now.plus(statusCacheTtl)));
        }
        return fresh;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady()
    {
        try {
            runStartupCheckAndOptionalMigration();
        }
        catch (Exception ex) {
            // Single-record or startup observability glitches must never bring down the running app.
            log.warn("Credential encryption startup check encountered an error: {}", ex.getMessage());
        }
    }

    public void runStartupCheckAndOptionalMigration()
    {
        EncryptionStatusDto status = getEncryptionStatus();
        log.info(
            "Credential encryption initialized: activeKeyFp={}, previousKeyFp={}, autoMigrateEnabled={}, "
                + "sources[current={}, prev={}, other={}, plain={}, invalid={}], "
                + "targets[current={}, prev={}, other={}, plain={}, invalid={}], "
                + "alerts[current={}, prev={}, other={}, v1={}, invalid={}], "
                + "legacyPluginSecretTables={}",
            status.activeKeyFingerprint(),
            status.previousKeyConfigured() ? status.previousKeyFingerprint() : "none",
            status.autoMigrateEnabled(),
            status.sources().currentKeyCount(), status.sources().previousKeyCount(),
            status.sources().otherKeyCount(), status.sources().plaintextCount(), status.sources().invalidFormatCount(),
            status.targets().currentKeyCount(), status.targets().previousKeyCount(),
            status.targets().otherKeyCount(), status.targets().plaintextCount(), status.targets().invalidFormatCount(),
            status.alertChannels().currentKeyCount(), status.alertChannels().previousKeyCount(),
            status.alertChannels().otherKeyCount(), status.alertChannels().legacyV1Count(),
            status.alertChannels().invalidFormatCount(),
            status.legacyPluginSecretTableCount()
        );

        long pendingCount = status.sources().pendingAttentionCount()
            + status.targets().pendingAttentionCount()
            + status.alertChannels().pendingAttentionCount();

        if (!autoMigrateEnabled) {
            if (pendingCount > 0) {
                log.warn(
                    "Detected {} credential record(s) pending migration/rotation or needing attention "
                        + "(auto-migrate is disabled). Run `{}` (or `{}`) after confirming no legacy nodes are online.",
                    pendingCount, HOST_ROTATE_CMD, DOCKER_ROTATE_CMD);
            }
            return;
        }

        if (pendingCount == 0) {
            lastAutoMigration.set(new AutoMigrationSummary(Instant.now(), true, null, 0, 0, List.of()));
            return;
        }

        String mixedVersionBlock = checkRedisMixedVersionGuard();
        if (mixedVersionBlock != null) {
            log.error("Refusing automatic credential migration: {}. Application stays in read-only "
                + "compatibility mode; stop all legacy nodes and run `{}`.", mixedVersionBlock, HOST_ROTATE_CMD);
            lastAutoMigration.set(new AutoMigrationSummary(
                Instant.now(), false, mixedVersionBlock, 0, 0, List.of()));
            return;
        }

        SecretMigrationEngine.MigrationReport report = jdbcTemplate.execute(
            (ConnectionCallback<SecretMigrationEngine.MigrationReport>) conn -> {
                SecretMigrationEngine.MigrationReport executed = SecretMigrationEngine.execute(
                    conn,
                    secretCipher,
                    objectMapper,
                    jobCredentialInjector,
                    new SecretMigrationEngine.Options(true, SecretMigrationEngine.Scope.ALL, false)
                );
                // Record the same sanitized audit event as offline CLI --apply.
                SecretMigrationEngine.recordAuditBestEffort(
                    conn, executed, objectMapper, System.getenv(), null,
                    "startup-auto-migrate", "startup-auto-migrate");
                return executed;
            });
        invalidateStatusCache();
        if (report != null) {
            lastAutoMigration.set(new AutoMigrationSummary(
                Instant.now(),
                true,
                null,
                report.totalUpdated(),
                report.failures().size(),
                report.failures()
            ));
            if (report.hasFailures()) {
                log.warn("Automatic credential migration finished with {} updated and {} failure(s).",
                    report.totalUpdated(), report.failures().size());
            }
            else {
                log.info("Automatic credential migration completed: {} record(s) updated to keyFp={}.",
                    report.totalUpdated(), report.activeKeyFingerprint());
            }
        }
    }

    /**
     * Checks Redis heartbeats to ensure no peer node running an older binary (missing
     * {@code secretCipherVersion >= 2}) is currently online. Fails closed if Redis is unreachable.
     */
    String checkRedisMixedVersionGuard()
    {
        List<WorkerHeartbeatService.WorkerInfo> workers;
        try {
            workers = heartbeatService.getAliveWorkersStrict();
        }
        catch (RuntimeException ex) {
            return "Redis 不可达，无法确认是否存在旧版本在线节点（" + ex.getMessage() + "）";
        }
        String ownId = electionService.getInstanceId();
        List<String> legacyPeers = workers.stream()
            .filter(w -> w != null && !w.instanceId().equals(ownId))
            .filter(w -> w.secretCipherVersion() < SecretCipher.CURRENT_VERSION)
            .map(w -> w.host() + " (" + w.instanceId() + ")")
            .toList();
        if (!legacyPeers.isEmpty()) {
            return "检测到旧版本在线节点（secretCipherVersion < 2）: " + String.join(", ", legacyPeers);
        }
        return null;
    }

    private static boolean resolveAutoMigrateFlag(Environment environment)
    {
        String primary = environment.getProperty("addax.secret.auto-migrate-on-startup");
        if (primary != null && !primary.isBlank()) {
            return Boolean.parseBoolean(primary.trim());
        }
        String envVar = environment.getProperty("ADDAX_SECRET_AUTO_MIGRATE");
        return envVar != null && Boolean.parseBoolean(envVar.trim());
    }
}
