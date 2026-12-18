package com.wgzhao.addax.admin.security;

import com.wgzhao.addax.admin.common.Constants;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Reclaims ephemeral Addax job JSON files left behind by abnormal JVM exits or host crashes.
 *
 * <p>Normal executions delete their {@code 0600} temp file immediately inside {@code finally}.
 * This cleaner runs once at startup and daily after day-cut to sweep historical date directories
 * and stale files in today's directory. To avoid deleting temp files of legitimate long-running
 * jobs, the stale threshold is always {@code max(configuredMaxAge, longestActiveMaxRuntime + 1h)},
 * and any file matching a table with an active {@code running} lease in {@code etl_job_queue} is
 * skipped.</p>
 */
@Component
@Slf4j
public class TempJobFileCleaner
{
    static final Duration RUNTIME_SAFETY_MARGIN = Duration.ofHours(1);

    private final Duration configuredMaxStaleAge;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    public TempJobFileCleaner(
        @Value("${addax.job-temp-max-age-hours:6}") long maxAgeHours,
        @Autowired(required = false) JdbcTemplate jdbcTemplate)
    {
        this.configuredMaxStaleAge = Duration.ofHours(Math.max(1L, maxAgeHours));
        this.jdbcTemplate = jdbcTemplate;
    }

    public TempJobFileCleaner(long maxAgeHours)
    {
        this(maxAgeHours, null);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void cleanupOnStartup()
    {
        cleanup(resolveJobRoot(), LocalDate.now(), Instant.now());
    }

    @Scheduled(cron = "${addax.job-temp-cleanup-cron:0 15 0 * * *}")
    public void cleanupDaily()
    {
        cleanup(resolveJobRoot(), LocalDate.now(), Instant.now());
    }

    public int cleanup(Path jobRoot, LocalDate today, Instant now)
    {
        if (jobRoot == null || !Files.isDirectory(jobRoot)) {
            return 0;
        }
        int deleted = 0;
        String todayName = today.toString();
        Duration effectiveStaleAge = resolveEffectiveStaleAge();
        Instant staleCutoff = now.minus(effectiveStaleAge);
        ActiveRunSnapshot activeRuns = loadActiveRunningPrefixes();

        try (Stream<Path> entries = Files.list(jobRoot)) {
            for (Path entry : entries.toList()) {
                if (Files.isDirectory(entry)) {
                    String dirName = entry.getFileName().toString();
                    boolean isPastDateDir = isDateDirectoryBefore(dirName, today);
                    boolean isTodayDir = todayName.equals(dirName);
                    if (isPastDateDir) {
                        deleted += deleteJsonFiles(entry, null, activeRuns.prefixes());
                        deleteDirIfEmpty(entry);
                    }
                    else if (isTodayDir) {
                        if (activeRuns.querySucceeded()) {
                            deleted += deleteJsonFiles(entry, staleCutoff, activeRuns.prefixes());
                        }
                        else {
                            log.warn("Skipping today's temp job directory cleanup because active running leases could not be queried");
                        }
                    }
                }
                else if (entry.getFileName().toString().endsWith(".json")
                    && activeRuns.querySucceeded()
                    && !isProtectedFile(entry, activeRuns.prefixes())
                    && isOlderThan(entry, staleCutoff)) {
                    if (deleteQuietly(entry)) {
                        deleted++;
                    }
                }
            }
        }
        catch (IOException ex) {
            log.warn("Failed to scan temporary job directory {}: {}", jobRoot, ex.getMessage());
        }

        if (deleted > 0) {
            log.info("Cleaned up {} leftover temporary job file(s) under {}", deleted, jobRoot);
        }
        return deleted;
    }

    Duration resolveEffectiveStaleAge()
    {
        long maxRuntimeSeconds = Constants.ADDAX_EXECUTE_TIME_OUT_SECONDS;
        if (jdbcTemplate != null) {
            try {
                Long dbMax = jdbcTemplate.queryForObject(
                    "SELECT MAX(max_runtime) FROM public.etl_table WHERE retired_at IS NULL AND max_runtime IS NOT NULL",
                    Long.class);
                if (dbMax != null && dbMax > maxRuntimeSeconds) {
                    maxRuntimeSeconds = dbMax;
                }
            }
            catch (Exception ex) {
                log.warn("Could not query max_runtime from etl_table; falling back to default timeout: {}",
                    ex.getMessage());
            }
        }
        Duration runtimeBased = Duration.ofSeconds(maxRuntimeSeconds).plus(RUNTIME_SAFETY_MARGIN);
        return configuredMaxStaleAge.compareTo(runtimeBased) >= 0 ? configuredMaxStaleAge : runtimeBased;
    }

    private record ActiveRunSnapshot(boolean querySucceeded, Set<String> prefixes)
    {
    }

    private ActiveRunSnapshot loadActiveRunningPrefixes()
    {
        if (jdbcTemplate == null) {
            return new ActiveRunSnapshot(true, Set.of());
        }
        try {
            Set<String> prefixes = new HashSet<>();
            jdbcTemplate.query(
                "SELECT DISTINCT t.target_db, t.target_table "
                    + "FROM public.etl_job_queue q "
                    + "JOIN public.etl_table t ON t.id = q.tid "
                    + "WHERE q.status = 'running' AND (q.lease_until IS NULL OR q.lease_until > CURRENT_TIMESTAMP)",
                rs -> {
                    String db = rs.getString(1);
                    String table = rs.getString(2);
                    if (db != null && table != null) {
                        prefixes.add(db + "." + table + "_");
                    }
                });
            return new ActiveRunSnapshot(true, prefixes);
        }
        catch (Exception ex) {
            log.warn("Could not query running leases from etl_job_queue: {}", ex.getMessage());
            return new ActiveRunSnapshot(false, Set.of());
        }
    }

    private int deleteJsonFiles(Path dir, Instant olderThanOrNull, Set<String> activePrefixes)
    {
        int removed = 0;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                if (!Files.isRegularFile(file) || !file.getFileName().toString().endsWith(".json")) {
                    continue;
                }
                if (isProtectedFile(file, activePrefixes)) {
                    continue;
                }
                if (olderThanOrNull == null || isOlderThan(file, olderThanOrNull)) {
                    if (deleteQuietly(file)) {
                        removed++;
                    }
                }
            }
        }
        catch (IOException ex) {
            log.warn("Failed to clean temporary job directory {}: {}", dir, ex.getMessage());
        }
        return removed;
    }

    private static boolean isProtectedFile(Path file, Set<String> activePrefixes)
    {
        if (activePrefixes == null || activePrefixes.isEmpty()) {
            return false;
        }
        String name = file.getFileName().toString();
        for (String prefix : activePrefixes) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDateDirectoryBefore(String name, LocalDate today)
    {
        try {
            return LocalDate.parse(name).isBefore(today);
        }
        catch (Exception ex) {
            return false;
        }
    }

    private static boolean isOlderThan(Path file, Instant cutoff)
    {
        try {
            FileTime modified = Files.getLastModifiedTime(file);
            return modified.toInstant().isBefore(cutoff);
        }
        catch (IOException ex) {
            return false;
        }
    }

    private static boolean deleteQuietly(Path file)
    {
        try {
            return Files.deleteIfExists(file);
        }
        catch (IOException ex) {
            log.warn("Could not delete leftover job file {}: {}", file.getFileName(), ex.getMessage());
            return false;
        }
    }

    private static void deleteDirIfEmpty(Path dir)
    {
        try (Stream<Path> remaining = Files.list(dir)) {
            if (remaining.findAny().isEmpty()) {
                Files.deleteIfExists(dir);
            }
        }
        catch (IOException ignored) {
            // Directory may still hold non-json files or be busy; safe to leave in place.
        }
    }

    private static Path resolveJobRoot()
    {
        String appHome = System.getProperty("app.home", System.getProperty("user.dir"));
        return Path.of(appHome).resolve("job");
    }
}
