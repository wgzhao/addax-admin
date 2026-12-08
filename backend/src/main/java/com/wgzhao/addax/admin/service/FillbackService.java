package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.common.JourKind;
import com.wgzhao.addax.admin.dto.FillbackCollectedDto;
import com.wgzhao.addax.admin.dto.FillbackHistoryDto;
import com.wgzhao.addax.admin.dto.FillbackProgressDto;
import com.wgzhao.addax.admin.dto.FillbackResultDto;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.model.EtlJour;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.model.VwEtlTableWithSource;
import com.wgzhao.addax.admin.service.source.SourceAdapterRegistry;
import com.wgzhao.addax.admin.service.target.TargetAdapterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Handles historical data fillback (补数): request validation, queueing per (table, date),
 * duplicate-date checks, submission history, and batch progress tracking.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class FillbackService
{
    private static final int FILLBACK_MAX_TASKS = 20;
    /** Fallback reader for fillback journal rows written before the structured context existed. */
    private static final Pattern FILLBACK_JOUR_CMD = Pattern.compile(
        "^fillback batch=([0-9a-fA-F-]{36}) (\\d{4}-\\d{2}-\\d{2}) ~ (\\d{4}-\\d{2}-\\d{2})"
            + " dates=(\\d+) by (.*), enqueued=(\\d+)$");

    private final TaskQueueManager queueManager;
    private final TableService tableService;
    private final JdbcTemplate jdbcTemplate;
    private final EtlJourService jourService;
    private final SystemConfigService configService;
    private final ObjectMapper objectMapper;
    private final EtlJobQueueService jobQueueService;
    private final TargetAdapterRegistry targetAdapterRegistry;
    private final SourceAdapterRegistry sourceAdapterRegistry;

    /**
     * Submit fillback (补数) tasks for the given tables and dates.
     * Each (table, date) pair is enqueued as a separate task with the fillback date
     * as its biz_date. Tables without a date dimension (no Hive partition column and no
     * RDBMS business date column) are skipped with a risk log entry.
     * Total task count (tables × dates) must not exceed {@value #FILLBACK_MAX_TASKS}.
     *
     * <p>{@code dates} is the detail page's calendar selection and takes precedence over the
     * start/end range; the range form is kept for the list page and older clients.
     *
     * @param tids      table IDs to fillback
     * @param startDate fillback start date (inclusive), used when {@code dates} is absent
     * @param endDate   fillback end date (inclusive), used when {@code dates} is absent
     * @param dates     explicit target dates
     * @param username  requesting user
     * @return fillback result with batch id and enqueue details
     */
    public FillbackResultDto fillback(List<Long> tids, LocalDate startDate, LocalDate endDate,
        List<LocalDate> dates, String username)
    {
        if (tids == null || tids.isEmpty()) {
            throw new ApiException(400, "补数表列表不能为空");
        }
        List<LocalDate> targetDates = resolveFillbackDates(startDate, endDate, dates);
        if (targetDates.isEmpty()) {
            throw new ApiException(400, "补数日期不能为空");
        }

        // Fillback is for history: today's period belongs to the normal scheduler, and dates
        // beyond the current business date have no data to re-collect.
        LocalDate maxDate = configService.getBizDateAsDate();
        for (LocalDate date : targetDates) {
            if (date.isAfter(maxDate)) {
                throw new ApiException(400,
                    "补数日期 " + date + " 晚于当前业务日期 " + maxDate);
            }
        }

        long totalTasks = (long) tids.size() * targetDates.size();
        if (totalTasks > FILLBACK_MAX_TASKS) {
            throw new ApiException(400,
                String.format("补数任务总数(%d)超过上限(%d)：表数=%d, 天数=%d",
                    totalTasks, FILLBACK_MAX_TASKS, tids.size(), targetDates.size()));
        }

        if (queueManager.isRefreshing()) {
            throw new ApiException(409, "正在刷新表结构，暂时无法提交补数任务");
        }

        String batchId = UUID.randomUUID().toString();
        Instant submittedAt = Instant.now();
        LocalDate rangeStart = targetDates.getFirst();
        LocalDate rangeEnd = targetDates.getLast();
        DateTimeFormatter dateFmt = DateTimeFormatter.ISO_LOCAL_DATE;

        int totalEnqueued = 0;
        int skipped = 0;
        List<FillbackResultDto.Detail> details = new ArrayList<>();

        for (Long tid : tids) {
            EtlTable table = tableService.getTable(tid);
            if (table == null) {
                details.add(new FillbackResultDto.Detail(tid, "(unknown)", List.of(), 0, true, "表不存在"));
                continue;
            }
            if (table.getRetiredAt() != null) {
                details.add(new FillbackResultDto.Detail(tid, "(retired)", List.of(), 0, true, "采集表已退役"));
                continue;
            }

            VwEtlTableWithSource tableView = tableService.getTableView(tid);
            if (tableView == null) {
                details.add(new FillbackResultDto.Detail(tid, "(unknown)", List.of(), 0, true, "表视图不存在"));
                continue;
            }

            String tableLabel = tableView.getTargetDb() + "." + tableView.getTargetTable();

            // A water-mark filter cannot attribute rows to a day: the reader predicate is only
            // "col > position", with no upper bound, so filling back an older date pours everything
            // collected since that date (through today) into that date's partition, and every later
            // date then reads nothing. The gap is not lost - the next scheduled run writes it into
            // the current partition - but per-day history needs a filter with a date column.
            if (sourceAdapterRegistry.resolve(tableView).isIncrementalFilter(tableView.getFilter())) {
                String reason = "该表使用增量水位过滤（" + tableView.getFilter().trim()
                    + "），补采无法按天归属数据：补采某天会把那天至今天的全部数据写入该天分区，"
                    + "之后的日期将采不到数据。断档数据不会丢失，下一次正常调度会把新增数据写入当天分区；"
                    + "若业务必须按天回溯，请先把过滤条件改为含日期列的条件再补采";
                log.warn("Fillback rejected: tid={} ({}), reason=watermark incremental filter ({})",
                    tid, tableLabel, tableView.getFilter().trim());
                details.add(new FillbackResultDto.Detail(tid, tableLabel, List.of(), 0, true, reason));
                skipped += targetDates.size();
                continue;
            }

            // Tables without a date dimension cannot be fillbacked: multiple dates would overwrite each
            // other. Ask the target adapter instead of reading Hive columns directly, so an RDBMS target
            // is judged by its own business date column rather than by a leftover partition attribute.
            if (!targetAdapterRegistry.resolve(tableView).hasDateDimension(tableView)) {
                String reason = "该表没有可用的日期维度（HDFS 分区字段或 RDBMS 快照业务日期列），不支持补数";
                log.warn("Fillback rejected: tid={} ({}), reason=no date dimension on target", tid, tableLabel);
                details.add(new FillbackResultDto.Detail(tid, tableLabel, List.of(), 0, true, reason));
                skipped += targetDates.size();
                continue;
            }

            List<String> enqueuedDates = new ArrayList<>();
            int enqueuedForTable = 0;
            for (LocalDate date : targetDates) {
                String payload = buildFillbackPayload(username, date, batchId, targetDates, submittedAt);
                if (queueManager.addFillbackTaskToQueue(table, date, payload)) {
                    enqueuedForTable++;
                    totalEnqueued++;
                    enqueuedDates.add(date.format(dateFmt));
                }
                else {
                    skipped++;
                }
            }

            // Record audit journey. The structured context keeps the batch id and dates readable
            // after the queue rows (and with them the batch progress) are cleaned up.
            EtlJour jour = jourService.addFillbackJour(tid,
                String.format("fillback batch=%s %s ~ %s dates=%d by %s, enqueued=%d",
                    batchId, rangeStart.format(dateFmt), rangeEnd.format(dateFmt),
                    targetDates.size(), username, enqueuedForTable),
                batchId, username, targetDates, enqueuedForTable);
            jourService.successJour(jour);

            details.add(new FillbackResultDto.Detail(tid, tableLabel, enqueuedDates, enqueuedForTable, false, null));
        }

        log.info("Fillback completed: batch={}, totalEnqueued={}, skipped={}, tables={}, dates={}",
            batchId, totalEnqueued, skipped, tids.size(), targetDates.size());
        return new FillbackResultDto(batchId, submittedAt, totalEnqueued, skipped, details);
    }

    /**
     * Report which of {@code dates} already have a successful run recorded for the table.
     *
     * <p>Fillback deduplicates only against pending/running rows, so submitting a date that already
     * finished enqueues another run. That is intentional (re-collecting is the repair path), but the
     * caller must see it coming: an {@code overwrite} target rewrites the partition/snapshot, an
     * {@code append} target duplicates rows. The UI uses this answer to mark the dates and to ask
     * for an explicit confirmation before re-running them.
     *
     * @param tid   table ID
     * @param dates comma-separated {@code yyyy-MM-dd} dates
     * @return the subset of dates with a successful execution, newest success time per date
     */
    public FillbackCollectedDto findCollectedDates(long tid, String dates)
    {
        List<LocalDate> parsed = new ArrayList<>();
        if (dates != null && !dates.isBlank()) {
            for (String raw : dates.split(",")) {
                String value = raw.trim();
                if (value.isEmpty()) {
                    continue;
                }
                try {
                    parsed.add(LocalDate.parse(value));
                }
                catch (DateTimeParseException e) {
                    throw new ApiException(400, "补数日期格式不正确: " + value);
                }
            }
        }
        if (parsed.isEmpty()) {
            return new FillbackCollectedDto(tid, List.of());
        }
        if (parsed.size() > FILLBACK_MAX_TASKS) {
            throw new ApiException(400, "一次最多查询 " + FILLBACK_MAX_TASKS + " 个日期");
        }

        String placeholders = String.join(",", Collections.nCopies(parsed.size(), "?"));
        String sql = """
            select biz_date, max(finished_at) as last_success_at
              from etl_execution
             where tid = ? and status = ? and biz_date in (%s)
             group by biz_date
             order by biz_date
            """.formatted(placeholders);
        List<Object> args = new ArrayList<>();
        args.add(tid);
        args.add(EtlExecutionService.SUCCEEDED);
        args.addAll(parsed);
        List<FillbackCollectedDto.CollectedDate> collected = jdbcTemplate.query(sql,
            (rs, rowNum) -> new FillbackCollectedDto.CollectedDate(
                rs.getObject("biz_date", LocalDate.class),
                rs.getObject("last_success_at", LocalDateTime.class)),
            args.toArray());
        return new FillbackCollectedDto(tid, collected);
    }

    /**
     * Recent fillback submissions of a table, newest first.
     *
     * <p>Read from {@code etl_jour} on purpose: the batch progress lives in {@code etl_job_queue},
     * whose terminal rows are deleted by the daily clean-up, so the progress endpoint can only show
     * the latest surviving batch. Without this list a second submission silently replaced the first
     * one in the UI, and a user re-entering the tab could not tell what had already been backfilled.
     *
     * @param tid   table ID
     * @param limit maximum number of submissions to return (clamped to 1..50)
     * @return submissions in reverse chronological order
     */
    public FillbackHistoryDto findFillbackHistory(long tid, int limit)
    {
        int size = Math.max(1, Math.min(limit, 50));
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
            select start_at, cmd, context_snapshot::text as context
              from etl_jour
             where tid = ? and kind = ?
             order by start_at desc, id desc
             limit ?
            """, tid, JourKind.FILLBACK, size);
        Set<String> liveBatches = new HashSet<>(jdbcTemplate.queryForList("""
            select distinct payload->>'batch_id'
              from etl_job_queue
             where tid = ? and payload->>'action' = 'fillback'
               and payload->>'batch_id' is not null
            """, String.class, tid));

        List<FillbackHistoryDto.Entry> entries = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            FillbackHistoryDto.Entry entry = toFillbackHistoryEntry(row, liveBatches);
            if (entry != null) {
                entries.add(entry);
            }
        }
        return new FillbackHistoryDto(tid, entries);
    }

    /**
     * Progress of one fillback batch. The batch metadata lives in the queue row payload; dates
     * without a row are reported as unresolved (deduplicated at submit time or cleaned up).
     *
     * @param tid     table id
     * @param batchId batch id, null for the table's latest batch
     * @return progress snapshot
     */
    public FillbackProgressDto getFillbackProgress(long tid, String batchId)
    {
        LocalDate maxDate = configService.getBizDateAsDate();
        VwEtlTableWithSource view = tableService.getTableView(tid);
        boolean supported = false;
        String reason = null;
        boolean retired = false;
        boolean sourceEnabled = true;
        String tableStatus = null;
        String tableLabel = "(unknown)";

        if (view == null) {
            reason = "采集表不存在";
        }
        else {
            tableLabel = view.getTargetDb() + "." + view.getTargetTable();
            retired = view.getRetiredAt() != null;
            sourceEnabled = !Boolean.FALSE.equals(view.getEnabled());
            tableStatus = view.getStatus();
            if (retired) {
                reason = "采集表已退役";
            }
            else {
                try {
                    supported = targetAdapterRegistry.resolve(view).hasDateDimension(view);
                    if (!supported) {
                        reason = "该表没有可用的日期维度（HDFS 分区字段或 RDBMS 快照业务日期列），不支持补数";
                    }
                }
                catch (Exception e) {
                    reason = "目标端配置无效: " + e.getMessage();
                }
            }
        }

        String effectiveBatch = batchId == null || batchId.isBlank() ? null : batchId.trim();
        if (effectiveBatch != null && !isUuid(effectiveBatch)) {
            throw new ApiException(400, "batchId 格式不正确");
        }
        if (effectiveBatch == null) {
            effectiveBatch = jobQueueService.findLatestFillbackBatchId(tid).orElse(null);
        }
        if (effectiveBatch == null) {
            return emptyProgress(tid, tableLabel, supported, reason, retired, sourceEnabled, tableStatus, maxDate, null);
        }

        List<EtlJobQueueService.FillbackJobRow> rows = jobQueueService.findFillbackBatchRows(tid, effectiveBatch);
        if (rows.isEmpty()) {
            // The batch may be older than the daily queue cleanup, or every date was deduplicated
            // at submit time (then the row payload, and with it the requested dates, never existed).
            return emptyProgress(tid, tableLabel, supported, reason, retired, sourceEnabled, tableStatus, maxDate, effectiveBatch);
        }

        FillbackPayloadMeta meta = parsePayloadMeta(rows.getFirst().payload());
        List<LocalDate> requestedDates = meta.requestedDates();
        String submitter = meta.submitter();
        Instant submittedAt = meta.submittedAt();
        if (submittedAt == null) {
            submittedAt = rows.stream()
                .map(EtlJobQueueService.FillbackJobRow::createdAt)
                .filter(Objects::nonNull)
                .min(Instant::compareTo)
                .orElse(null);
        }

        // A batch has one row per date; keep the newest row if a manual DB edit left duplicates.
        Map<LocalDate, EtlJobQueueService.FillbackJobRow> byDate = new HashMap<>();
        for (EtlJobQueueService.FillbackJobRow row : rows) {
            if (row.bizDate() == null) {
                continue;
            }
            EtlJobQueueService.FillbackJobRow previous = byDate.get(row.bizDate());
            if (previous == null || row.id() > previous.id()) {
                byDate.put(row.bizDate(), row);
            }
        }
        if (requestedDates.isEmpty()) {
            requestedDates = byDate.keySet().stream().sorted().toList();
        }

        int pending = 0;
        int running = 0;
        int completed = 0;
        int failed = 0;
        int cancelled = 0;
        int unresolved = 0;
        List<FillbackProgressDto.Item> items = new ArrayList<>();

        for (LocalDate date : requestedDates) {
            EtlJobQueueService.FillbackJobRow row = byDate.get(date);
            if (row == null) {
                unresolved++;
                items.add(new FillbackProgressDto.Item(date, "unresolved", 0, 0, null, null, null, null, null));
                continue;
            }
            switch (String.valueOf(row.status())) {
                case "pending" -> pending++;
                case "running" -> running++;
                case "completed" -> completed++;
                case "failed" -> failed++;
                case "cancelled" -> cancelled++;
                default -> unresolved++;
            }
            String error = row.execError() != null ? row.execError() : row.lastError();
            items.add(new FillbackProgressDto.Item(date, row.status(), row.attempts(), row.maxAttempts(),
                error, row.id(), row.createdAt(), row.execStartedAt(), row.execFinishedAt()));
        }

        FillbackProgressDto.Counts counts = new FillbackProgressDto.Counts(
            requestedDates.size(), pending, running, completed, failed, cancelled, unresolved);
        String state = computeFillbackState(counts);
        return new FillbackProgressDto(true, effectiveBatch, tid, tableLabel, supported, reason, retired,
            sourceEnabled, tableStatus, maxDate,
            requestedDates.isEmpty() ? null : requestedDates.getFirst(),
            requestedDates.isEmpty() ? null : requestedDates.getLast(),
            submitter, submittedAt, requestedDates.size(), state, counts, items);
    }

    private FillbackHistoryDto.Entry toFillbackHistoryEntry(Map<String, Object> row,
        Set<String> liveBatches)
    {
        if (!(row.get("start_at") instanceof Timestamp startAt)) {
            return null;
        }
        String batchId = null;
        String submitter = null;
        LocalDate startDate = null;
        LocalDate endDate = null;
        int dateCount = 0;
        int enqueued = 0;

        // New rows carry the fields in context_snapshot; older ones only have the cmd line.
        if (row.get("context") instanceof String context && !context.isBlank()) {
            try {
                JsonNode node = objectMapper.readTree(context);
                batchId = textOrNull(node, "fillback_batch_id");
                if (batchId != null) {
                    submitter = textOrNull(node, "fillback_submitter");
                    startDate = dateOrNull(node, "fillback_start_date");
                    endDate = dateOrNull(node, "fillback_end_date");
                    dateCount = node.path("fillback_dates").isArray()
                        ? node.path("fillback_dates").size() : 0;
                    enqueued = node.path("fillback_enqueued").asInt(0);
                }
            }
            catch (Exception e) {
                // A malformed snapshot must not hide a submission that the cmd line can still describe.
                log.debug("Cannot parse fillback journal context: {}", e.getMessage());
            }
        }
        if (batchId == null) {
            Matcher matcher = FILLBACK_JOUR_CMD.matcher(String.valueOf(row.get("cmd")));
            if (!matcher.matches()) {
                return null;
            }
            batchId = matcher.group(1);
            startDate = LocalDate.parse(matcher.group(2));
            endDate = LocalDate.parse(matcher.group(3));
            dateCount = Integer.parseInt(matcher.group(4));
            submitter = matcher.group(5);
            enqueued = Integer.parseInt(matcher.group(6));
        }

        return new FillbackHistoryDto.Entry(batchId, startAt.toLocalDateTime(), submitter,
            startDate, endDate, dateCount, enqueued, liveBatches.contains(batchId));
    }

    private static String textOrNull(JsonNode node, String field)
    {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    private static LocalDate dateOrNull(JsonNode node, String field)
    {
        String value = textOrNull(node, field);
        if (value == null) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        }
        catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * Resolve the requested dates, keeping the explicit calendar selection as the source of truth.
     */
    private List<LocalDate> resolveFillbackDates(LocalDate startDate, LocalDate endDate, List<LocalDate> dates)
    {
        if (dates != null && !dates.isEmpty()) {
            return dates.stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();
        }
        if (startDate == null || endDate == null) {
            throw new ApiException(400, "补数日期不能为空");
        }
        if (startDate.isAfter(endDate)) {
            throw new ApiException(400, "开始日期不能晚于结束日期");
        }
        return startDate.datesUntil(endDate.plusDays(1)).toList();
    }

    private String buildFillbackPayload(String username, LocalDate date, String batchId,
        List<LocalDate> requestedDates, Instant submittedAt)
    {
        try {
            Map<String, Object> map = new HashMap<>();
            map.put("submitter", username);
            map.put("action", "fillback");
            map.put("fillback_date", date.format(DateTimeFormatter.ISO_LOCAL_DATE));
            map.put("batch_id", batchId);
            map.put("submitted_at", submittedAt.toString());
            map.put("requested_dates", requestedDates.stream().map(LocalDate::toString).toList());
            return objectMapper.writeValueAsString(map);
        }
        catch (Exception e) {
            // A null payload would make the row invisible to progress queries, so fail the whole
            // submission instead of enqueueing work that cannot be tracked.
            throw new IllegalStateException("Failed to serialize fillback payload", e);
        }
    }

    private FillbackProgressDto emptyProgress(long tid, String table, boolean supported, String reason,
        boolean retired, boolean sourceEnabled, String tableStatus, LocalDate maxDate, String batchId)
    {
        return new FillbackProgressDto(false, batchId, tid, table, supported, reason, retired, sourceEnabled,
            tableStatus, maxDate, null, null, null, null, 0, "UNKNOWN",
            new FillbackProgressDto.Counts(0, 0, 0, 0, 0, 0, 0), List.of());
    }

    private static String computeFillbackState(FillbackProgressDto.Counts counts)
    {
        if (counts.total() == 0) {
            return "UNKNOWN";
        }
        if (counts.running() > 0) {
            return "RUNNING";
        }
        if (counts.pending() > 0) {
            return "PENDING";
        }
        int finished = counts.completed() + counts.failed() + counts.cancelled();
        if (finished == 0) {
            return "UNKNOWN";
        }
        if (counts.failed() == 0 && counts.cancelled() == 0 && counts.unresolved() == 0
            && counts.completed() == counts.total()) {
            return "COMPLETED";
        }
        if (counts.completed() > 0) {
            return "PARTIAL_SUCCESS";
        }
        if (counts.failed() > 0) {
            return "FAILED";
        }
        if (counts.cancelled() > 0) {
            return "CANCELLED";
        }
        return "UNKNOWN";
    }

    /** Parsed metadata from one fillback queue row payload (decoded once per progress query). */
    private record FillbackPayloadMeta(List<LocalDate> requestedDates, String submitter, Instant submittedAt)
    {
        static final FillbackPayloadMeta EMPTY = new FillbackPayloadMeta(List.of(), null, null);
    }

    private FillbackPayloadMeta parsePayloadMeta(String payload)
    {
        if (payload == null || payload.isBlank()) {
            return FillbackPayloadMeta.EMPTY;
        }
        try {
            JsonNode root = objectMapper.readTree(payload);
            List<LocalDate> dates = List.of();
            JsonNode datesNode = root.path("requested_dates");
            if (datesNode.isArray()) {
                List<LocalDate> parsed = new ArrayList<>();
                datesNode.forEach(item -> {
                    try {
                        parsed.add(LocalDate.parse(item.asText()));
                    }
                    catch (RuntimeException ignored) {
                        // a malformed entry is skipped; the other dates still describe the batch
                    }
                });
                dates = parsed.stream().distinct().sorted().toList();
            }
            JsonNode submitterNode = root.path("submitter");
            String submitter = submitterNode.isMissingNode() || submitterNode.isNull() ? null : submitterNode.asText();
            Instant submittedAt = null;
            JsonNode submittedAtNode = root.path("submitted_at");
            if (!submittedAtNode.isMissingNode() && !submittedAtNode.isNull()) {
                String value = submittedAtNode.asText();
                if (value != null && !value.isBlank()) {
                    try {
                        submittedAt = Instant.parse(value);
                    }
                    catch (RuntimeException ignored) {
                    }
                }
            }
            return new FillbackPayloadMeta(dates, submitter, submittedAt);
        }
        catch (Exception e) {
            log.warn("Failed to parse fillback payload: {}", e.getMessage());
            return FillbackPayloadMeta.EMPTY;
        }
    }

    private static boolean isUuid(String value)
    {
        try {
            UUID.fromString(value);
            return true;
        }
        catch (IllegalArgumentException e) {
            return false;
        }
    }
}
