package com.wgzhao.addax.admin.controller;

import com.wgzhao.addax.admin.audit.AuditRecorder;
import com.wgzhao.addax.admin.dto.AddaxLogDto;
import com.wgzhao.addax.admin.dto.AddaxLogSummaryDto;
import com.wgzhao.addax.admin.dto.AddaxReportDto;
import com.wgzhao.addax.admin.dto.ApiResponse;
import com.wgzhao.addax.admin.dto.PageResponse;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.service.AddaxLogService;
import com.wgzhao.addax.admin.service.AuthzService;
import com.wgzhao.addax.admin.service.FailureService;
import com.wgzhao.addax.admin.service.JobReportService;
import lombok.AllArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * 日志相关接口，主要用于获取采集日志和作业报告
 */
@RestController
@RequestMapping("/log")
@AllArgsConstructor
public class LogController
{
    private final AddaxLogService addaxLogService;
    private final FailureService failureService;
    private final AuthzService authzService;
    private final AuditRecorder auditRecorder;
    private final JobReportService jobReportService;

    /**
     * A page size of -1 used to map to {@code Integer.MAX_VALUE}, hydrating every raw log body in
     * one request. The list is bounded instead; full text is served by the single-log endpoint.
     */
    private static final int MAX_LIST_PAGE_SIZE = 200;

    @GetMapping("/addax")
    public PageResponse<AddaxLogSummaryDto> listAddaxLog(
        @RequestParam(value = "page", defaultValue = "0") int page,
        @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
        @RequestParam(value = "q", required = false) String q,
        @RequestParam(value = "status", required = false) String status,
        @RequestParam(value = "sortField", required = false) String sortField,
        @RequestParam(value = "sortOrder", required = false) String sortOrder)
    {
        if (page < 0) {
            page = 0;
        }
        if (pageSize <= 0 || pageSize > MAX_LIST_PAGE_SIZE) {
            pageSize = MAX_LIST_PAGE_SIZE;
        }
        if (authzService.isGuest()) {
            throw new ApiException(403, "无权查看采集日志");
        }
        return PageResponse.from(addaxLogService.listWithPage(page, pageSize,
            authzService.operableSourceIds()));
    }

    /**
     * 获取指定采集任务的日志列表
     *
     * @param tid 采集任务 ID
     * @return 日志列表
     */
    @GetMapping("/addax/{tid}")
    public ApiResponse<List<AddaxLogDto>> getSpLog(@PathVariable String tid)
    {
        long tableId;
        try {
            tableId = Long.parseLong(tid);
        }
        catch (NumberFormatException e) {
            throw new ApiException(400, "Invalid tid");
        }
        authzService.requireTableOperate(tableId);
        return ApiResponse.success(addaxLogService.getLogEntry(tid));
    }

    @PostMapping("/addax/cleanup")
    public ApiResponse<String> cleanupAddaxLogs(@RequestParam("before") @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate before)
    {
        addaxLogService.cleanupLogsBefore(before);
        auditRecorder.success("COLLECTION_LOGS_CLEANED", "DATA_ACCESS", "CRITICAL", "COLLECTION_LOG",
            before.toString(), "logs before " + before, null, null,
            java.util.Map.of("before", before.toString()));
        return ApiResponse.success("日志清理任务已提交");
    }

    @GetMapping("/jour/{tid}")
    public ApiResponse<String> getJourLog(@PathVariable Long tid)
    {
        authzService.requireTableOperate(tid);
        return ApiResponse.success(failureService.latestSummary(tid));
    }

    /**
     * 获取指定日志文件的内容
     *
     * @param id 日志 ID
     * @return 日志内容
     */
    @GetMapping("/addax/{id}/content")
    public ResponseEntity<String> getLogFileContent(@PathVariable Long id)
    {
        Long tid = addaxLogService.findTidById(id);
        if (tid == null) {
            throw new ApiException(404, "Log not found");
        }
        authzService.requireTableOperate(tid);
        String addaxLog = addaxLogService.getLogContent(id);
        return ResponseEntity.ok(addaxLog);
    }

    /**
     * 作业报告接口
     *
     * @param dto 作业报告数据
     * @return 是否成功
     */
    @PostMapping(value = "/job-report", consumes = "application/json")
    public boolean jobReport(@RequestBody AddaxReportDto dto)
    {
        return jobReportService.handleReport(dto);
    }
}
