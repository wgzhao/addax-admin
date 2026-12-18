package com.wgzhao.addax.admin.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.stream.Stream;

/**
 * Reclaims ephemeral Addax job JSON files left behind by abnormal JVM exits or host crashes.
 *
 * <p>Normal executions delete their {@code 0600} temp file immediately inside {@code finally}.
 * This cleaner runs once at startup and daily after day-cut to sweep historical date directories
 * and stale files in today's directory that exceed the maximum runtime window.</p>
 */
@Component
@Slf4j
public class TempJobFileCleaner
{
    private final Duration maxStaleAge;

    public TempJobFileCleaner(
        @Value("${addax.job-temp-max-age-hours:6}") long maxAgeHours)
    {
        this.maxStaleAge = Duration.ofHours(Math.max(1L, maxAgeHours));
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
        Instant staleCutoff = now.minus(maxStaleAge);

        try (Stream<Path> entries = Files.list(jobRoot)) {
            for (Path entry : entries.toList()) {
                if (Files.isDirectory(entry)) {
                    String dirName = entry.getFileName().toString();
                    boolean isPastDateDir = isDateDirectoryBefore(dirName, today);
                    boolean isTodayDir = todayName.equals(dirName);
                    if (isPastDateDir) {
                        deleted += deleteJsonFiles(entry, null);
                        deleteDirIfEmpty(entry);
                    }
                    else if (isTodayDir) {
                        deleted += deleteJsonFiles(entry, staleCutoff);
                    }
                }
                else if (entry.getFileName().toString().endsWith(".json") && isOlderThan(entry, staleCutoff)) {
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

    private int deleteJsonFiles(Path dir, Instant olderThanOrNull)
    {
        int removed = 0;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                if (!Files.isRegularFile(file) || !file.getFileName().toString().endsWith(".json")) {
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
