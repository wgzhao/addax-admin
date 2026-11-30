package com.wgzhao.addax.admin.dto;

import java.util.List;

/**
 * Acknowledge one or more anomaly types for a table until a relative number of business days
 * have passed. Acknowledgement hides the signal without touching collection state.
 */
public record InsightAckRequest(long tid, List<String> types, int days, String reason)
{
}
