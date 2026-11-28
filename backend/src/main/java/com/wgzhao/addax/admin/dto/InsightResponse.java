package com.wgzhao.addax.admin.dto;

import java.util.List;
import java.util.Map;

/**
 * One page of the data-insight report. The six anomaly types share one row shape so the
 * "all anomalies" view can merge them per table; type-specific metrics stay null for the
 * types a table did not hit.
 */
public record InsightResponse(
    String bizDate,
    String fromDate,
    String toDate,
    int days,
    Summary summary,
    List<Item> items,
    int page,
    int pageSize,
    long total)
{
    public record Summary(
        long monitoredTables,
        long tablesWithStats,
        long anomalyTables,
        Map<String, Long> byType,
        List<SourceSummary> bySource)
    {
    }

    public record SourceSummary(
        Integer sid,
        String sourceName,
        long monitoredTables,
        long anomalyTables,
        Map<String, Long> byType,
        double anomalyRate)
    {
    }

    public record Item(
        long tid,
        Integer sid,
        String sourceName,
        String sourceDb,
        String sourceTable,
        Integer targetId,
        String targetType,
        String targetName,
        String targetDb,
        String targetTable,
        String writeMode,
        String status,
        List<String> types,
        int severity,
        Integer staticDays,
        String lastSuccessBizDate,
        String startDate,
        String endDate,
        Integer dayCount,
        Integer zeroDays,
        Long minRecs,
        Long maxRecs,
        Double changeRatePct,
        Integer minSecs,
        Integer maxSecs,
        Double timeChangeRatePct,
        Integer expectedDays,
        Integer actualDays,
        Integer missingDays,
        String firstMissingDate,
        String lastMissingDate,
        String lastCollectDate,
        List<String> missingDates,
        Integer reconcileFailDays,
        String reconcileLastDate,
        Long reconcileDiff,
        String reconcileMessage,
        Trend trend)
    {
        public Item withTrend(Trend value)
        {
            return new Item(
                tid, sid, sourceName, sourceDb, sourceTable, targetId, targetType, targetName,
                targetDb, targetTable, writeMode, status, types, severity, staticDays,
                lastSuccessBizDate, startDate, endDate, dayCount, zeroDays, minRecs, maxRecs,
                changeRatePct, minSecs, maxSecs, timeChangeRatePct, expectedDays, actualDays,
                missingDays, firstMissingDate, lastMissingDate, lastCollectDate, missingDates,
                reconcileFailDays, reconcileLastDate, reconcileDiff, reconcileMessage, value);
        }
    }

    /**
     * Compact per-table series for the row sparkline. Missing days are null so the UI can show
     * gaps instead of connecting across days when nothing was collected.
     */
    public record Trend(String from, String to, List<Long> recs, List<Integer> secs)
    {
    }
}
