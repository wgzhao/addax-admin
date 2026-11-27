package com.wgzhao.addax.admin.controller;

import com.wgzhao.addax.admin.audit.AuditRecorder;
import com.wgzhao.addax.admin.dto.InsightAckItem;
import com.wgzhao.addax.admin.dto.InsightAckRequest;
import com.wgzhao.addax.admin.dto.InsightQuery;
import com.wgzhao.addax.admin.dto.InsightResponse;
import com.wgzhao.addax.admin.service.AuthzService;
import com.wgzhao.addax.admin.service.InsightService;
import com.wgzhao.addax.admin.service.StatService;
import lombok.AllArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Aggregated collection data kept for the pages that replaced the retired 运行监控 view:
 * {@code /accomplish} feeds 首页 → 今日运行, and {@code /insight/*} feeds 数据治理 → 数据洞察.
 * The legacy blocks (special tasks, rejected rows, SMS history, system risks) were removed
 * with the page they belonged to.
 */
@RestController
@RequestMapping("/monitor")
@AllArgsConstructor
public class MonitorController
{

    private final StatService statService;
    private final InsightService insightService;
    private final AuthzService authzService;
    private final AuditRecorder auditRecorder;

    /**
     * 数据洞察统一报告：同一业务日期窗口下的六类异常、按表合并与分页。
     *
     * @param days        业务日期窗口天数（默认 15）
     * @param from        自定义窗口起始业务日期（与 to 同时提供时忽略 days）
     * @param to          自定义窗口结束业务日期
     * @param sourceIds   采集源 ID，逗号分隔
     * @param targetIds   目标端 ID，逗号分隔
     * @param targetDb    目标库包含匹配
     * @param calendars   采集日历，逗号分隔
     * @param dbTypes     源端类型，逗号分隔
     * @param keyword     按源库/源表/目标库/目标表/采集源名称/表 ID 匹配
     * @param types       限定异常类型，逗号分隔；空表示全部
     * @param lowRate     低变化率阈值（%）
     * @param highRate    高变化率阈值（%）
     * @param timeRate    耗时变动率阈值（%）
     * @param minDays     参与判定的最少有记录天数
     * @param minStaticDays 无变化表的最小静态天数；0 表示不过滤
     * @param page        页码，从 0 开始
     * @param pageSize    每页条数
     * @param sortBy      排序字段
     * @param sortDir     排序方向 asc/desc
     * @return 洞察报告
     */
    @GetMapping("/insights")
    public ResponseEntity<InsightResponse> insights(
        @RequestParam(value = "days", defaultValue = "15") int days,
        @RequestParam(value = "from", required = false) String from,
        @RequestParam(value = "to", required = false) String to,
        @RequestParam(value = "sourceIds", required = false) String sourceIds,
        @RequestParam(value = "targetIds", required = false) String targetIds,
        @RequestParam(value = "targetDb", required = false) String targetDb,
        @RequestParam(value = "calendars", required = false) String calendars,
        @RequestParam(value = "dbTypes", required = false) String dbTypes,
        @RequestParam(value = "keyword", required = false) String keyword,
        @RequestParam(value = "types", required = false) String types,
        @RequestParam(value = "lowRate", defaultValue = "2") double lowRate,
        @RequestParam(value = "highRate", defaultValue = "40") double highRate,
        @RequestParam(value = "timeRate", defaultValue = "40") double timeRate,
        @RequestParam(value = "minDays", defaultValue = "2") int minDays,
        @RequestParam(value = "minStaticDays", defaultValue = "0") int minStaticDays,
        @RequestParam(value = "page", defaultValue = "0") int page,
        @RequestParam(value = "pageSize", defaultValue = "20") int pageSize,
        @RequestParam(value = "sortBy", required = false) String sortBy,
        @RequestParam(value = "sortDir", required = false) String sortDir)
    {
        LocalDate fromDate = parseDate(from);
        LocalDate toDate = parseDate(to);
        if (fromDate == null || toDate == null) {
            fromDate = null;
            toDate = null;
        }
        InsightQuery query = new InsightQuery(
            days,
            fromDate,
            toDate,
            parseInts(sourceIds),
            parseInts(targetIds),
            targetDb,
            parseStrings(calendars),
            parseStrings(dbTypes),
            keyword,
            Math.max(0, lowRate),
            Math.max(0, highRate),
            Math.max(0, timeRate),
            Math.max(1, minDays),
            Math.max(0, minStaticDays),
            parseStrings(types),
            Math.max(0, page),
            Math.max(1, pageSize),
            sortBy,
            sortDir);
        return ResponseEntity.ok(insightService.query(query));
    }

    @GetMapping("/insights/acks")
    public ResponseEntity<List<InsightAckItem>> listInsightAcks()
    {
        return ResponseEntity.ok(insightService.listAcks());
    }

    @PostMapping("/insights/acks")
    public ResponseEntity<?> createInsightAck(@RequestBody InsightAckRequest request)
    {
        if (request.tid() <= 0 || !insightService.tableExists(request.tid())) {
            return ResponseEntity.badRequest().body("采集表不存在");
        }
        if (request.days() < 1 || request.days() > 365) {
            return ResponseEntity.badRequest().body("忽略天数需在 1 到 365 之间");
        }
        List<String> types = request.types() == null ? List.of()
            : request.types().stream().filter(InsightService::isKnownType).distinct().toList();
        if (types.isEmpty()) {
            return ResponseEntity.badRequest().body("至少选择一种异常类型");
        }
        authzService.requireTableOperate(request.tid());
        int updated = insightService.upsertAcks(request, authzService.currentUsername());
        auditRecorder.success("INSIGHT_ACKED", "DATA_INSIGHT", "INFO", "ETL_TABLE", request.tid(), null,
            null, null, Map.of("types", types, "days", request.days()));
        return ResponseEntity.ok(updated);
    }

    @DeleteMapping("/insights/acks/{tid}")
    public ResponseEntity<Integer> deleteInsightAck(@PathVariable long tid)
    {
        authzService.requireTableOperate(tid);
        int deleted = insightService.deleteAcks(tid);
        auditRecorder.success("INSIGHT_ACK_REMOVED", "DATA_INSIGHT", "INFO", "ETL_TABLE", tid, null,
            null, null, Map.of("deleted", deleted));
        return ResponseEntity.ok(deleted);
    }

    private static LocalDate parseDate(String value)
    {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.trim());
        }
        catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static List<Integer> parseInts(String csv)
    {
        List<Integer> result = new ArrayList<>();
        if (csv == null) {
            return result;
        }
        for (String part : csv.split(",")) {
            try {
                result.add(Integer.parseInt(part.trim()));
            }
            catch (NumberFormatException ignored) {
                // Ignore malformed segments; the rest of the filter still applies.
            }
        }
        return result;
    }

    private static List<String> parseStrings(String csv)
    {
        List<String> result = new ArrayList<>();
        if (csv == null) {
            return result;
        }
        for (String part : csv.split(",")) {
            String value = part.trim();
            if (!value.isEmpty()) {
                result.add(value);
            }
        }
        return result;
    }

    /**
     * 获取最近两天采集完成情况列表
     *
     * @return 采集完成情况列表
     */
    @GetMapping("/accomplish")
    public ResponseEntity<List<Map<String, Object>>> getLast2DaysCompleteList()
    {
        return ResponseEntity.ok(statService.getLast2DaysCompleteList());
    }

    // 近 15 天内，数据量无变化的表
    @GetMapping("/insight/no-change")
    public ResponseEntity<List<Map<String, Object>>> insightNoChange(
        @RequestParam(value = "days", defaultValue = "15") int days)
    {
        return ResponseEntity.ok(statService.getNoTableRowsChangeListInDays(days));
    }

    // 近 15 天内，数据变化率小于 2% 的表
    @GetMapping("/insight/low-change")
    public ResponseEntity<List<Map<String, Object>>> insightLowChange(
        @RequestParam(value = "days", defaultValue = "15") int days,
        @RequestParam(value = "threshold", defaultValue = "2") double threshold)
    {
        return ResponseEntity.ok(statService.getLowTableRowsChangeRateList(days, threshold));
    }

    // 近 15 天内，数据变化率超过 40% 的表
    @GetMapping("/insight/high-change")
    public ResponseEntity<List<Map<String, Object>>> insightHighChange(
        @RequestParam(value = "days", defaultValue = "15") int days,
        @RequestParam(value = "threshold", defaultValue = "40") double threshold)
    {
        return ResponseEntity.ok(statService.getHighTableRowsChangeRateList(days, threshold));
    }

    // 近 15 天内，采集耗时变动率超过 40% 的表
    @GetMapping("/insight/time-change")
    public ResponseEntity<List<Map<String, Object>>> insightTimeChange(
        @RequestParam(value = "days", defaultValue = "15") int days,
        @RequestParam(value = "threshold", defaultValue = "40") double threshold)
    {
        return ResponseEntity.ok(statService.getHighTableTimeChangeRateList(days, threshold));
    }

    // 近 N 天内，缺失采集记录的有效表
    @GetMapping("/insight/missing-collect")
    public ResponseEntity<List<Map<String, Object>>> insightMissingCollect(
        @RequestParam(value = "days", defaultValue = "15") int days)
    {
        return ResponseEntity.ok(statService.getMissingCollectTablesInDays(days));
    }
}
