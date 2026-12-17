package com.wgzhao.addax.admin.cli;

import com.wgzhao.addax.admin.common.DefaultPasswordPolicy;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * Lightweight break-glass CLI for resetting a user's password directly against the configured
 * database without booting the Spring web container, Flyway, Redis, or schedulers.
 */
public final class PasswordResetCli
{
    public static final String FLAG = "--reset-password";
    public static final String ALIAS = "reset-password";
    public static final String DEFAULT_USERNAME = "admin";
    public static final int MIN_PASSWORD_LENGTH = 6;

    private static final String DEFAULT_DRIVER = "org.postgresql.Driver";
    private static final String AUDIT_ACTION = "USER_PASSWORD_RESET_CLI";
    private static final long DEFAULT_AUTH_STATE_CACHE_TTL_MS = 10_000L;

    private PasswordResetCli()
    {
    }

    public static boolean isResetPasswordCommand(String[] args)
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
            new SystemPasswordPrompt(System.console(), System.in),
            System.out,
            System.err,
            new BCryptPasswordEncoder(),
            (cfg) -> openConnection(cfg)
        );
    }

    static int run(
        String[] args,
        Map<String, String> env,
        Properties sysProps,
        Path workingDir,
        PasswordPrompt prompt,
        PrintStream out,
        PrintStream err,
        PasswordEncoder encoder,
        ConnectionFactory connectionFactory
    )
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

        // Validate datasource configuration before prompting for a password so misconfiguration
        // fails fast without making the operator type credentials first.
        RuntimeConfig runtimeConfig;
        try {
            runtimeConfig = resolveRuntimeConfig(env, sysProps, workingDir);
        }
        catch (IllegalStateException ex) {
            err.println("Error: " + ex.getMessage());
            return 1;
        }

        String newPassword;
        try {
            newPassword = parsed.passwordStdin()
                ? prompt.readFromStdin()
                : prompt.readInteractive(parsed.username());
        }
        catch (IllegalStateException ex) {
            err.println("Error: " + ex.getMessage());
            return 2;
        }
        catch (IllegalArgumentException ex) {
            err.println("Error: " + ex.getMessage());
            return 1;
        }
        catch (IOException ex) {
            err.println("Error: failed to read password: " + ex.getMessage());
            return 1;
        }

        try (Connection conn = connectionFactory.open(runtimeConfig.datasource())) {
            ResetResult result = resetPassword(conn, parsed.username(), newPassword, encoder);
            if (!result.found()) {
                err.println("Error: user '" + parsed.username() + "' not found.");
                return 1;
            }
            recordAuditBestEffort(conn, parsed.username(), result.reEnabled(), env, err);
            String invalidationNotice = formatInvalidationNotice(runtimeConfig.authStateCacheTtlMs());
            if (result.reEnabled()) {
                out.println("Password reset for '" + parsed.username()
                    + "' (account re-enabled). " + invalidationNotice);
            }
            else {
                out.println("Password reset for '" + parsed.username() + "'. " + invalidationNotice);
            }
            return 0;
        }
        catch (SQLException ex) {
            err.println("Error: database operation failed: " + ex.getMessage());
            return 1;
        }
    }

    static ParsedArgs parseArgs(String[] args)
    {
        if (!isResetPasswordCommand(args)) {
            throw new IllegalArgumentException("Missing " + FLAG + " command.");
        }

        String username = null;
        boolean passwordStdin = false;
        boolean help = false;

        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if ("-h".equals(arg) || "--help".equals(arg)) {
                help = true;
            }
            else if ("--password-stdin".equals(arg)) {
                passwordStdin = true;
            }
            else if ("--username".equals(arg) || "-u".equals(arg)) {
                if (i + 1 >= args.length || args[i + 1].isBlank()) {
                    throw new IllegalArgumentException("Option " + arg + " requires a username.");
                }
                if (username != null) {
                    throw new IllegalArgumentException("Username specified more than once.");
                }
                username = args[++i].trim();
            }
            else if (arg.startsWith("--username=")) {
                String value = arg.substring("--username=".length()).trim();
                if (value.isBlank()) {
                    throw new IllegalArgumentException("Option --username requires a non-empty value.");
                }
                if (username != null) {
                    throw new IllegalArgumentException("Username specified more than once.");
                }
                username = value;
            }
            else if (arg.startsWith("-")) {
                throw new IllegalArgumentException("Unknown option: " + arg);
            }
            else {
                if (username != null) {
                    throw new IllegalArgumentException("Unexpected argument: " + arg);
                }
                String value = arg.trim();
                if (value.isBlank()) {
                    throw new IllegalArgumentException("Username must not be blank.");
                }
                username = value;
            }
        }

        return new ParsedArgs(username == null ? DEFAULT_USERNAME : username, passwordStdin, help);
    }

    static DatasourceConfig resolveDatasourceConfig(
        Map<String, String> env,
        Properties sysProps,
        Path workingDir
    )
    {
        return resolveRuntimeConfig(env, sysProps, workingDir).datasource();
    }

    static RuntimeConfig resolveRuntimeConfig(
        Map<String, String> env,
        Properties sysProps,
        Path workingDir
    )
    {
        ConfigurableEnvironment environment = buildEnvironment(env, sysProps, workingDir);
        String url = environment.getProperty("spring.datasource.url");
        String username = environment.getProperty("spring.datasource.username");
        String password = environment.getProperty("spring.datasource.password");
        String driverClassName = environment.getProperty("spring.datasource.driver-class-name", DEFAULT_DRIVER);
        long authStateCacheTtlMs = parseLongOrDefault(
            environment.getProperty("auth.state-cache-ttl-ms"),
            DEFAULT_AUTH_STATE_CACHE_TTL_MS
        );

        if (url == null || url.isBlank()) {
            throw new IllegalStateException("spring.datasource.url is not configured.");
        }
        DatasourceConfig datasource = new DatasourceConfig(
            url.trim(),
            username == null ? "" : username,
            password == null ? "" : password,
            driverClassName == null || driverClassName.isBlank() ? DEFAULT_DRIVER : driverClassName.trim()
        );
        return new RuntimeConfig(datasource, authStateCacheTtlMs);
    }

    private static long parseLongOrDefault(String raw, long defaultValue)
    {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(raw.trim());
        }
        catch (NumberFormatException ex) {
            return defaultValue;
        }
    }

    static String formatInvalidationNotice(long authStateCacheTtlMs)
    {
        if (authStateCacheTtlMs <= 0L) {
            return "Existing sessions are invalidated immediately.";
        }
        long seconds = Math.max(1L, (authStateCacheTtlMs + 999L) / 1000L);
        return "Existing sessions will be invalidated within " + seconds
            + (seconds == 1L ? " second." : " seconds.");
    }

    private static ConfigurableEnvironment buildEnvironment(
        Map<String, String> env,
        Properties sysProps,
        Path workingDir
    )
    {
        // Construct a standalone StandardEnvironment without starting SpringApplication so we reuse
        // Spring's placeholder resolution and relaxed env-var lookup at near-zero startup cost.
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

        // Higher-precedence external locations declared via spring.config.additional-location / location.
        // Iterate comma-separated lists in reverse so later entries override earlier ones, matching Boot.
        String additionalLocations = environment.getProperty("spring.config.additional-location");
        idx = addConfigLocationList(sources, additionalLocations, workingDir, idx);

        String explicitLocations = environment.getProperty("spring.config.location");
        boolean hasExplicitLocations = explicitLocations != null && !explicitLocations.isBlank();
        if (hasExplicitLocations) {
            idx = addConfigLocationList(sources, explicitLocations, workingDir, idx);
        }
        else if (workingDir != null) {
            // Default Spring Boot external config locations apply when spring.config.location is unset.
            Path configDirFile = workingDir.resolve("config").resolve("application.properties");
            if (Files.isRegularFile(configDirFile)) {
                addFilePropertySource(sources, "workdir-config", configDirFile);
            }
            Path rootFile = workingDir.resolve("application.properties");
            if (Files.isRegularFile(rootFile)) {
                addFilePropertySource(sources, "workdir-root", rootFile);
            }
        }

        // Lowest-precedence defaults packaged inside the jar
        ClassPathResource classpathDefaults = new ClassPathResource("application.properties");
        if (classpathDefaults.exists()) {
            try {
                Properties props = PropertiesLoaderUtils.loadProperties(classpathDefaults);
                sources.addLast(new PropertiesPropertySource("classpath-defaults", props));
            }
            catch (IOException ignored) {
                // Fall back to explicit env vars / external files if classpath properties cannot be read.
            }
        }

        return environment;
    }

    private static int addConfigLocationList(
        MutablePropertySources sources,
        String rawLocations,
        Path workingDir,
        int startIdx
    )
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

    private static Connection openConnection(DatasourceConfig config)
        throws SQLException
    {
        try {
            Class.forName(config.driverClassName());
        }
        catch (ClassNotFoundException ex) {
            throw new SQLException("JDBC driver not found: " + config.driverClassName(), ex);
        }
        return DriverManager.getConnection(config.url(), config.username(), config.password());
    }

    static ResetResult resetPassword(
        Connection conn,
        String username,
        String rawPassword,
        PasswordEncoder encoder
    )
        throws SQLException
    {
        if (rawPassword == null || rawPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException(
                "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
        }

        boolean originalAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            Boolean currentlyEnabled = null;
            try (PreparedStatement select = conn.prepareStatement(
                "SELECT enabled FROM users WHERE username = ?")) {
                select.setString(1, username);
                try (ResultSet rs = select.executeQuery()) {
                    if (rs.next()) {
                        currentlyEnabled = rs.getBoolean("enabled");
                    }
                }
            }

            if (currentlyEnabled == null) {
                conn.rollback();
                return new ResetResult(false, false);
            }

            String encoded = encoder.encode(rawPassword);
            boolean mustChangePassword = DefaultPasswordPolicy.isDefaultPassword(username, rawPassword);
            try (PreparedStatement update = conn.prepareStatement(
                "UPDATE users " +
                "SET password = ?, enabled = true, auth_version = auth_version + 1, " +
                "password_changed_at = CURRENT_TIMESTAMP, must_change_password = ? " +
                "WHERE username = ?")) {
                update.setString(1, encoded);
                update.setBoolean(2, mustChangePassword);
                update.setString(3, username);
                update.executeUpdate();
            }

            conn.commit();
            return new ResetResult(true, !currentlyEnabled);
        }
        catch (SQLException ex) {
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
                // Connection is about to be closed by caller.
            }
        }
    }

    private static void recordAuditBestEffort(
        Connection conn,
        String username,
        boolean reEnabled,
        Map<String, String> env,
        PrintStream err
    )
    {
        String sql = """
            INSERT INTO public.audit_event (
                event_id, occurred_at, actor_type, actor_username, actor_roles,
                action, category, severity, resource_type, resource_id, resource_name,
                outcome, node_id, changed_fields, metadata
            ) VALUES (
                ?, CURRENT_TIMESTAMP, 'SYSTEM', 'cli', cast('[]' as jsonb),
                ?, 'ACCOUNT', 'CRITICAL', 'USER', ?, ?,
                'SUCCESS', ?, cast(? as jsonb), cast(? as jsonb)
            )
            """;
        String changedFields = reEnabled ? "[\"password\",\"enabled\"]" : "[\"password\"]";
        String metadata = "{\"source\":\"cli\",\"reEnabled\":" + reEnabled + "}";
        String nodeId = resolveNodeId(env);
        try {
            if (!conn.getAutoCommit()) {
                conn.setAutoCommit(true);
            }
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setObject(1, UUID.randomUUID());
                stmt.setString(2, AUDIT_ACTION);
                stmt.setString(3, username);
                stmt.setString(4, username);
                stmt.setString(5, nodeId);
                stmt.setString(6, changedFields);
                stmt.setString(7, metadata);
                stmt.executeUpdate();
            }
        }
        catch (SQLException ex) {
            // Password reset already committed; audit failure must not fail recovery.
            err.println("Warning: password was reset, but audit event could not be recorded: " + ex.getMessage());
        }
    }

    static String resolveNodeId(Map<String, String> env)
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

    private static void printUsage(PrintStream out)
    {
        out.println("Usage: --reset-password [username] [--password-stdin]");
        out.println("       --reset-password -u, --username <username> [--password-stdin]");
        out.println();
        out.println("Reset a user password and re-enable the account without starting the web server.");
        out.println("  username                Account to reset (default: " + DEFAULT_USERNAME + ")");
        out.println("  -u, --username <name>   Specify the account to reset");
        out.println("  --password-stdin        Read the new password from standard input (for non-TTY usage)");
        out.println("  -h, --help              Show this help message");
    }

    record ParsedArgs(String username, boolean passwordStdin, boolean help)
    {
    }

    record DatasourceConfig(String url, String username, String password, String driverClassName)
    {
    }

    record RuntimeConfig(DatasourceConfig datasource, long authStateCacheTtlMs)
    {
    }

    record ResetResult(boolean found, boolean reEnabled)
    {
    }

    @FunctionalInterface
    interface ConnectionFactory
    {
        Connection open(DatasourceConfig config)
            throws SQLException;
    }

    interface PasswordPrompt
    {
        String readInteractive(String username)
            throws IOException;

        String readFromStdin()
            throws IOException;
    }

    static final class SystemPasswordPrompt
        implements PasswordPrompt
    {
        private final Console console;
        private final InputStream stdin;

        SystemPasswordPrompt(Console console, InputStream stdin)
        {
            this.console = console;
            this.stdin = stdin;
        }

        @Override
        public String readInteractive(String username)
        {
            if (console == null) {
                throw new IllegalStateException(
                    "No interactive terminal available. Run in a TTY (e.g. 'docker exec -it') or pass --password-stdin.");
            }
            char[] first = console.readPassword("New password for '%s': ", username);
            if (first == null) {
                throw new IllegalArgumentException("Aborted: no password provided.");
            }
            char[] confirm = null;
            try {
                if (first.length < MIN_PASSWORD_LENGTH) {
                    throw new IllegalArgumentException(
                        "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
                }
                confirm = console.readPassword("Confirm new password: ");
                if (confirm == null || !Arrays.equals(first, confirm)) {
                    throw new IllegalArgumentException("Passwords do not match.");
                }
                return new String(first);
            }
            finally {
                Arrays.fill(first, '\0');
                if (confirm != null) {
                    Arrays.fill(confirm, '\0');
                }
            }
        }

        @Override
        public String readFromStdin()
            throws IOException
        {
            BufferedReader reader = new BufferedReader(new InputStreamReader(stdin, StandardCharsets.UTF_8));
            String line = reader.readLine();
            if (line == null || line.length() < MIN_PASSWORD_LENGTH) {
                throw new IllegalArgumentException(
                    "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
            }
            return line;
        }
    }
}
