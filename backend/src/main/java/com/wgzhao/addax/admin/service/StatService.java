package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.model.EtlStatistic;
import com.wgzhao.addax.admin.repository.EtlStatisticRepo;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    // 获取指定表 ID 的最后一次采集时间
    public LocalDate getLastEtlDateByTid(long tid)
    {
        return etlStatisticRepo.findTop1ByTidOrderByBizDateDesc(tid).map(EtlStatistic::getBizDate).orElse(null);
    }
}
