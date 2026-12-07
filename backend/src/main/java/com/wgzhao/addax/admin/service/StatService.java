package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.model.EtlStatistic;
import com.wgzhao.addax.admin.repository.EtlStatisticRepo;
import com.wgzhao.addax.admin.repository.EtlTableRepo;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.AllArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;


@Service
@AllArgsConstructor
public class StatService
{

    private final JdbcTemplate jdbcTemplate;
    private final EtlStatisticRepo etlStatisticRepo;
    private final SystemConfigService configService;
    private final EtlTableRepo etlTableRepo;
    private final CalendarService calendarService;

    // Keeps the merged, per-calendar result sets in the order the single-query version used to return:
    // worst offenders first, then the most recent miss, then a stable tie-breaker for the UI.
    private static final Comparator<Map<String, Object>> MISSING_ORDER =
        Comparator.comparingLong((Map<String, Object> row) -> ((Number) row.get("missing_days")).longValue())
            .reversed()
            .thenComparing(row -> String.valueOf(row.get("last_missing_date")), Comparator.reverseOrder())
            .thenComparing(row -> String.valueOf(row.get("source_db")))
            .thenComparing(row -> String.valueOf(row.get("source_table")));

    // 最近一次采集的总数据量，单位 GB
    public Double statTotalData()
    {
        LocalDate bizDate = configService.getBizDateAsDate();
        String sql = """
            select
            round(coalesce(sum(total_bytes)/1024/1024/1024,0),2) as total_gb
            from etl_statistic
            where biz_date = ?
            """;
        return jdbcTemplate.queryForObject(sql, Double.class, bizDate);
    }

    /**
     * PostgreSQL JDBC returns date columns as java.sql.Date, which Jackson renders as a UTC
     * instant (business date 2026-11-04 becomes 2026-11-03T16:00:00.000Z on a UTC+8 host).
     * A business date carries no time of day and no timezone, so flatten it to yyyy-MM-dd
     * before the row leaves the API; the UI and CSV export then show the date as stored.
     */
    private static List<Map<String, Object>> flattenDateColumns(List<Map<String, Object>> rows)
    {
        for (Map<String, Object> row : rows) {
            row.replaceAll((key, value) -> {
                if (value instanceof java.sql.Date date) {
                    return date.toLocalDate().toString();
                }
                return value instanceof LocalDate localDate ? localDate.toString() : value;
            });
        }
        return rows;
    }

    // 最近 12个月的采集累计数据量，单位为 GiB
    public List<Map<String, Object>> statLast12MonthsData()
    {
        String sql = """
        with months as (
            select date_trunc('month', current_date) - interval '11 months'
                   + (interval '1 month' * gs) as month_start
            from generate_series(0, 11) as gs
        ),
        monthly as (
            select
            date_trunc('month', biz_date) as month_start,
            sum(total_bytes) / 1024 / 1024 / 1024 as month_gb
            from etl_statistic
            where biz_date >= date_trunc('month', current_date) - interval '11 months'
            group by month_start
        ),
        joined as (
            select m.month_start,
                   coalesce(n.month_gb, 0) as month_gb
            from months m
            left join monthly n on n.month_start = m.month_start
        )
        select
        to_char(month_start, 'YYYY-MM') as month,
        round(sum(month_gb) over (
            order by month_start
            rows between unbounded preceding and current row
        ), 2) as total_gb
        from joined
        order by month_start
        """;
        return jdbcTemplate.queryForList(sql);
    }

    // 按照采集来源统计最近 5 天的耗时，用来形成柱状图表
    public List<Map<String, Object>> statLast5DaysTimeBySource()
    {
        return etlStatisticRepo.findLast5DaysTakeTimes();
    }

    // 最近采集的完成率
    public List<Map<String, Object>> statLastAccompliRatio()
    {
        String sql = """
            SELECT
                t.sid,
                name AS source_name,
                COUNT(*) AS total,
                SUM(CASE WHEN t.status = 'Y' THEN 1 ELSE 0 END) AS done,
                SUM(CASE WHEN t.status = 'E' THEN 1 ELSE 0 END) AS failed,
                SUM(CASE WHEN t.status IN ('R', 'W', 'U') THEN 1 ELSE 0 END) AS running,
                SUM(CASE WHEN t.status = 'N' THEN 1 ELSE 0 END) AS pending,
                round(SUM(CASE WHEN t.status = 'Y' THEN 1 ELSE 0 END) * 100.0 / COUNT(*), 2) AS pct
            FROM vw_etl_table_with_source t
            WHERE t.status <> 'X' and t.enabled = true and t.retired_at is null
            GROUP BY t.sid, t.name
            having count(*) > 0
            ORDER BY SUM(CASE WHEN t.status = 'Y' THEN 1 ELSE 0 END) * 1.0 / COUNT(*) ASC
            """;
        return jdbcTemplate.queryForList(sql);
    }

    public boolean saveOrUpdate(EtlStatistic statistic)
    {
        etlStatisticRepo.findByTidAndBizDate(statistic.getTid(), statistic.getBizDate())
            .ifPresentOrElse(existingStat -> {
                // 如果存在，则更新现有记录
                statistic.setId(existingStat.getId());
                etlStatisticRepo.save(statistic);
            }, () -> {
                // 如果不存在，则插入新记录
                etlStatisticRepo.save(statistic);
            });
        return true;
    }

    // 根据采集表 ID 获取最近 15 条采集日志
    public List<EtlStatistic> getLast15Records(long tid)
    {
        return etlStatisticRepo.findTop15ByTidOrderByBizDateDesc(tid);
    }

    /**
     * 已数据源为单位，统计最近两天的采集完成情况
     *
     * @return List
     */
    public List<Map<String, Object>> getLast2DaysCompleteList()
    {
        String sql = """
            with total_info as (
                select
                s.sid,
                max(source_start_at) as start_at,
                count(*) as total_cnt,
                sum(case when status = 'Y' then 1 else 0 end) as succ_cnt,
                sum(case when status = 'R' then 1 else 0 end) as run_cnt,
                sum(case when status = 'E' then 1 else 0 end ) as fail_cnt,
                sum(case when status = 'N' then 1 else 0 end ) as no_run_cnt,
                sum(case when status = 'U' then 1 else 0 end ) as no_create_table_cnt
                from
                vw_etl_table_with_source s
                where s.enabled = true and s.status <> 'X' and s.retired_at is null
                group by s.sid
            ),
            last2_info as (
                select sid, name,
                       max(t.y_begin_at)   as y_begin_at,
                        max(t.y_finish_at)  as y_finish_at,
                        max(t.y_take_secs)   as y_take_secs,
                        max(t.t_begin_at)   as t_begin_at,
                        max(t.t_finish_at)  as t_finish_at,
                        max(t.t_take_secs)   as t_take_secs
                    from (select sid,
                                 name,
                                 min(e.start_at)                                     as y_begin_at,
                                 null                                                as t_begin_at,
                                 max(e.end_at)                                       as y_finish_at,
                                 null                                                as t_finish_at,
                                 extract(epoch from max(e.end_at) - min(e.start_at)) as y_take_secs,
                                 null                                                as t_take_secs
                          from etl_statistic e
                                   left join vw_etl_table_with_source s
                                             on e.tid = s.id
                          where biz_date = ?
                            and s.enabled = true
                            and s.status <> 'X'
                            and s.retired_at is null
                          group by s.sid, s.name, biz_date
                          union all
                          select sid,
                                 name,
                                 null                                                as y_begin_at,
                                 min(e.start_at)                                     as t_begin_at,
                                 null                                                as y_finish_at,
                                 max(e.end_at)                                       as t_finish_at,
                                 null                                                as y_take_secs,
                                 extract(epoch from max(e.end_at) - min(e.start_at)) as t_take_secs
                          from etl_statistic e
                                   left join vw_etl_table_with_source s
                                             on e.tid = s.id
                          where biz_date = ?
                            and s.enabled = true
                            and s.status <> 'X'
                            and s.retired_at is null
                          group by s.sid, s.name, biz_date) t
                    group by t.sid, t.name
            )
            select a.sid,
            b.name as sys_name,
            a.start_at,
            a.total_cnt, a.succ_cnt, a.run_cnt, a.fail_cnt, a.no_run_cnt, a.no_create_table_cnt,
            to_char(b.y_begin_at, 'YYYY-mm-dd HH24:MI:SS') as y_begin_at,
            to_char(b.y_finish_at, 'YYYY-mm-dd HH24:MI:SS') as y_finish_at,
            b.y_take_secs,
            to_char(b.t_begin_at, 'YYYY-mm-dd HH24:MI:SS') as t_begin_at,
            to_char(b.t_finish_at, 'YYYY-mm-dd HH24:MI:SS') as t_finish_at,
            b.t_take_secs
            from total_info a
            join last2_info b
            on a.sid = b.sid
            order by a.start_at
            """;
        return jdbcTemplate.queryForList(sql, configService.getBizDateAsDate().plusDays(-1),
            configService.getBizDateAsDate());
    }

    /**
     * Per-source batch duration for the latest business date, plus what the UI needs to compare it
     * with the previous batch.
     *
     * <p>The duration is wall-clock: from the first table's start to the last table's end within one
     * business date, not the sum of {@code take_secs}. That is what an operator experiences as
     * "when did this source finish". A batch that is still collecting is returned too, but flagged
     * {@code in_progress} and left without a delta so a partial span is never compared with a
     * complete one; it also stays out of the trend.</p>
     */
    public List<Map<String, Object>> statSourceLatestDurations(int history)
    {
        int rowWindow = Math.max(history, 1) + 1;
        // Ranking by biz_date over the whole history scans every statistic row ever written. A
        // source's "latest durations" is a recent-operations view, so bound the scan relative to the
        // newest available day. The margin keeps enough days for the largest requested history plus
        // weekends/holidays; a source idle longer than the window is no longer "recent" and is
        // reported by the missing-collection insight instead.
        int lookbackDays = Math.max(30, rowWindow * 3);
        String sql = """
            with source_meta as (
                select v.sid,
                       min(v.name) as source_name,
                       count(*) as total_tables,
                       coalesce(bool_or(v.status = 'R'), false) as running
                from vw_etl_table_with_source v
                where v.enabled = true
                  and v.status <> 'X'
                  and v.retired_at is null
                  and v.sid is not null
                group by v.sid
            ),
            batches as (
                select v.sid,
                       e.biz_date,
                       min(e.start_at) as begin_at,
                       max(e.end_at) as finish_at,
                       extract(epoch from max(e.end_at) - min(e.start_at))::bigint as take_secs,
                       count(*) as table_count
                from etl_statistic e
                join vw_etl_table_with_source v on v.id = e.tid
                where v.enabled = true
                  and v.status <> 'X'
                  and v.retired_at is null
                  and v.sid is not null
                  and e.start_at is not null
                  and e.end_at is not null
                  and e.biz_date >= coalesce(
                        (select max(biz_date) from etl_statistic), current_date)
                      - (cast(? as int) * interval '1 day')
                group by v.sid, e.biz_date
            ),
            ranked as (
                select b.*,
                       row_number() over (partition by b.sid order by b.biz_date desc) as rn
                from batches b
            )
            select m.sid,
                   m.source_name,
                   m.total_tables,
                   m.running,
                   to_char(r.biz_date, 'YYYY-MM-DD') as biz_date,
                   to_char(r.begin_at, 'YYYY-MM-DD HH24:MI:SS') as begin_at,
                   to_char(r.finish_at, 'YYYY-MM-DD HH24:MI:SS') as finish_at,
                   r.take_secs,
                   r.table_count,
                   r.rn
            from source_meta m
            left join ranked r on r.sid = m.sid and r.rn <= ?
            order by m.sid, r.biz_date
            """;
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, lookbackDays, rowWindow);
        String today = LocalDate.now().toString();

        Map<Integer, Map<String, Object>> result = new LinkedHashMap<>();
        Map<Integer, List<Map<String, Object>>> batches = new HashMap<>();
        for (Map<String, Object> row : rows) {
            Object rawSid = row.get("sid");
            if (rawSid == null) {
                continue;
            }
            int sid = ((Number) rawSid).intValue();
            result.computeIfAbsent(sid, key -> {
                Map<String, Object> init = new LinkedHashMap<>();
                init.put("sid", sid);
                init.put("source_name", row.get("source_name"));
                init.put("total_tables", row.get("total_tables"));
                init.put("running", Boolean.TRUE.equals(row.get("running")));
                init.put("biz_date", null);
                init.put("begin_at", null);
                init.put("finish_at", null);
                init.put("take_secs", null);
                init.put("table_count", null);
                init.put("in_progress", false);
                init.put("prev_biz_date", null);
                init.put("prev_take_secs", null);
                init.put("delta_pct", null);
                init.put("trend_secs", List.of());
                return init;
            });
            if (row.get("biz_date") != null) {
                batches.computeIfAbsent(sid, key -> new ArrayList<>()).add(row);
            }
        }

        for (Map.Entry<Integer, Map<String, Object>> item : result.entrySet()) {
            List<Map<String, Object>> list = batches.get(item.getKey());
            if (list == null || list.isEmpty()) {
                continue;
            }
            Map<String, Object> entry = item.getValue();
            Map<String, Object> latest = list.get(list.size() - 1);
            // Why: the batch date comes from the source's calendar and can lag the wall clock
            // (trade-day dictionary, pre-cutover hours), so match on the run being active and
            // having started or finished today instead of comparing with the global biz date.
            boolean ranToday = String.valueOf(latest.get("begin_at")).startsWith(today)
                || String.valueOf(latest.get("finish_at")).startsWith(today);
            boolean inProgress = Boolean.TRUE.equals(entry.get("running")) && ranToday;
            entry.put("biz_date", latest.get("biz_date"));
            entry.put("begin_at", latest.get("begin_at"));
            entry.put("finish_at", latest.get("finish_at"));
            entry.put("take_secs", latest.get("take_secs"));
            entry.put("table_count", latest.get("table_count"));
            entry.put("in_progress", inProgress);

            Map<String, Object> prev = list.size() >= 2 ? list.get(list.size() - 2) : null;
            if (prev != null) {
                entry.put("prev_biz_date", prev.get("biz_date"));
                entry.put("prev_take_secs", prev.get("take_secs"));
            }
            // Why: comparing a half-finished batch with a complete one reports a huge false
            // improvement, so the delta waits until the batch is done.
            if (!inProgress && prev != null) {
                long take = toSeconds(latest.get("take_secs"));
                long prevTake = toSeconds(prev.get("take_secs"));
                if (prevTake > 0) {
                    entry.put("delta_pct", Math.round((take - prevTake) * 1000.0 / prevTake) / 10.0);
                }
            }

            List<Long> trend = new ArrayList<>();
            int to = inProgress ? list.size() - 1 : list.size();
            for (int i = Math.max(0, to - history); i < to; i++) {
                trend.add(toSeconds(list.get(i).get("take_secs")));
            }
            entry.put("trend_secs", trend);
        }
        return new ArrayList<>(result.values());
    }

    private static long toSeconds(Object value)
    {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    public Double statAllTotalData()
    {
        String sql = """
            select
               round(sum(total_bytes)/1024/1024/1024,2) as total_gb
            from etl_statistic
            """;
        return jdbcTemplate.queryForObject(sql, Double.class);
    }

    public long statTotalCollectDays()
    {
        // Count distinct biz_date records as the number of days data collection has been running
        String sql = """
            select count(distinct biz_date)
            from etl_statistic
            """;
        Long days = jdbcTemplate.queryForObject(sql, Long.class);
        return days == null ? 0L : days;
    }

    public long statTotalCollectTimeSecs()
    {
        LocalDate bizDate = configService.getBizDateAsDate();
        String sql = """
            select coalesce(sum(take_secs), 0)
            from etl_statistic
            where biz_date = ?
            """;
        Long secs = jdbcTemplate.queryForObject(sql, Long.class, bizDate);
        return secs == null ? 0L : secs;
    }

    /**
     * 一次查询聚合 etl_statistic 的四个统计指标：昨日数据量、累计数据量、最近采集总耗时、累计采集天数
     *
     * @return Map 聚合结果
     */
    public Map<String, Object> statEtlSummary()
    {
        LocalDate bizDate = configService.getBizDateAsDate();
        String sql = """
            select
                coalesce(sum(total_bytes) filter (where biz_date = ?), 0) as "lastDataBytes",
                coalesce(sum(total_bytes), 0) as "totalDataBytes",
                coalesce(sum(take_secs) filter (where biz_date = ?), 0) as "totalTimeSecs",
                count(distinct biz_date) as "totalDays"
            from etl_statistic
            """;
        return jdbcTemplate.queryForMap(sql, bizDate, bizDate);
    }

    public List<Map<String, Object>> statLast5DaysDataBySource()
    {
        return etlStatisticRepo.findLast5DaysDataMB();
    }

    // 近 N 天内，数据量无变化的表（基于每日最新记录）
    public List<Map<String, Object>> getNoTableRowsChangeListInDays(int days)
    {
        int offset = Math.max(days - 1, 0);
        String sql = """
            WITH daily AS (
              SELECT DISTINCT ON (tid, biz_date)
                tid,
                biz_date,
                total_recs,
                take_secs
              FROM etl_statistic
              WHERE biz_date >= current_date - ?
              ORDER BY tid, biz_date DESC, start_at DESC, id DESC
            ),
            agg AS (
              SELECT
                tid,
                min(biz_date) as start_date,
                max(biz_date) as end_date,
                count(*) as day_count,
                min(total_recs) as min_recs,
                max(total_recs) as max_recs
              FROM daily
              GROUP BY tid
            )
            SELECT a.tid,
                   t.source_db,
                   t.source_table,
                   t.target_db,
                   t.target_table,
                   a.start_date,
                   a.end_date,
                   a.day_count,
                   a.min_recs as total_recs
            FROM agg a
            JOIN etl_table t
              ON a.tid = t.id
            WHERE t.status <> 'X'
              AND t.retired_at is null
              AND a.day_count >= 2
              AND a.max_recs = a.min_recs
            ORDER BY a.max_recs DESC
            """;
        return flattenDateColumns(jdbcTemplate.queryForList(sql, offset));
    }

    // 近 N 天内，数据变化率小于指定阈值的表（基于每日最新记录）
    public List<Map<String, Object>> getLowTableRowsChangeRateList(int days, double thresholdPct)
    {
        int offset = Math.max(days - 1, 0);
        String sql = """
            WITH daily AS (
              SELECT DISTINCT ON (tid, biz_date)
                tid,
                biz_date,
                total_recs
              FROM etl_statistic
              WHERE biz_date >= current_date - ?
              ORDER BY tid, biz_date DESC, start_at DESC, id DESC
            ),
            agg AS (
              SELECT
                tid,
                min(biz_date) as start_date,
                max(biz_date) as end_date,
                count(*) as day_count,
                min(total_recs) as min_recs,
                max(total_recs) as max_recs
              FROM daily
              GROUP BY tid
            )
            SELECT a.tid,
                   t.source_db,
                   t.source_table,
                   t.target_db,
                   t.target_table,
                   a.start_date,
                   a.end_date,
                   a.day_count,
                   a.min_recs,
                   a.max_recs,
                   round(abs(a.max_recs - a.min_recs) * 100.0 / nullif(a.min_recs, 0), 2) as change_rate_pct
            FROM agg a
            JOIN etl_table t
              ON a.tid = t.id
            WHERE t.status <> 'X'
              AND t.retired_at is null
              AND a.day_count >= 2
              AND a.min_recs > 0
              AND round(abs(a.max_recs - a.min_recs) * 100.0 / nullif(a.min_recs, 0), 2) > 0
              AND round(abs(a.max_recs - a.min_recs) * 100.0 / nullif(a.min_recs, 0), 2) < ?
            ORDER BY change_rate_pct ASC, a.max_recs DESC
            """;
        return flattenDateColumns(jdbcTemplate.queryForList(sql, offset, thresholdPct));
    }

    // 近 N 天内，数据变化率超过指定阈值的表（基于每日最新记录）
    public List<Map<String, Object>> getHighTableRowsChangeRateList(int days, double thresholdPct)
    {
        int offset = Math.max(days - 1, 0);
        String sql = """
            WITH daily AS (
              SELECT DISTINCT ON (tid, biz_date)
                tid,
                biz_date,
                total_recs
              FROM etl_statistic
              WHERE biz_date >= current_date - ?
              ORDER BY tid, biz_date DESC, start_at DESC, id DESC
            ),
            agg AS (
              SELECT
                tid,
                min(biz_date) as start_date,
                max(biz_date) as end_date,
                count(*) as day_count,
                min(total_recs) as min_recs,
                max(total_recs) as max_recs
              FROM daily
              GROUP BY tid
            )
            SELECT a.tid,
                   t.source_db,
                   t.source_table,
                   t.target_db,
                   t.target_table,
                   a.start_date,
                   a.end_date,
                   a.day_count,
                   a.min_recs,
                   a.max_recs,
                   round(abs(a.max_recs - a.min_recs) * 100.0 / nullif(a.min_recs, 0), 2) as change_rate_pct
            FROM agg a
            JOIN etl_table t
              ON a.tid = t.id
            WHERE t.status <> 'X'
              AND t.retired_at is null
              AND a.day_count >= 2
              AND a.min_recs > 0
              AND round(abs(a.max_recs - a.min_recs) * 100.0 / nullif(a.min_recs, 0), 2) > ?
            ORDER BY change_rate_pct DESC, a.max_recs DESC
            """;
        return flattenDateColumns(jdbcTemplate.queryForList(sql, offset, thresholdPct));
    }

    // 近 N 天内，采集耗时变动率超过指定阈值的表（基于每日最新记录）
    public List<Map<String, Object>> getHighTableTimeChangeRateList(int days, double thresholdPct)
    {
        int offset = Math.max(days - 1, 0);
        String sql = """
            WITH daily AS (
              SELECT DISTINCT ON (tid, biz_date)
                tid,
                biz_date,
                take_secs
              FROM etl_statistic
              WHERE biz_date >= current_date - ?
              ORDER BY tid, biz_date DESC, start_at DESC, id DESC
            ),
            agg AS (
              SELECT
                tid,
                min(biz_date) as start_date,
                max(biz_date) as end_date,
                count(*) as day_count,
                min(take_secs) as min_secs,
                max(take_secs) as max_secs
              FROM daily
              GROUP BY tid
            )
            SELECT a.tid,
                   t.source_db,
                   t.source_table,
                   t.target_db,
                   t.target_table,
                   a.start_date,
                   a.end_date,
                   a.day_count,
                   a.min_secs,
                   a.max_secs,
                   round(abs(a.max_secs - a.min_secs) * 100.0 / nullif(a.min_secs, 0), 2) as change_rate_pct
            FROM agg a
            JOIN etl_table t
              ON a.tid = t.id
            WHERE t.status <> 'X'
              AND t.retired_at is null
              AND a.day_count >= 2
              AND a.min_secs > 0
              AND round(abs(a.max_secs - a.min_secs) * 100.0 / nullif(a.min_secs, 0), 2) > ?
            ORDER BY change_rate_pct DESC, a.max_secs DESC
            """;
        return flattenDateColumns(jdbcTemplate.queryForList(sql, offset, thresholdPct));
    }

    /**
     * 近 N 天内缺失采集记录的有效表。
     *
     * 期望日期必须按每张表所属的采集日历推导：工作日/交易日表在周末和节假日本来就不该有采集记录，
     * 按自然日判定会把每个休息日报成缺失，真正的漏采反而被淹没。日历分组最多三种，所以按日历分别
     * 查询再合并排序，比在 SQL 里重复一遍“日历名到字典编号”的映射更不容易走样。
     */
    public List<Map<String, Object>> getMissingCollectTablesInDays(int days)
    {
        int offset = Math.max(days - 1, 0);
        LocalDate bizDate = configService.getBizDateAsDate();
        LocalDate windowStart = bizDate.minusDays(offset);

        List<Map<String, Object>> rows = new ArrayList<>();
        for (String calendar : etlTableRepo.findCalendarsInUse()) {
            List<LocalDate> expected = calendarService.businessDatesInWindow(calendar, windowStart, bizDate);
            if (expected.isEmpty()) {
                continue;
            }
            rows.addAll(findMissingCollectTables(calendar, expected, windowStart, bizDate));
        }
        rows.sort(MISSING_ORDER);
        return flattenDateColumns(rows);
    }

    private List<Map<String, Object>> findMissingCollectTables(String calendar, List<LocalDate> expectedDates,
        LocalDate windowStart, LocalDate windowEnd)
    {
        String sql = """
            WITH date_span AS (
              SELECT unnest(?::date[]) AS biz_date
            ),
            valid_tables AS (
              SELECT
                id AS tid,
                source_db,
                source_table,
                target_db,
                target_table,
                COALESCE(created_at::date, ?::date) AS created_date
              FROM vw_etl_table_with_source
              WHERE status <> 'X'
                AND COALESCE(enabled, false) = true
                AND retired_at IS NULL
                AND COALESCE(NULLIF(calendar, ''), 'NATURAL_DAY') = ?
            ),
            daily AS (
              SELECT tid, biz_date
              FROM etl_statistic
              WHERE biz_date >= ?::date
                AND biz_date <= ?::date
            ),
            expected AS (
              SELECT t.tid, COUNT(*) AS expected_days
              FROM valid_tables t
              JOIN date_span d
                ON d.biz_date >= t.created_date
              GROUP BY t.tid
            ),
            missing AS (
              SELECT
                t.tid,
                t.source_db,
                t.source_table,
                t.target_db,
                t.target_table,
                t.created_date,
                d.biz_date
              FROM valid_tables t
              CROSS JOIN date_span d
              LEFT JOIN daily s
                ON s.tid = t.tid
               AND s.biz_date = d.biz_date
              WHERE s.tid IS NULL
                AND d.biz_date >= t.created_date
            ),
            missing_agg AS (
              SELECT
                m.tid,
                m.source_db,
                m.source_table,
                m.target_db,
                m.target_table,
                m.created_date,
                COUNT(*) AS missing_days,
                MIN(m.biz_date) AS first_missing_date,
                MAX(m.biz_date) AS last_missing_date,
                string_agg(to_char(m.biz_date, 'YYYY-MM-DD'), ' | ' ORDER BY m.biz_date) AS missing_dates
              FROM missing m
              GROUP BY m.tid, m.source_db, m.source_table, m.target_db, m.target_table, m.created_date
            ),
            actual AS (
              SELECT
                tid,
                COUNT(*) AS actual_days,
                MAX(biz_date) AS last_collect_date
              FROM daily
              GROUP BY tid
            )
            SELECT
              m.tid,
              m.source_db,
              m.source_table,
              m.target_db,
              m.target_table,
              COALESCE(e.expected_days, 0) AS expected_days,
              COALESCE(a.actual_days, 0) AS actual_days,
              m.missing_days,
              m.first_missing_date,
              m.last_missing_date,
              m.missing_dates,
              a.last_collect_date
            FROM missing_agg m
            LEFT JOIN actual a
              ON m.tid = a.tid
            LEFT JOIN expected e
              ON m.tid = e.tid
            ORDER BY m.missing_days DESC, m.last_missing_date DESC, m.source_db, m.source_table
            """;
        return jdbcTemplate.queryForList(sql,
            toDateArrayLiteral(expectedDates),
            windowStart,
            calendar,
            windowStart, windowEnd);
    }

    private static String toDateArrayLiteral(List<LocalDate> dates)
    {
        return dates.stream().map(LocalDate::toString).collect(Collectors.joining(",", "{", "}"));
    }

    // 获取指定表 ID 的最后一次采集时间
    public LocalDate getLastEtlDateByTid(long tid)
    {
        return etlStatisticRepo.findTop1ByTidOrderByBizDateDesc(tid).map(EtlStatistic::getBizDate).orElse(null);
    }
}
