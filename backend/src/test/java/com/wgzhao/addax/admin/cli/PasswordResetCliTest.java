package com.wgzhao.addax.admin.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PasswordResetCliTest
{
    @Test
    void detectsResetPasswordCommand()
    {
        assertTrue(PasswordResetCli.isResetPasswordCommand(new String[] {"--reset-password"}));
        assertTrue(PasswordResetCli.isResetPasswordCommand(new String[] {"reset-password", "admin"}));
        assertFalse(PasswordResetCli.isResetPasswordCommand(null));
        assertFalse(PasswordResetCli.isResetPasswordCommand(new String[] {}));
        assertFalse(PasswordResetCli.isResetPasswordCommand(new String[] {"--server.port=50601"}));
    }

    @Test
    void parsesArgsWithDefaultsAndFlags()
    {
        PasswordResetCli.ParsedArgs defaults = PasswordResetCli.parseArgs(new String[] {"--reset-password"});
        assertEquals("admin", defaults.username());
        assertFalse(defaults.passwordStdin());
        assertFalse(defaults.help());

        PasswordResetCli.ParsedArgs positional = PasswordResetCli.parseArgs(
            new String[] {"--reset-password", "ops_admin", "--password-stdin"});
        assertEquals("ops_admin", positional.username());
        assertTrue(positional.passwordStdin());

        PasswordResetCli.ParsedArgs named = PasswordResetCli.parseArgs(
            new String[] {"reset-password", "--username=alice"});
        assertEquals("alice", named.username());

        PasswordResetCli.ParsedArgs help = PasswordResetCli.parseArgs(
            new String[] {"--reset-password", "--help"});
        assertTrue(help.help());

        assertThrows(IllegalArgumentException.class,
            () -> PasswordResetCli.parseArgs(new String[] {"--reset-password", "--unknown"}));
        assertThrows(IllegalArgumentException.class,
            () -> PasswordResetCli.parseArgs(new String[] {"--reset-password", "alice", "bob"}));
    }

    @Test
    void resolvesDatasourceConfigAcrossEnvFileAndSystemProps(@TempDir Path tempDir)
        throws Exception
    {
        // 1. Classpath defaults interpolated with DB_* env vars (Docker / env.sh flow)
        PasswordResetCli.DatasourceConfig fromEnv = PasswordResetCli.resolveDatasourceConfig(
            Map.of(
                "DB_HOST", "pg.internal",
                "DB_PORT", "15432",
                "DB_NAME", "prod_admin",
                "DB_USERNAME", "ops",
                "DB_PASSWORD", "secret"
            ),
            new Properties(),
            tempDir
        );
        assertEquals("jdbc:postgresql://pg.internal:15432/prod_admin", fromEnv.url());
        assertEquals("ops", fromEnv.username());
        assertEquals("secret", fromEnv.password());

        // 2. Explicit spring.config.location overrides classpath defaults (service.sh flow)
        Path extConfig = tempDir.resolve("custom.properties");
        Files.writeString(extConfig, """
            spring.datasource.url=jdbc:postgresql://10.0.0.8:5432/custom_db
            spring.datasource.username=custom_user
            spring.datasource.password=custom_pass
            """, StandardCharsets.UTF_8);
        Properties sysProps = new Properties();
        sysProps.setProperty("spring.config.location", extConfig.toString());

        PasswordResetCli.DatasourceConfig fromFile = PasswordResetCli.resolveDatasourceConfig(
            Map.of(),
            sysProps,
            tempDir
        );
        assertEquals("jdbc:postgresql://10.0.0.8:5432/custom_db", fromFile.url());
        assertEquals("custom_user", fromFile.username());
        assertEquals("custom_pass", fromFile.password());

        // 3. SPRING_DATASOURCE_URL env var overrides external config file
        PasswordResetCli.DatasourceConfig envOverride = PasswordResetCli.resolveDatasourceConfig(
            Map.of("SPRING_DATASOURCE_URL", "jdbc:postgresql://override:5432/override_db"),
            sysProps,
            tempDir
        );
        assertEquals("jdbc:postgresql://override:5432/override_db", envOverride.url());

        // 4. Workdir config/application.properties auto-discovery
        Path configDir = tempDir.resolve("config");
        Files.createDirectories(configDir);
        Files.writeString(configDir.resolve("application.properties"),
            "spring.datasource.url=jdbc:postgresql://workdir-pg:5432/wdb\n",
            StandardCharsets.UTF_8);
        PasswordResetCli.DatasourceConfig fromWorkdir = PasswordResetCli.resolveDatasourceConfig(
            Map.of(),
            new Properties(),
            tempDir
        );
        assertEquals("jdbc:postgresql://workdir-pg:5432/wdb", fromWorkdir.url());
    }

    @Test
    void resetsDisabledAccountAndEncodesPasswordWithBcrypt(@TempDir Path tempDir)
        throws Exception
    {
        Connection conn = mock(Connection.class);
        PreparedStatement selectStmt = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        PreparedStatement updateStmt = mock(PreparedStatement.class);
        PreparedStatement auditStmt = mock(PreparedStatement.class);

        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.prepareStatement(contains("SELECT enabled FROM users"))).thenReturn(selectStmt);
        when(selectStmt.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getBoolean("enabled")).thenReturn(false);
        when(conn.prepareStatement(contains("UPDATE users"))).thenReturn(updateStmt);
        when(conn.prepareStatement(contains("INSERT INTO public.audit_event"))).thenReturn(auditStmt);

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

        int code = PasswordResetCli.run(
            new String[] {"--reset-password", "admin", "--password-stdin"},
            Map.of(),
            new Properties(),
            tempDir,
            new PasswordResetCli.SystemPasswordPrompt(
                null,
                new ByteArrayInputStream("NewSecret123\n".getBytes(StandardCharsets.UTF_8))
            ),
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            encoder,
            (cfg) -> conn
        );

        assertEquals(0, code);
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("account re-enabled"));
        assertEquals("", errBuf.toString(StandardCharsets.UTF_8));

        ArgumentCaptor<String> hashCaptor = ArgumentCaptor.forClass(String.class);
        verify(updateStmt).setString(org.mockito.ArgumentMatchers.eq(1), hashCaptor.capture());
        verify(updateStmt).setString(2, "admin");
        assertTrue(encoder.matches("NewSecret123", hashCaptor.getValue()));
        verify(updateStmt).executeUpdate();
        verify(conn).commit();
        verify(auditStmt).executeUpdate();
    }

    @Test
    void returnsErrorWhenUserDoesNotExist(@TempDir Path tempDir)
        throws Exception
    {
        Connection conn = mock(Connection.class);
        PreparedStatement selectStmt = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);

        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.prepareStatement(contains("SELECT enabled FROM users"))).thenReturn(selectStmt);
        when(selectStmt.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        int code = PasswordResetCli.run(
            new String[] {"--reset-password", "ghost", "--password-stdin"},
            Map.of(),
            new Properties(),
            tempDir,
            new PasswordResetCli.SystemPasswordPrompt(
                null,
                new ByteArrayInputStream("NewSecret123\n".getBytes(StandardCharsets.UTF_8))
            ),
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            new BCryptPasswordEncoder(),
            (cfg) -> conn
        );

        assertEquals(1, code);
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("user 'ghost' not found"));
        verify(conn).rollback();
        verify(conn, never()).commit();
    }

    @Test
    void succeedsWithWarningWhenAuditInsertFails(@TempDir Path tempDir)
        throws Exception
    {
        Connection conn = mock(Connection.class);
        PreparedStatement selectStmt = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        PreparedStatement updateStmt = mock(PreparedStatement.class);

        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.prepareStatement(contains("SELECT enabled FROM users"))).thenReturn(selectStmt);
        when(selectStmt.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getBoolean("enabled")).thenReturn(true);
        when(conn.prepareStatement(contains("UPDATE users"))).thenReturn(updateStmt);
        when(conn.prepareStatement(contains("INSERT INTO public.audit_event")))
            .thenThrow(new SQLException("relation audit_event does not exist"));

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        int code = PasswordResetCli.run(
            new String[] {"--reset-password", "admin", "--password-stdin"},
            Map.of(),
            new Properties(),
            tempDir,
            new PasswordResetCli.SystemPasswordPrompt(
                null,
                new ByteArrayInputStream("ValidPass99\n".getBytes(StandardCharsets.UTF_8))
            ),
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            new BCryptPasswordEncoder(),
            (cfg) -> conn
        );

        assertEquals(0, code);
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("Password reset for 'admin'"));
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("audit event could not be recorded"));
        verify(conn).commit();
    }

    @Test
    void rejectsShortPasswordAndMissingTty(@TempDir Path tempDir)
    {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        int noTty = PasswordResetCli.run(
            new String[] {"--reset-password"},
            Map.of(),
            new Properties(),
            tempDir,
            new PasswordResetCli.SystemPasswordPrompt(null, new ByteArrayInputStream(new byte[0])),
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            new BCryptPasswordEncoder(),
            (cfg) -> {
                throw new AssertionError("Should not open DB connection without a password");
            }
        );
        assertEquals(2, noTty);
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("--password-stdin"));

        errBuf.reset();
        int shortPwd = PasswordResetCli.run(
            new String[] {"--reset-password", "--password-stdin"},
            Map.of(),
            new Properties(),
            tempDir,
            new PasswordResetCli.SystemPasswordPrompt(
                null,
                new ByteArrayInputStream("12345\n".getBytes(StandardCharsets.UTF_8))
            ),
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            new BCryptPasswordEncoder(),
            (cfg) -> {
                throw new AssertionError("Should not open DB connection for short password");
            }
        );
        assertEquals(1, shortPwd);
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("at least 6 characters"));
    }
}
