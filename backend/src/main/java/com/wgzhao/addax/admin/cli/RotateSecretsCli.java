package com.wgzhao.addax.admin.cli;

import com.wgzhao.addax.admin.security.JobCredentialInjector;
import com.wgzhao.addax.admin.security.SecretCipher;
import com.wgzhao.addax.admin.security.SecretCryptoException;
import com.wgzhao.addax.admin.security.SecretMigrationEngine;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Standalone offline CLI for migrating legacy plaintext / v1 secrets to {@code enc:v2},
 * rotating ciphertexts across key generations, purging residual non-placeholder job caches,
 * and optionally scrubbing historical {@code etl_execution.job_snapshot} rows.
 *
 * <p>Runs directly against PostgreSQL without starting Spring Web, Redis, Flyway, or schedulers.</p>
 */
public final class RotateSecretsCli
{
    public static final String FLAG = "--rotate-secrets";
    public static final String ALIAS = "rotate-secrets";

    private static final String DEFAULT_DRIVER = "org.postgresql.Driver";
    private static final String IRREVERSIBLE_SCRUB_NOTICE =
        "注意：历史快照脱敏不可逆（原明文密码无法通过重跑恢复），清洗后历史执行记录的 job_digest 与 "
            + "config_snapshot.execution.jobDigest 将同步按脱敏后 JSON 重算更新（属预期行为）；"
            + "升级前 pg_dump 备份仍保留历史明文，需按组织备份保留期限一并清理或过期销毁。";

    private RotateSecretsCli()
    {
    }

    public static boolean isRotateSecretsCommand(String[] args)
    {
        return args != null && args.length > 0 && (FLAG.equals(args[0]) || ALIAS.equals(args[0]));
    }

    public static int run(String[] args)
    {
        return run(
            args,
            System.getenv(),
            System.getProperties(),
            Path.of(System.getProperty("user.dir", ".")),
            System.out,
            System.err,
            RotateSecretsCli::openConnection
        );
    }

    static int run(
        String[] args,
        Map<String, String> env,
        Properties sysProps,
        Path workingDir,
        PrintStream out,
        PrintStream err,
        ConnectionFactory connectionFactory)
    {
        ParsedArgs parsed;
        try {
            parsed = parseArgs(args);
        }
        catch (IllegalArgumentException ex) {
            err.println("Error: " + ex.getMessage());
            printUsage(err);
            return 2;
        }

        if (parsed.help()) {
            printUsage(out);
            return 0;
        }

        ConfigurableEnvironment environment;
        DatasourceConfig datasource;
        SecretCipher cipher;
        try {
            environment = buildEnvironment(env, sysProps, workingDir);
            datasource = resolveDatasource(environment);
            cipher = new SecretCipher(environment);
        }
        catch (SecretCryptoException | IllegalStateException ex) {
            err.println("Error: " + ex.getMessage());
            return 3;
        }

        ObjectMapper objectMapper = JsonMapper.builder().build();
        JobCredentialInjector injector = new JobCredentialInjector(objectMapper);

        try (Connection conn = connectionFactory.open(datasource)) {
            SecretMigrationEngine.Options options = new SecretMigrationEngine.Options(
                parsed.apply(), parsed.scope(), parsed.scrubJobSnapshots());
            SecretMigrationEngine.MigrationReport report = SecretMigrationEngine.execute(
                conn, cipher, objectMapper, injector, options);

            if (parsed.apply()) {
                SecretMigrationEngine.recordAuditBestEffort(conn, report, objectMapper, env, err);
            }

            if (parsed.json()) {
                out.println(formatJsonReport(report, objectMapper));
            }
            else {
                printTextReport(report, out);
            }
            return report.hasFailures() ? 1 : 0;
        }
        catch (SQLException | IllegalStateException ex) {
            err.println("Error: " + ex.getMessage());
            return 3;
        }
    }

    static ParsedArgs parseArgs(String[] args)
    {
        if (!isRotateSecretsCommand(args)) {
            throw new IllegalArgumentException("Missing " + FLAG + " command.");
        }

        boolean explicitDryRun = false;
        boolean apply = false;
        boolean json = false;
        boolean scrubJobSnapshots = false;
        boolean help = false;
        SecretMigrationEngine.Scope scope = SecretMigrationEngine.Scope.ALL;

        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if ("-h".equals(arg) || "--help".equals(arg)) {
                help = true;
            }
            else if ("--dry-run".equals(arg)) {
                explicitDryRun = true;
            }
            else if ("--apply".equals(arg)) {
                apply = true;
            }
            else if ("--json".equals(arg)) {
                json = true;
            }
            else if ("--scrub-job-snapshots".equals(arg)) {
                scrubJobSnapshots = true;
            }
            else if ("--scope".equals(arg)) {
                if (i + 1 >= args.length || args[i + 1].isBlank()) {
                    throw new IllegalArgumentException("Option --scope requires a value (all|source|target|alert).");
                }
                scope = SecretMigrationEngine.Scope.parse(args[++i]);
            }
            else if (arg.startsWith("--scope=")) {
                scope = SecretMigrationEngine.Scope.parse(arg.substring("--scope=".length()));
            }
            else {
                throw new IllegalArgumentException("Unknown option: " + arg);
            }
        }

        if (explicitDryRun && apply) {
            throw new IllegalArgumentException("Cannot combine --dry-run and --apply.");
        }

        return new ParsedArgs(apply, json, scope, scrubJobSnapshots, help);
    }

    private static String formatJsonReport(SecretMigrationEngine.MigrationReport report, ObjectMapper objectMapper)
    {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("mode", report.apply() ? "apply" : "dry-run");
        payload.put("scope", report.scope());
        payload.put("scrubJobSnapshots", report.scrubJobSnapshots());
        payload.put("activeKeyFingerprint", report.activeKeyFingerprint());
        payload.put("previousKeyConfigured", report.previousKeyConfigured());
        payload.put("previousKeyFingerprint", report.previousKeyFingerprint());
        payload.put("sources", report.sources());
        payload.put("targets", report.targets());
        payload.put("alertChannels", report.alertChannels());
        payload.put("legacyJobCacheFound", report.legacyJobCacheFound());
        payload.put("legacyJobCacheCleaned", report.legacyJobCacheCleaned());
        payload.put("jobSnapshots", Map.of(
            "scanned", report.jobSnapshotsScanned(),
            "pendingScrub", report.jobSnapshotsPendingScrub(),
            "scrubbed", report.jobSnapshotsScrubbed(),
            "skippedCurrent", report.jobSnapshotsSkippedCurrent(),
            "failed", report.jobSnapshotsFailed()
        ));
        payload.put("failures", report.failures());
        if (report.scrubJobSnapshots()) {
            payload.put("notice", IRREVERSIBLE_SCRUB_NOTICE);
        }
        return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload);
    }

    private static void printTextReport(SecretMigrationEngine.MigrationReport report, PrintStream out)
    {
        out.println("Mode: " + (report.apply() ? "APPLY" : "DRY-RUN (no database changes written)"));
        out.println("Scope: " + report.scope());
        out.println("Active key fingerprint: " + report.activeKeyFingerprint());
        out.println("Previous key fingerprint: "
            + (report.previousKeyConfigured() ? report.previousKeyFingerprint() : "(not configured)"));
        out.println();
        printTableStats("etl_source", report.sources(), out);
        printTableStats("etl_target", report.targets(), out);
        printTableStats("alert_channel", report.alertChannels(), out);
        out.printf("etl_job (residual non-placeholder cache): found=%d, cleaned=%d%n",
            report.legacyJobCacheFound(), report.legacyJobCacheCleaned());

        if (report.scrubJobSnapshots()) {
            out.printf("etl_execution.job_snapshot: scanned=%d, pendingScrub=%d, scrubbed=%d, skippedCurrent=%d, failed=%d%n",
                report.jobSnapshotsScanned(), report.jobSnapshotsPendingScrub(),
                report.jobSnapshotsScrubbed(), report.jobSnapshotsSkippedCurrent(), report.jobSnapshotsFailed());
            out.println(IRREVERSIBLE_SCRUB_NOTICE);
        }

        if (report.hasFailures()) {
            out.println();
            out.println("Failures (" + report.failures().size() + "):");
            for (SecretMigrationEngine.RecordFailure f : report.failures()) {
                out.printf("  - [%s] %s#%s (%s) version=%s keyFp=%s: %s%n",
                    f.errorCode(), f.resourceType(), f.resourceId(), f.resourceName(),
                    f.ciphertextVersion() == null ? "-" : f.ciphertextVersion(),
                    f.ciphertextKeyFp() == null ? "-" : f.ciphertextKeyFp(),
                    f.message());
            }
        }
        else if (!report.apply()) {
            out.println();
            out.println("Dry-run completed with 0 failures. Re-run with --apply to write changes.");
        }
    }

    private static void printTableStats(String name, SecretMigrationEngine.TableStats stats, PrintStream out)
    {
        out.printf("%s: scanned=%d, pendingMigrate=%d, pendingRotate=%d, updated=%d, skippedCurrent=%d, failed=%d%n",
            name, stats.scanned(), stats.pendingMigrate(), stats.pendingRotate(),
            stats.updated(), stats.skippedCurrent(), stats.failed());
    }

    private static void printUsage(PrintStream out)
    {
        out.println("Usage: --rotate-secrets [--dry-run | --apply] [--scope=all|source|target|alert] [--scrub-job-snapshots] [--json]");
        out.println();
        out.println("Encrypt plaintext credentials, migrate legacy v1 alert configs, and rotate enc:v2 keys.");
        out.println("  --dry-run                Read-only verification scan (default behavior; writes nothing)");
        out.println("  --apply                  Apply encryption/rotation updates atomically per record");
        out.println("  --scope=<value>          Limit credential scope: all (default), source, target, alert");
        out.println("  --scrub-job-snapshots    Opt-in idempotent redaction of historical etl_execution.job_snapshot");
        out.println("                           rows and recomputation of job_digest / config_snapshot.execution.jobDigest");
        out.println("  --json                   Print structured JSON output");
        out.println("  -h, --help               Show this help message");
        out.println();
        out.println(IRREVERSIBLE_SCRUB_NOTICE);
        out.println();
        out.println("Exit codes: 0=all ok, 1=partial record failures, 2=invalid CLI arguments, 3=config/key/DB error.");
    }

    private static DatasourceConfig resolveDatasource(ConfigurableEnvironment environment)
    {
        String url = environment.getProperty("spring.datasource.url");
        String username = environment.getProperty("spring.datasource.username");
        String password = environment.getProperty("spring.datasource.password");
        String driverClassName = environment.getProperty("spring.datasource.driver-class-name", DEFAULT_DRIVER);
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("spring.datasource.url is not configured.");
        }
        return new DatasourceConfig(
            url.trim(),
            username == null ? "" : username,
            password == null ? "" : password,
            driverClassName == null || driverClassName.isBlank() ? DEFAULT_DRIVER : driverClassName.trim()
        );
    }

    private static ConfigurableEnvironment buildEnvironment(
        Map<String, String> env, Properties sysProps, Path workingDir)
    {
        StandardEnvironment environment = new StandardEnvironment()
        {
            @Override
            protected void customizePropertySources(MutablePropertySources propertySources)
            {
                Map<String, Object> sysMap = new LinkedHashMap<>();
                if (sysProps != null) {
                    for (String name : sysProps.stringPropertyNames()) {
                        sysMap.put(name, sysProps.getProperty(name));
                    }
                }
                propertySources.addLast(new MapPropertySource("systemProperties", sysMap));

                Map<String, Object> envMap = new LinkedHashMap<>();
                if (env != null) {
                    envMap.putAll(env);
                }
                propertySources.addLast(new SystemEnvironmentPropertySource("systemEnvironment", envMap));
            }
        };

        MutablePropertySources sources = environment.getPropertySources();
        int idx = 0;

        String additionalLocations = environment.getProperty("spring.config.additional-location");
        idx = addConfigLocationList(sources, additionalLocations, workingDir, idx);

        String explicitLocations = environment.getProperty("spring.config.location");
        if (explicitLocations != null && !explicitLocations.isBlank()) {
            addConfigLocationList(sources, explicitLocations, workingDir, idx);
        }
        else if (workingDir != null) {
            Path configDirFile = workingDir.resolve("config").resolve("application.properties");
            if (Files.isRegularFile(configDirFile)) {
                addFilePropertySource(sources, "workdir-config", configDirFile);
            }
            Path rootFile = workingDir.resolve("application.properties");
            if (Files.isRegularFile(rootFile)) {
                addFilePropertySource(sources, "workdir-root", rootFile);
            }
        }

        ClassPathResource classpathDefaults = new ClassPathResource("application.properties");
        if (classpathDefaults.exists()) {
            try {
                Properties props = PropertiesLoaderUtils.loadProperties(classpathDefaults);
                sources.addLast(new PropertiesPropertySource("classpath-defaults", props));
            }
            catch (IOException ignored) {
                // Explicit env vars / external files remain authoritative.
            }
        }
        return environment;
    }

    private static int addConfigLocationList(
        MutablePropertySources sources, String rawLocations, Path workingDir, int startIdx)
    {
        if (rawLocations == null || rawLocations.isBlank()) {
            return startIdx;
        }
        String[] entries = rawLocations.split(",");
        int idx = startIdx;
        for (int i = entries.length - 1; i >= 0; i--) {
            Path candidate = resolveConfigLocation(entries[i], workingDir);
            if (candidate != null && Files.isRegularFile(candidate)) {
                addFilePropertySource(sources, "config-" + (idx++), candidate);
            }
        }
        return idx;
    }

    private static Path resolveConfigLocation(String rawEntry, Path workingDir)
    {
        if (rawEntry == null) {
            return null;
        }
        String entry = rawEntry.trim();
        if (entry.isEmpty()) {
            return null;
        }
        if (entry.startsWith("optional:")) {
            entry = entry.substring("optional:".length()).trim();
        }
        if (entry.startsWith("classpath:") || entry.startsWith("classpath*:")) {
            return null;
        }
        if (entry.startsWith("file:")) {
            entry = entry.substring("file:".length());
        }
        if (entry.isEmpty()) {
            return null;
        }
        Path path = Path.of(entry);
        if (!path.isAbsolute() && workingDir != null) {
            path = workingDir.resolve(path);
        }
        if (Files.isDirectory(path) || entry.endsWith("/")) {
            return path.resolve("application.properties");
        }
        return path;
    }

    private static void addFilePropertySource(MutablePropertySources sources, String name, Path file)
    {
        try (InputStream in = Files.newInputStream(file)) {
            Properties props = new Properties();
            props.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            sources.addLast(new PropertiesPropertySource(name, props));
        }
        catch (IOException ex) {
            throw new IllegalStateException("Failed to read config file " + file + ": " + ex.getMessage(), ex);
        }
    }

    private static Connection openConnection(DatasourceConfig config) throws SQLException
    {
        try {
            Class.forName(config.driverClassName());
        }
        catch (ClassNotFoundException ex) {
            throw new SQLException("JDBC driver not found: " + config.driverClassName(), ex);
        }
        return DriverManager.getConnection(config.url(), config.username(), config.password());
    }

    record ParsedArgs(
        boolean apply,
        boolean json,
        SecretMigrationEngine.Scope scope,
        boolean scrubJobSnapshots,
        boolean help)
    {
    }

    record DatasourceConfig(String url, String username, String password, String driverClassName)
    {
    }

    @FunctionalInterface
    interface ConnectionFactory
    {
        Connection open(DatasourceConfig config) throws SQLException;
    }
}
