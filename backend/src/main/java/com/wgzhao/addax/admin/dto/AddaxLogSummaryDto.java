package com.wgzhao.addax.admin.dto;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * List projection of {@code addax_log}. Raw collector output is the largest payload the instance
 * stores, so the list endpoint must never materialize it; the single-log endpoint serves the text.
 */
public record AddaxLogSummaryDto(
    Long id,
    Long tid,
    Long executionId,
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime runAt,
    LocalDate runDate)
{
}
