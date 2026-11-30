package com.wgzhao.addax.admin.dto;

/**
 * One active acknowledgement, already joined to the table label so the management dialog does
 * not need a second lookup per row.
 */
public record InsightAckItem(
    long tid,
    String anomalyType,
    String reason,
    String expiresOn,
    String createdBy,
    String createdAt,
    String sourceName,
    String sourceDb,
    String sourceTable)
{
}
