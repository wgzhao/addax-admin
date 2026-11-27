package com.wgzhao.addax.admin.dto;

import java.time.LocalDate;
import java.util.List;

/**
 * Parsed request for {@link com.wgzhao.addax.admin.service.InsightService}. The controller
 * turns the readable CSV query parameters into this record so the service never re-parses
 * strings; null lists mean "no filter".
 */
public record InsightQuery(
    int days,
    LocalDate from,
    LocalDate to,
    List<Integer> sourceIds,
    List<Integer> targetIds,
    String targetDb,
    List<String> calendars,
    List<String> dbTypes,
    String keyword,
    double lowRate,
    double highRate,
    double timeRate,
    int minDays,
    int minStaticDays,
    List<String> types,
    int page,
    int pageSize,
    String sortBy,
    String sortDir)
{
}
