package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.dto.InsightAckItem;
import com.wgzhao.addax.admin.dto.InsightAckRequest;
import com.wgzhao.addax.admin.dto.InsightQuery;
import com.wgzhao.addax.admin.dto.InsightResponse;
import com.wgzhao.addax.admin.repository.EtlTableRepo;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.AllArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Data-insight report over collection statistics.
 *
 * <p>Every panel shares one business-date window and one "valid table" definition
 * (source enabled, table not paused, not retired), so a single page never mixes two
 * time anchors or silently reports retired tables. The six anomaly types are queried
 * separately and merged per table, because a table can be both stale and missing while
 * the tab counts still need to stay per type.</p>
 */
@Service
@AllArgsConstructor
public class InsightService
{
    public static final String TYPE_MISSING = "missingCollect";
    public static final String TYPE_EMPTY = "emptyCollect";
    public static final String TYPE_NO_CHANGE = "noChange";
    public static final String TYPE_LOW_CHANGE = "lowChange";
    public static final String TYPE_HIGH_CHANGE = "highChange";
    public static final String TYPE_TIME_CHANGE = "timeChange";
    public static final String TYPE_RECONCILE = "reconcileFail";

    private static final List<String> ALL_TYPES = List.of(
        TYPE_MISSING, TYPE_EMPTY, TYPE_NO_CHANGE, TYPE_LOW_CHANGE, TYPE_HIGH_CHANGE,
        TYPE_TIME_CHANGE, TYPE_RECONCILE);

    // Enough history to tell "stopped changing two months ago" from "changed last week"; the
    // lookback is restricted to tables already flagged in the window, so the cost stays bounded.
    private static final int LOOKBACK_DAYS = 180;
    private static final int MAX_WINDOW_DAYS = 365;
    private static final int MAX_PAGE_SIZE = 200;
    private static final Thresholds DEFAULT_THRESHOLDS = new Thresholds(2, 40, 40, 2);

    private static final String COMMON_COLUMNS = """
        v.id as tid,
        v.sid,
        v.name as source_name,
        v.source_db,
        v.source_table,
        v.target_id,
        v.target_type,
        v.target_name,
        v.target_db,
        v.target_table,
        v.write_mode,
        v.status,
        v.created_at::date as created_date
        """;

    private static final String DAILY_CTE = """
        daily as (
          select distinct on (tid, biz_date) tid, biz_date, total_recs, take_secs
          from etl_statistic
          where biz_date >= ?::date and biz_date <= ?::date
          order by tid, biz_date desc, start_at desc nulls last, id desc
        )
        """;

    private final JdbcTemplate jdbcTemplate;
    private final SystemConfigService configService;
    private final CalendarService calendarService;
    private final EtlTableRepo etlTableRepo;

    public InsightResponse query(InsightQuery query)
    {
        LocalDate bizDate = configService.getBizDateAsDate();
        Window window = resolveWindow(query, bizDate);
        Filter filter = buildFilter(query);

        Map<Integer, Thresholds> thresholds = loadThresholds();
        Map<Long, ItemBuilder> builders = new LinkedHashMap<>();
        collect(builders, filterByThresholds(queryNoChange(window, filter), TYPE_NO_CHANGE, thresholds),
            TYPE_NO_CHANGE);
        collect(builders, filterByThresholds(queryEmptyCollect(window, filter), TYPE_EMPTY, thresholds),
            TYPE_EMPTY);
        collect(builders, filterByThresholds(queryLowChange(window, filter), TYPE_LOW_CHANGE, thresholds),
            TYPE_LOW_CHANGE);
        collect(builders, filterByThresholds(queryHighChange(window, filter), TYPE_HIGH_CHANGE, thresholds),
            TYPE_HIGH_CHANGE);
        collect(builders, filterByThresholds(queryTimeChange(window, filter), TYPE_TIME_CHANGE, thresholds),
            TYPE_TIME_CHANGE);
        collect(builders, queryReconcileFail(window, filter), TYPE_RECONCILE);
        collectMissing(builders, window, filter, query);

        // A table that owes collection days must not also be labelled "no change" or "low
        // change": those judgments only saw the days it did collect, and an operator would
        // otherwise be invited to stop a table that actually stopped producing.
        for (ItemBuilder builder : builders.values()) {
            if (builder.types.contains(TYPE_MISSING)) {
                // Reconcile failures are an independent read/write assertion; keep them visible
                // next to a missing-day signal instead of hiding one behind the other.
                builder.types.retainAll(Set.of(TYPE_MISSING, TYPE_RECONCILE));
            }
        }

        removeAcknowledged(builders, loadActiveAcks(bizDate));

        applyStaticDays(builders, bizDate, query.minStaticDays());

        Map<String, Long> byType = new LinkedHashMap<>();
        for (String type : ALL_TYPES) {
            byType.put(type, 0L);
        }
        for (ItemBuilder builder : builders.values()) {
            for (String type : builder.types) {
                byType.merge(type, 1L, Long::sum);
            }
        }

        List<InsightResponse.Item> items = builders.values().stream()
            .map(this::buildItem)
            .filter(item -> matchesType(item, query.types()))
            .sorted(comparator(query.sortBy(), query.sortDir()))
            .toList();

        int pageSize = Math.min(MAX_PAGE_SIZE, Math.max(1, query.pageSize()));
        int page = Math.max(0, query.page());
        long offset = (long) page * pageSize;
        int fromIndex = (int) Math.min(items.size(), offset);
        int toIndex = (int) Math.min(items.size(), offset + pageSize);
        List<InsightResponse.Item> pageItems = withTrends(items.subList(fromIndex, toIndex), window);

        InsightResponse.Summary summary = new InsightResponse.Summary(
            countMonitored(filter),
            countTablesWithStats(window, filter),
            builders.size(),
            byType,
            sourceSummary(filter, builders));

        return new InsightResponse(
            bizDate.toString(),
            window.from().toString(),
            window.to().toString(),
            window.days(),
            summary,
            pageItems,
            page,
            pageSize,
            items.size());
    }

    private List<Map<String, Object>> queryNoChange(Window window, Filter filter)
    {
        String sql = """
            with %s,
            agg as (
              select d.tid,
                     min(d.biz_date) as start_date,
                     max(d.biz_date) as end_date,
                     count(*) as day_count,
                     min(d.total_recs) as min_recs,
                     max(d.total_recs) as max_recs
              from daily d
              join vw_etl_table_with_source v on v.id = d.tid
              where 1 = 1 %s
              group by d.tid
              having count(*) >= 1 and min(d.total_recs) = max(d.total_recs) and max(d.total_recs) > 0
            )
            select %s, a.start_date, a.end_date, a.day_count, a.min_recs, a.max_recs
            from agg a
            join vw_etl_table_with_source v on v.id = a.tid
            order by a.max_recs desc, v.id
            """.formatted(DAILY_CTE, filter.where(), COMMON_COLUMNS);
        return jdbcTemplate.queryForList(sql, windowParams(window, filter).toArray());
    }

    private List<Map<String, Object>> queryEmptyCollect(Window window, Filter filter)
    {
        String sql = """
            with %s,
            agg as (
              select d.tid,
                     min(d.biz_date) as start_date,
                     max(d.biz_date) as end_date,
                     count(*) as day_count,
                     min(d.total_recs) as min_recs,
                     max(d.total_recs) as max_recs,
                     sum(case when d.total_recs = 0 then 1 else 0 end) as zero_days
              from daily d
              join vw_etl_table_with_source v on v.id = d.tid
              where 1 = 1 %s
              group by d.tid
              having count(*) >= 1 and min(d.total_recs) = 0
            )
            select %s, a.start_date, a.end_date, a.day_count, a.min_recs, a.max_recs, a.zero_days
            from agg a
            join vw_etl_table_with_source v on v.id = a.tid
            order by a.zero_days desc, a.max_recs desc, v.id
            """.formatted(DAILY_CTE, filter.where(), COMMON_COLUMNS);
        return jdbcTemplate.queryForList(sql, windowParams(window, filter).toArray());
    }

    private List<Map<String, Object>> queryLowChange(Window window, Filter filter)
    {
        String sql = """
            with %s,
            agg as (
              select d.tid,
                     min(d.biz_date) as start_date,
                     max(d.biz_date) as end_date,
                     count(*) as day_count,
                     min(d.total_recs) as min_recs,
                     max(d.total_recs) as max_recs
              from daily d
              join vw_etl_table_with_source v on v.id = d.tid
              where 1 = 1 %s
              group by d.tid
              having count(*) >= 1
                 and min(d.total_recs) > 0
                 and round(abs(max(d.total_recs) - min(d.total_recs)) * 100.0
                           / nullif(min(d.total_recs), 0), 2) > 0
            )
            select %s, a.start_date, a.end_date, a.day_count, a.min_recs, a.max_recs,
                   round(abs(a.max_recs - a.min_recs) * 100.0 / nullif(a.min_recs, 0), 2) as change_rate_pct
            from agg a
            join vw_etl_table_with_source v on v.id = a.tid
            order by change_rate_pct asc, a.max_recs desc, v.id
            """.formatted(DAILY_CTE, filter.where(), COMMON_COLUMNS);
        return jdbcTemplate.queryForList(sql, windowParams(window, filter).toArray());
    }

    private List<Map<String, Object>> queryHighChange(Window window, Filter filter)
    {
        String sql = """
            with %s,
            agg as (
              select d.tid,
                     min(d.biz_date) as start_date,
                     max(d.biz_date) as end_date,
                     count(*) as day_count,
                     min(d.total_recs) as min_recs,
                     max(d.total_recs) as max_recs
              from daily d
              join vw_etl_table_with_source v on v.id = d.tid
              where 1 = 1 %s
              group by d.tid
              having count(*) >= 1
                 and min(d.total_recs) > 0
            )
            select %s, a.start_date, a.end_date, a.day_count, a.min_recs, a.max_recs,
                   round(abs(a.max_recs - a.min_recs) * 100.0 / nullif(a.min_recs, 0), 2) as change_rate_pct
            from agg a
            join vw_etl_table_with_source v on v.id = a.tid
            order by change_rate_pct desc, a.max_recs desc, v.id
            """.formatted(DAILY_CTE, filter.where(), COMMON_COLUMNS);
        return jdbcTemplate.queryForList(sql, windowParams(window, filter).toArray());
    }

    private List<Map<String, Object>> queryTimeChange(Window window, Filter filter)
    {
        String sql = """
            with daily as (
              select distinct on (tid, biz_date) tid, biz_date, take_secs
              from etl_statistic
              where biz_date >= ?::date and biz_date <= ?::date
              order by tid, biz_date desc, start_at desc nulls last, id desc
            ),
            agg as (
              select d.tid,
                     min(d.biz_date) as start_date,
                     max(d.biz_date) as end_date,
                     count(*) as day_count,
                     min(d.take_secs) as min_secs,
                     max(d.take_secs) as max_secs
              from daily d
              join vw_etl_table_with_source v on v.id = d.tid
              where 1 = 1 %s
              group by d.tid
              having count(*) >= 1
                 and min(d.take_secs) > 0
            )
            select %s, a.start_date, a.end_date, a.day_count, a.min_secs, a.max_secs,
                   round(abs(a.max_secs - a.min_secs) * 100.0 / nullif(a.min_secs, 0), 2) as time_change_rate_pct
            from agg a
            join vw_etl_table_with_source v on v.id = a.tid
            order by time_change_rate_pct desc, a.max_secs desc, v.id
            """.formatted(filter.where(), COMMON_COLUMNS);
        return jdbcTemplate.queryForList(sql, windowParams(window, filter).toArray());
    }

    private List<Map<String, Object>> queryReconcileFail(Window window, Filter filter)
    {
        String sql = """
            with latest as (
              select distinct on (tid, biz_date) tid, biz_date, status, diff, message, created_at
              from etl_reconcile
              where biz_date >= ?::date and biz_date <= ?::date
              order by tid, biz_date desc, created_at desc, id desc
            ),
            fail as (
              select tid,
                     count(*) as fail_days,
                     max(biz_date) as last_fail_date,
                     max(abs(coalesce(diff, 0))) as max_diff,
                     (array_agg(message order by biz_date desc, created_at desc))[1] as last_message
              from latest
              where status = 'FAIL'
              group by tid
            )
            select %s, f.fail_days, f.last_fail_date, f.max_diff, f.last_message
            from fail f
            join vw_etl_table_with_source v on v.id = f.tid
            where 1 = 1 %s
            order by f.fail_days desc, f.last_fail_date desc, v.id
            """.formatted(COMMON_COLUMNS, filter.where());
        List<Object> params = new ArrayList<>();
        params.add(window.from());
        params.add(window.to());
        params.addAll(filter.params());
        return jdbcTemplate.queryForList(sql, params.toArray());
    }

    /**
     * Trends are attached after pagination so a page never pays for series it will not render.
     * Nulls preserve days with no statistic, which is exactly the gap the sparkline should show.
     */
    private List<InsightResponse.Item> withTrends(List<InsightResponse.Item> items, Window window)
    {
        if (items.isEmpty()) {
            return List.of();
        }
        List<Long> tids = items.stream().map(InsightResponse.Item::tid).toList();
        String placeholders = tids.stream().map(id -> "?").collect(Collectors.joining(","));
        String sql = """
            with daily as (
              select distinct on (tid, biz_date) tid, biz_date, total_recs, take_secs
              from etl_statistic
              where biz_date >= ?::date and biz_date <= ?::date
                and tid in (%s)
              order by tid, biz_date desc, start_at desc nulls last, id desc
            )
            select tid, biz_date, total_recs, take_secs
            from daily
            order by tid, biz_date
            """.formatted(placeholders);
        List<Object> params = new ArrayList<>();
        params.add(window.from());
        params.add(window.to());
        params.addAll(tids);

        Map<Long, Map<LocalDate, Object[]>> series = new HashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(sql, params.toArray())) {
            long tid = ((Number) row.get("tid")).longValue();
            LocalDate date = toLocalDate(row.get("biz_date"));
            if (date == null) {
                continue;
            }
            series.computeIfAbsent(tid, key -> new HashMap<>())
                .put(date, new Object[] {toLong(row.get("total_recs")), toInteger(row.get("take_secs"))});
        }

        List<InsightResponse.Item> result = new ArrayList<>(items.size());
        for (InsightResponse.Item item : items) {
            Map<LocalDate, Object[]> byDate = series.get(item.tid());
            if (byDate == null) {
                result.add(item);
                continue;
            }
            List<Long> recs = new ArrayList<>();
            List<Integer> secs = new ArrayList<>();
            LocalDate date = window.from();
            while (!date.isAfter(window.to())) {
                Object[] point = byDate.get(date);
                recs.add(point == null ? null : (Long) point[0]);
                secs.add(point == null ? null : (Integer) point[1]);
                date = date.plusDays(1);
            }
            result.add(item.withTrend(new InsightResponse.Trend(
                window.from().toString(), window.to().toString(), recs, secs)));
        }
        return result;
    }

    private void collectMissing(Map<Long, ItemBuilder> builders, Window window, Filter filter, InsightQuery query)
    {
        LocalDate bizDate = window.to();
        for (String calendar : calendarsToCheck(query.calendars())) {
            List<LocalDate> expected = calendarService.businessDatesInWindow(calendar, window.from(), bizDate);
            if (expected.isEmpty()) {
                continue;
            }
            for (Map<String, Object> row : queryMissingForCalendar(window, filter, calendar, expected)) {
                collect(builders, List.of(row), TYPE_MISSING);
            }
        }
    }

    private List<String> calendarsToCheck(List<String> requested)
    {
        if (requested != null && !requested.isEmpty()) {
            return requested;
        }
        return etlTableRepo.findCalendarsInUse();
    }

    private List<Map<String, Object>> queryMissingForCalendar(Window window, Filter filter, String calendar,
        List<LocalDate> expected)
    {
        String sql = """
            with date_span as (
              select unnest(?::date[]) as biz_date
            ),
            valid_tables as (
              select v.id as tid,
                     v.sid,
                     v.name as source_name,
                     v.source_db,
                     v.source_table,
                     v.target_id,
                     v.target_type,
                     v.target_name,
                     v.target_db,
                     v.target_table,
                     v.write_mode,
                     v.status,
                     coalesce(v.created_at::date, ?::date) as created_date
              from vw_etl_table_with_source v
              where 1 = 1
                and coalesce(nullif(v.calendar, ''), 'NATURAL_DAY') = ?
                %s
            ),
            daily as (
              select distinct on (tid, biz_date) tid, biz_date
              from etl_statistic
              where biz_date >= ?::date and biz_date <= ?::date
              order by tid, biz_date desc, start_at desc nulls last, id desc
            ),
            expected as (
              select t.tid, count(*) as expected_days
              from valid_tables t
              join date_span d on d.biz_date >= t.created_date
              group by t.tid
            ),
            missing as (
              select t.tid, d.biz_date
              from valid_tables t
              cross join date_span d
              left join daily s on s.tid = t.tid and s.biz_date = d.biz_date
              where s.tid is null
                and d.biz_date >= t.created_date
            ),
            missing_agg as (
              select t.tid,
                     t.source_db,
                     t.source_table,
                     t.target_db,
                     t.target_table,
                     t.created_date,
                     count(*) as missing_days,
                     min(m.biz_date) as first_missing_date,
                     max(m.biz_date) as last_missing_date,
                     string_agg(to_char(m.biz_date, 'YYYY-MM-DD'), ' | ' order by m.biz_date) as missing_dates
              from missing m
              join valid_tables t on t.tid = m.tid
              group by t.tid, t.source_db, t.source_table, t.target_db, t.target_table, t.created_date
            ),
            actual as (
              select d.tid, max(d.biz_date) as last_collect_date
              from daily d
              group by d.tid
            )
            select t.tid,
                   t.sid,
                   t.source_name,
                   t.source_db,
                   t.source_table,
                   t.target_id,
                   t.target_type,
                   t.target_name,
                   t.target_db,
                   t.target_table,
                   t.write_mode,
                   t.status,
                   t.created_date,
                   coalesce(e.expected_days, 0) as expected_days,
                   (coalesce(e.expected_days, 0) - m.missing_days) as actual_days,
                   m.missing_days,
                   m.first_missing_date,
                   m.last_missing_date,
                   m.missing_dates,
                   a.last_collect_date
            from missing_agg m
            join valid_tables t on t.tid = m.tid
            left join expected e on e.tid = m.tid
            left join actual a on a.tid = m.tid
            order by m.missing_days desc, m.last_missing_date desc, t.source_db, t.source_table
            """.formatted(filter.where());

        List<Object> params = new ArrayList<>();
        params.add(toDateArrayLiteral(expected));
        params.add(window.from());
        params.add(calendar);
        params.addAll(filter.params());
        params.add(window.from());
        params.add(window.to());
        return jdbcTemplate.queryForList(sql, params.toArray());
    }

    private void collect(Map<Long, ItemBuilder> builders, List<Map<String, Object>> rows, String type)
    {
        for (Map<String, Object> row : rows) {
            Object rawTid = row.get("tid");
            if (rawTid == null) {
                continue;
            }
            long tid = ((Number) rawTid).longValue();
            ItemBuilder builder = builders.computeIfAbsent(tid, ItemBuilder::new);
            builder.fillCommon(row);
            builder.types.add(type);
            switch (type) {
                case TYPE_NO_CHANGE -> builder.fillRows(row);
                case TYPE_EMPTY -> {
                    builder.fillRows(row);
                    builder.zeroDays = toInteger(row.get("zero_days"));
                }
                case TYPE_LOW_CHANGE, TYPE_HIGH_CHANGE -> {
                    builder.fillRows(row);
                    builder.changeRatePct = toDouble(row.get("change_rate_pct"));
                }
                case TYPE_TIME_CHANGE -> {
                    builder.fillRows(row);
                    builder.minSecs = toInteger(row.get("min_secs"));
                    builder.maxSecs = toInteger(row.get("max_secs"));
                    builder.timeChangeRatePct = toDouble(row.get("time_change_rate_pct"));
                }
                case TYPE_MISSING -> builder.fillMissing(row);
                case TYPE_RECONCILE -> builder.fillReconcile(row);
                default -> {
                }
            }
        }
    }

    /**
     * Static days is measured against the business date, not the window start: a table that has
     * not changed for 90 days must still show 90 when the page window is 15 days. The lookback
     * query is limited to tables already flagged by the window queries.
     */
    private void applyStaticDays(Map<Long, ItemBuilder> builders, LocalDate bizDate, int minStaticDays)
    {
        if (builders.isEmpty()) {
            return;
        }
        List<Long> tids = new ArrayList<>(builders.keySet());
        String placeholders = tids.stream().map(id -> "?").collect(Collectors.joining(","));
        String sql = """
            with daily as (
              select distinct on (tid, biz_date) tid, biz_date, total_recs
              from etl_statistic
              where biz_date >= ?::date and biz_date <= ?::date
                and tid in (%s)
              order by tid, biz_date desc, start_at desc nulls last, id desc
            ),
            changes as (
              select tid,
                     max(biz_date) filter (where total_recs is distinct from prev) as last_change,
                     max(biz_date) as last_stats_date
              from (
                select tid,
                       biz_date,
                       total_recs,
                       lag(total_recs) over (partition by tid order by biz_date) as prev
                from daily
              ) x
              group by tid
            )
            select tid, last_change, last_stats_date from changes
            """.formatted(placeholders);

        List<Object> params = new ArrayList<>();
        params.add(bizDate.minusDays(LOOKBACK_DAYS - 1L));
        params.add(bizDate);
        params.addAll(tids);

        Map<Long, LocalDate[]> changes = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(sql, params.toArray())) {
            long tid = ((Number) row.get("tid")).longValue();
            changes.put(tid, new LocalDate[] {toLocalDate(row.get("last_change")), toLocalDate(row.get("last_stats_date"))});
        }

        Iterator<Map.Entry<Long, ItemBuilder>> iterator = builders.entrySet().iterator();
        while (iterator.hasNext()) {
            ItemBuilder builder = iterator.next().getValue();
            LocalDate[] row = changes.get(builder.tid);
            LocalDate lastChange = row == null ? null : row[0];
            LocalDate lastStats = row == null ? null : row[1];
            // A table that never collected has no "static days" — its signal is missing days,
            // not a row count that stayed flat since creation.
            LocalDate baseline = lastChange != null ? lastChange
                : lastStats != null ? builder.createdDate : null;
            builder.staticDays = baseline == null ? null
                : (int) Math.max(0, ChronoUnit.DAYS.between(baseline, bizDate));
            builder.lastSuccessBizDate = lastStats != null ? lastStats.toString() : builder.lastCollectDate;

            // Only the no-change panel claims "static for N days"; the other panels must not
            // disappear just because the same table is also stale.
            if (minStaticDays > 0 && builder.types.contains(TYPE_NO_CHANGE)
                && (builder.staticDays == null || builder.staticDays < minStaticDays)) {
                builder.types.remove(TYPE_NO_CHANGE);
            }
            if (builder.types.isEmpty()) {
                iterator.remove();
            }
        }
    }

    private InsightResponse.Item buildItem(ItemBuilder builder)
    {
        return new InsightResponse.Item(
            builder.tid,
            builder.sid,
            builder.sourceName,
            builder.sourceDb,
            builder.sourceTable,
            builder.targetId,
            builder.targetType,
            builder.targetName,
            builder.targetDb,
            builder.targetTable,
            builder.writeMode,
            builder.status,
            List.copyOf(builder.types),
            severity(builder),
            builder.staticDays,
            builder.lastSuccessBizDate,
            builder.startDate,
            builder.endDate,
            builder.dayCount,
            builder.zeroDays,
            builder.minRecs,
            builder.maxRecs,
            builder.changeRatePct,
            builder.minSecs,
            builder.maxSecs,
            builder.timeChangeRatePct,
            builder.expectedDays,
            builder.actualDays,
            builder.missingDays,
            builder.firstMissingDate,
            builder.lastMissingDate,
            builder.lastCollectDate,
            builder.missingDates,
            builder.reconcileFailDays,
            builder.reconcileLastDate,
            builder.reconcileDiff,
            builder.reconcileMessage,
            null);
    }

    /**
     * Severity is intentionally coarse: it orders the all-anomalies view, while the per-type
     * tabs keep their metric-specific sorting. Missing days and static days carry the most
     * operational risk, so they dominate the other signals.
     */
    private static int severity(ItemBuilder builder)
    {
        int max = 0;
        for (String type : builder.types) {
            int value = switch (type) {
                case TYPE_MISSING -> builder.missingDays == null ? 60
                    : builder.missingDays >= 7 ? 100 : builder.missingDays >= 3 ? 80 : 60;
                case TYPE_EMPTY -> builder.zeroDays != null && builder.dayCount != null
                    && builder.zeroDays >= builder.dayCount ? 90 : 75;
                case TYPE_NO_CHANGE -> builder.staticDays == null ? 50
                    : builder.staticDays >= 90 ? 85 : builder.staticDays >= 30 ? 70 : 50;
                case TYPE_HIGH_CHANGE -> builder.changeRatePct != null && builder.changeRatePct >= 100 ? 65 : 55;
                case TYPE_TIME_CHANGE -> builder.timeChangeRatePct != null && builder.timeChangeRatePct >= 200 ? 55 : 45;
                case TYPE_RECONCILE -> builder.reconcileFailDays != null && builder.reconcileFailDays >= 3 ? 95 : 90;
                case TYPE_LOW_CHANGE -> 40;
                default -> 0;
            };
            max = Math.max(max, value);
        }
        return max;
    }

    private static double impact(InsightResponse.Item item)
    {
        double impact = 0;
        if (item.missingDays() != null) {
            impact = Math.max(impact, item.missingDays());
        }
        if (item.staticDays() != null) {
            impact = Math.max(impact, item.staticDays());
        }
        if (item.changeRatePct() != null) {
            impact = Math.max(impact, item.changeRatePct());
        }
        if (item.timeChangeRatePct() != null) {
            impact = Math.max(impact, item.timeChangeRatePct());
        }
        if (item.reconcileFailDays() != null) {
            impact = Math.max(impact, item.reconcileFailDays());
        }
        if (item.dayCount() != null) {
            impact = Math.max(impact, item.dayCount());
        }
        return impact;
    }

    private static Comparator<InsightResponse.Item> comparator(String sortBy, String sortDir)
    {
        String key = sortBy == null ? "" : sortBy;
        Comparator<InsightResponse.Item> primary;
        boolean ascendingDefault;
        switch (key) {
            case "staticDays" -> {
                primary = Comparator.comparing(InsightResponse.Item::staticDays,
                    Comparator.nullsLast(Integer::compareTo));
                ascendingDefault = false;
            }
            case "missingDays" -> {
                primary = Comparator.comparing(InsightResponse.Item::missingDays,
                    Comparator.nullsLast(Integer::compareTo));
                ascendingDefault = false;
            }
            case "changeRatePct" -> {
                primary = Comparator.comparing(InsightResponse.Item::changeRatePct,
                    Comparator.nullsLast(Double::compareTo));
                ascendingDefault = false;
            }
            case "timeChangeRatePct" -> {
                primary = Comparator.comparing(InsightResponse.Item::timeChangeRatePct,
                    Comparator.nullsLast(Double::compareTo));
                ascendingDefault = false;
            }
            case "dayCount" -> {
                primary = Comparator.comparing(InsightResponse.Item::dayCount,
                    Comparator.nullsLast(Integer::compareTo));
                ascendingDefault = false;
            }
            case "lastSuccessBizDate" -> {
                primary = Comparator.comparing(InsightResponse.Item::lastSuccessBizDate,
                    Comparator.nullsLast(String::compareTo));
                ascendingDefault = true;
            }
            case "sourceName" -> {
                primary = Comparator.comparing(InsightResponse.Item::sourceName,
                    Comparator.nullsLast(String::compareTo));
                ascendingDefault = true;
            }
            case "sourceTable" -> {
                primary = Comparator.comparing(InsightResponse.Item::sourceTable,
                    Comparator.nullsLast(String::compareTo));
                ascendingDefault = true;
            }
            case "tid" -> {
                primary = Comparator.comparingLong(InsightResponse.Item::tid);
                ascendingDefault = true;
            }
            default -> {
                primary = Comparator.comparingInt(InsightResponse.Item::severity);
                return primary.reversed()
                    .thenComparing(Comparator.comparingDouble(InsightService::impact).reversed())
                    .thenComparingLong(InsightResponse.Item::tid);
            }
        }
        boolean descending = sortDir == null || sortDir.isBlank()
            ? !ascendingDefault
            : "desc".equalsIgnoreCase(sortDir);
        if (descending) {
            primary = primary.reversed();
        }
        return primary
            .thenComparing(Comparator.comparingInt(InsightResponse.Item::severity).reversed())
            .thenComparingLong(InsightResponse.Item::tid);
    }

    private static boolean matchesType(InsightResponse.Item item, List<String> requested)
    {
        if (requested == null || requested.isEmpty()) {
            return true;
        }
        for (String type : requested) {
            if (item.types().contains(type)) {
                return true;
            }
        }
        return false;
    }

    private List<InsightResponse.SourceSummary> sourceSummary(Filter filter, Map<Long, ItemBuilder> builders)
    {
        String sql = """
            select v.sid, v.name as source_name, count(*) as monitored
            from vw_etl_table_with_source v
            where 1 = 1 %s
            group by v.sid, v.name
            """.formatted(filter.where());
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, filter.params().toArray());

        Map<Integer, String> names = new LinkedHashMap<>();
        Map<Integer, Long> monitored = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Integer sid = toInteger(row.get("sid"));
            if (sid == null) {
                continue;
            }
            names.put(sid, (String) row.get("source_name"));
            monitored.put(sid, toLong(row.get("monitored")) == null ? 0L : toLong(row.get("monitored")));
        }

        Map<Integer, Long> anomalies = new HashMap<>();
        Map<Integer, Map<String, Long>> typesBySource = new HashMap<>();
        for (ItemBuilder builder : builders.values()) {
            if (builder.sid == null || !monitored.containsKey(builder.sid)) {
                continue;
            }
            anomalies.merge(builder.sid, 1L, Long::sum);
            Map<String, Long> types = typesBySource.computeIfAbsent(builder.sid, key -> new LinkedHashMap<>());
            for (String type : builder.types) {
                types.merge(type, 1L, Long::sum);
            }
        }

        List<InsightResponse.SourceSummary> result = new ArrayList<>();
        for (Map.Entry<Integer, Long> entry : monitored.entrySet()) {
            Integer sid = entry.getKey();
            long monitoredCount = entry.getValue();
            long anomalyCount = anomalies.getOrDefault(sid, 0L);
            Map<String, Long> byType = new LinkedHashMap<>();
            for (String type : ALL_TYPES) {
                byType.put(type, typesBySource.getOrDefault(sid, Map.of()).getOrDefault(type, 0L));
            }
            double rate = monitoredCount == 0 ? 0
                : Math.round(anomalyCount * 1000.0 / monitoredCount) / 10.0;
            result.add(new InsightResponse.SourceSummary(
                sid, names.get(sid), monitoredCount, anomalyCount, byType, rate));
        }
        result.sort(Comparator.comparingDouble(InsightResponse.SourceSummary::anomalyRate).reversed()
            .thenComparing(Comparator.comparingLong(InsightResponse.SourceSummary::anomalyTables).reversed())
            .thenComparing(Comparator.comparingLong(InsightResponse.SourceSummary::monitoredTables).reversed())
            .thenComparing(item -> item.sourceName() == null ? "" : item.sourceName()));
        return result;
    }

    private Map<Long, Set<String>> loadActiveAcks(LocalDate bizDate)
    {
        String sql = """
            select tid, anomaly_type
            from etl_insight_ack
            where expires_on >= ?::date
            """;
        Map<Long, Set<String>> acks = new HashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(sql, bizDate)) {
            long tid = ((Number) row.get("tid")).longValue();
            acks.computeIfAbsent(tid, key -> new LinkedHashSet<>())
                .add(String.valueOf(row.get("anomaly_type")));
        }
        return acks;
    }

    private static void removeAcknowledged(Map<Long, ItemBuilder> builders, Map<Long, Set<String>> acks)
    {
        if (acks.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<Long, ItemBuilder>> iterator = builders.entrySet().iterator();
        while (iterator.hasNext()) {
            ItemBuilder builder = iterator.next().getValue();
            Set<String> acked = acks.get(builder.tid);
            if (acked != null) {
                builder.types.removeAll(acked);
            }
            if (builder.types.isEmpty()) {
                iterator.remove();
            }
        }
    }

    public List<InsightAckItem> listAcks()
    {
        LocalDate bizDate = configService.getBizDateAsDate();
        String sql = """
            select a.tid,
                   a.anomaly_type,
                   a.reason,
                   a.expires_on,
                   a.created_by,
                   a.created_at::text as created_at,
                   v.name as source_name,
                   v.source_db,
                   v.source_table
            from etl_insight_ack a
            join vw_etl_table_with_source v on v.id = a.tid
            where a.expires_on >= ?::date
            order by a.expires_on, v.source_db, v.source_table, a.anomaly_type
            """;
        List<InsightAckItem> result = new ArrayList<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(sql, bizDate)) {
            result.add(new InsightAckItem(
                ((Number) row.get("tid")).longValue(),
                String.valueOf(row.get("anomaly_type")),
                (String) row.get("reason"),
                toDateString(row.get("expires_on")),
                (String) row.get("created_by"),
                (String) row.get("created_at"),
                (String) row.get("source_name"),
                (String) row.get("source_db"),
                (String) row.get("source_table")));
        }
        return result;
    }

    public int upsertAcks(InsightAckRequest request, String username)
    {
        LocalDate expiresOn = configService.getBizDateAsDate()
            .plusDays(Math.min(365, Math.max(1, request.days())));
        String reason = request.reason() == null ? null : request.reason().trim();
        if (reason != null && reason.length() > 500) {
            reason = reason.substring(0, 500);
        }
        int updated = 0;
        Set<String> types = new LinkedHashSet<>();
        for (String type : request.types() == null ? List.<String>of() : request.types()) {
            if (isKnownType(type)) {
                types.add(type);
            }
        }
        for (String type : types) {
            updated += jdbcTemplate.update("""
                insert into etl_insight_ack (tid, anomaly_type, reason, expires_on, created_by, created_at)
                values (?, ?, ?, ?, ?, now())
                on conflict (tid, anomaly_type) do update
                set reason = excluded.reason,
                    expires_on = excluded.expires_on,
                    created_by = excluded.created_by,
                    created_at = now()
                """, request.tid(), type, reason, expiresOn, username);
        }
        return updated;
    }

    public int deleteAcks(long tid)
    {
        return jdbcTemplate.update("delete from etl_insight_ack where tid = ?", tid);
    }

    public boolean tableExists(long tid)
    {
        return etlTableRepo.existsById(tid);
    }

    public static boolean isKnownType(String type)
    {
        return ALL_TYPES.contains(type);
    }

    private long countMonitored(Filter filter)
    {
        String sql = "select count(*) from vw_etl_table_with_source v where 1 = 1 " + filter.where();
        Long count = jdbcTemplate.queryForObject(sql, Long.class, filter.params().toArray());
        return count == null ? 0 : count;
    }

    private long countTablesWithStats(Window window, Filter filter)
    {
        String sql = """
            select count(distinct s.tid)
            from etl_statistic s
            join vw_etl_table_with_source v on v.id = s.tid
            where s.biz_date >= ?::date and s.biz_date <= ?::date
            %s
            """.formatted(filter.where());
        List<Object> params = new ArrayList<>();
        params.add(window.from());
        params.add(window.to());
        params.addAll(filter.params());
        Long count = jdbcTemplate.queryForObject(sql, Long.class, params.toArray());
        return count == null ? 0 : count;
    }

    private static List<Object> windowParams(Window window, Filter filter)
    {
        List<Object> params = new ArrayList<>();
        params.add(window.from());
        params.add(window.to());
        params.addAll(filter.params());
        return params;
    }

    /**
     * Thresholds live on the collection source. The SQL queries deliberately return every
     * candidate and this filter applies the source's own low/high/runtime/min-days values,
     * so a noisy CRM source and a stable dimension source can use different tolerances.
     */
    private Map<Integer, Thresholds> loadThresholds()
    {
        String sql = """
            select id,
                   coalesce((insight_config->>'lowRate')::numeric, 2) as low_rate,
                   coalesce((insight_config->>'highRate')::numeric, 40) as high_rate,
                   coalesce((insight_config->>'timeRate')::numeric, 40) as time_rate,
                   coalesce((insight_config->>'minDays')::int, 2) as min_days
            from etl_source
            """;
        Map<Integer, Thresholds> thresholds = new HashMap<>();
        for (Map<String, Object> row : jdbcTemplate.queryForList(sql)) {
            thresholds.put(((Number) row.get("id")).intValue(), new Thresholds(
                toDouble(row.get("low_rate")) == null ? DEFAULT_THRESHOLDS.lowRate() : toDouble(row.get("low_rate")),
                toDouble(row.get("high_rate")) == null ? DEFAULT_THRESHOLDS.highRate() : toDouble(row.get("high_rate")),
                toDouble(row.get("time_rate")) == null ? DEFAULT_THRESHOLDS.timeRate() : toDouble(row.get("time_rate")),
                toInteger(row.get("min_days")) == null ? DEFAULT_THRESHOLDS.minDays() : toInteger(row.get("min_days"))));
        }
        return thresholds;
    }

    private static List<Map<String, Object>> filterByThresholds(
        List<Map<String, Object>> rows, String type, Map<Integer, Thresholds> configured)
    {
        List<Map<String, Object>> filtered = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Integer sid = toInteger(row.get("sid"));
            Thresholds threshold = sid == null ? DEFAULT_THRESHOLDS
                : configured.getOrDefault(sid, DEFAULT_THRESHOLDS);
            Integer days = toInteger(row.get("day_count"));
            if (days == null || days < threshold.minDays()) {
                continue;
            }
            Double rate = switch (type) {
                case TYPE_LOW_CHANGE, TYPE_HIGH_CHANGE -> toDouble(row.get("change_rate_pct"));
                case TYPE_TIME_CHANGE -> toDouble(row.get("time_change_rate_pct"));
                default -> null;
            };
            if (type.equals(TYPE_LOW_CHANGE)) {
                if (rate == null || rate <= 0 || rate >= threshold.lowRate()) {
                    continue;
                }
            }
            else if (type.equals(TYPE_HIGH_CHANGE)) {
                if (rate == null || rate <= threshold.highRate()) {
                    continue;
                }
            }
            else if (type.equals(TYPE_TIME_CHANGE)) {
                if (rate == null || rate <= threshold.timeRate()) {
                    continue;
                }
            }
            filtered.add(row);
        }
        return filtered;
    }

    private static Window resolveWindow(InsightQuery query, LocalDate bizDate)
    {
        LocalDate from = query.from();
        LocalDate to = query.to();
        if (from == null || to == null || from.isAfter(to)) {
            int days = Math.min(MAX_WINDOW_DAYS, Math.max(1, query.days()));
            to = bizDate;
            from = to.minusDays(days - 1L);
        }
        else {
            if (to.isAfter(bizDate)) {
                to = bizDate;
            }
            if (from.isAfter(to)) {
                from = to;
            }
            if (ChronoUnit.DAYS.between(from, to) >= MAX_WINDOW_DAYS) {
                from = to.minusDays(MAX_WINDOW_DAYS - 1L);
            }
        }
        int days = (int) ChronoUnit.DAYS.between(from, to) + 1;
        return new Window(from, to, days);
    }

    private static Filter buildFilter(InsightQuery query)
    {
        StringBuilder where = new StringBuilder("""
             and v.status <> 'X'
             and v.retired_at is null
             and coalesce(v.enabled, false) = true
            """);
        List<Object> params = new ArrayList<>();

        appendIn(where, params, "v.sid", query.sourceIds());
        appendIn(where, params, "v.target_id", query.targetIds());
        if (hasText(query.targetDb())) {
            where.append(" and v.target_db ilike ? escape '\\'");
            params.add("%" + escapeLike(query.targetDb().trim()) + "%");
        }
        appendIn(where, params, "coalesce(nullif(v.calendar, ''), 'NATURAL_DAY')", query.calendars());
        appendIn(where, params, "v.db_type", query.dbTypes());
        if (hasText(query.keyword())) {
            String pattern = "%" + escapeLike(query.keyword().trim()) + "%";
            where.append("""
                 and (v.source_db ilike ? escape '\\'
                   or v.source_table ilike ? escape '\\'
                   or v.target_db ilike ? escape '\\'
                   or v.target_table ilike ? escape '\\'
                   or v.name ilike ? escape '\\'
                   or v.id::text = ?)
                """);
            params.add(pattern);
            params.add(pattern);
            params.add(pattern);
            params.add(pattern);
            params.add(pattern);
            params.add(query.keyword().trim());
        }
        return new Filter(where.toString(), params);
    }

    private static void appendIn(StringBuilder where, List<Object> params, String column, List<?> values)
    {
        if (values == null || values.isEmpty()) {
            return;
        }
        where.append(" and ").append(column).append(" in (");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                where.append(",");
            }
            where.append("?");
            params.add(values.get(i));
        }
        where.append(")");
    }

    private static String escapeLike(String value)
    {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static boolean hasText(String value)
    {
        return value != null && !value.isBlank();
    }

    private static String toDateArrayLiteral(List<LocalDate> dates)
    {
        return dates.stream().map(LocalDate::toString).collect(Collectors.joining(",", "{", "}"));
    }

    private static LocalDate toLocalDate(Object value)
    {
        if (value instanceof java.sql.Date date) {
            return date.toLocalDate();
        }
        if (value instanceof LocalDate date) {
            return date;
        }
        if (value instanceof java.util.Date date) {
            return date.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        }
        if (value == null) {
            return null;
        }
        try {
            return LocalDate.parse(String.valueOf(value));
        }
        catch (RuntimeException ex) {
            return null;
        }
    }

    private static String toDateString(Object value)
    {
        LocalDate date = toLocalDate(value);
        return date == null ? null : date.toString();
    }

    private static Integer toInteger(Object value)
    {
        return value instanceof Number number ? number.intValue() : null;
    }

    private static Long toLong(Object value)
    {
        return value instanceof Number number ? number.longValue() : null;
    }

    private static Double toDouble(Object value)
    {
        return value instanceof Number number ? number.doubleValue() : null;
    }

    private static List<String> splitMissingDates(Object value)
    {
        if (value == null) {
            return List.of();
        }
        return Arrays.stream(String.valueOf(value).split("\\|"))
            .map(String::trim)
            .filter(item -> !item.isEmpty())
            .toList();
    }

    private record Thresholds(double lowRate, double highRate, double timeRate, int minDays)
    {
    }

    private record Window(LocalDate from, LocalDate to, int days)
    {
    }

    private record Filter(String where, List<Object> params)
    {
    }

    private static final class ItemBuilder
    {
        private final long tid;
        private final Set<String> types = new LinkedHashSet<>();
        private Integer sid;
        private String sourceName;
        private String sourceDb;
        private String sourceTable;
        private Integer targetId;
        private String targetType;
        private String targetName;
        private String targetDb;
        private String targetTable;
        private String writeMode;
        private String status;
        private LocalDate createdDate;
        private Integer staticDays;
        private String lastSuccessBizDate;
        private String startDate;
        private String endDate;
        private Integer dayCount;
        private Integer zeroDays;
        private Long minRecs;
        private Long maxRecs;
        private Double changeRatePct;
        private Integer minSecs;
        private Integer maxSecs;
        private Double timeChangeRatePct;
        private Integer expectedDays;
        private Integer actualDays;
        private Integer missingDays;
        private String firstMissingDate;
        private String lastMissingDate;
        private String lastCollectDate;
        private List<String> missingDates = List.of();
        private Integer reconcileFailDays;
        private String reconcileLastDate;
        private Long reconcileDiff;
        private String reconcileMessage;

        private ItemBuilder(long tid)
        {
            this.tid = tid;
        }

        private void fillCommon(Map<String, Object> row)
        {
            if (sid == null) {
                sid = toInteger(row.get("sid"));
            }
            if (sourceName == null) {
                sourceName = (String) row.get("source_name");
            }
            if (sourceDb == null) {
                sourceDb = (String) row.get("source_db");
            }
            if (sourceTable == null) {
                sourceTable = (String) row.get("source_table");
            }
            if (targetId == null) {
                targetId = toInteger(row.get("target_id"));
            }
            if (targetType == null) {
                targetType = (String) row.get("target_type");
            }
            if (targetName == null) {
                targetName = (String) row.get("target_name");
            }
            if (targetDb == null) {
                targetDb = (String) row.get("target_db");
            }
            if (targetTable == null) {
                targetTable = (String) row.get("target_table");
            }
            if (writeMode == null) {
                writeMode = (String) row.get("write_mode");
            }
            if (status == null) {
                status = (String) row.get("status");
            }
            if (createdDate == null) {
                createdDate = toLocalDate(row.get("created_date"));
            }
        }

        private void fillRows(Map<String, Object> row)
        {
            if (startDate == null) {
                startDate = toDateString(row.get("start_date"));
            }
            if (endDate == null) {
                endDate = toDateString(row.get("end_date"));
            }
            if (dayCount == null) {
                dayCount = toInteger(row.get("day_count"));
            }
            if (minRecs == null) {
                minRecs = toLong(row.get("min_recs"));
            }
            if (maxRecs == null) {
                maxRecs = toLong(row.get("max_recs"));
            }
        }

        private void fillMissing(Map<String, Object> row)
        {
            if (expectedDays == null) {
                expectedDays = toInteger(row.get("expected_days"));
            }
            if (actualDays == null) {
                actualDays = toInteger(row.get("actual_days"));
            }
            if (missingDays == null) {
                missingDays = toInteger(row.get("missing_days"));
            }
            if (firstMissingDate == null) {
                firstMissingDate = toDateString(row.get("first_missing_date"));
            }
            if (lastMissingDate == null) {
                lastMissingDate = toDateString(row.get("last_missing_date"));
            }
            if (lastCollectDate == null) {
                lastCollectDate = toDateString(row.get("last_collect_date"));
            }
            if (missingDates.isEmpty()) {
                missingDates = splitMissingDates(row.get("missing_dates"));
            }
        }

        private void fillReconcile(Map<String, Object> row)
        {
            if (reconcileFailDays == null) {
                reconcileFailDays = toInteger(row.get("fail_days"));
            }
            if (reconcileLastDate == null) {
                reconcileLastDate = toDateString(row.get("last_fail_date"));
            }
            if (reconcileDiff == null) {
                reconcileDiff = toLong(row.get("max_diff"));
            }
            if (reconcileMessage == null) {
                reconcileMessage = (String) row.get("last_message");
            }
        }
    }
}
