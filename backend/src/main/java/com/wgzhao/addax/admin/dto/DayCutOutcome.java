package com.wgzhao.addax.admin.dto;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Result of one day-cut run. The previous implementation caught every failure and
 * returned void, so the scheduler always reported success, the retry path was dead
 * code, and nothing outside the log could tell a partial refresh from a good one.
 */
public record DayCutOutcome(
    LocalDate bizDate,
    Instant startedAt,
    long durationMs,
    int timeoutSeconds,
    Stage stage,
    boolean success,
    boolean timedOut,
    String error,
    boolean skipped,
    String skipReason,
    int resetTables,
    TableRefreshStats refresh,
    boolean queueMonitorRestarted,
    boolean doneMarkerWritten)
{
    public static final String SKIP_NOT_MASTER = "本节点不是 master";
    public static final String SKIP_IN_PROGRESS = "已有刷新在进行中";

    public enum Stage
    {
        NONE, RESET_FLAGS, LOAD_CONFIG, REFRESH_SCHEMA, TRUNCATE_QUEUE
    }

    public static DayCutOutcome skipped(LocalDate bizDate, Instant startedAt, int timeoutSeconds, String reason)
    {
        return new DayCutOutcome(bizDate, startedAt, 0, timeoutSeconds, Stage.NONE, false, false, null,
            true, reason, 0, TableRefreshStats.empty(), true, false);
    }

    /** ASCII reason for application logs while keeping skipReason user-facing. */
    public String logSkipReason()
    {
        if (SKIP_NOT_MASTER.equals(skipReason)) {
            return "not master node";
        }
        if (SKIP_IN_PROGRESS.equals(skipReason)) {
            return "refresh already in progress";
        }
        return skipReason == null ? "unknown" : skipReason;
    }
}
