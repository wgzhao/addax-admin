package com.wgzhao.addax.admin.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Recent fillback submissions of one table, newest first.
 *
 * <p>The progress endpoint only knows the latest batch that still has queue rows, and the queue is
 * cleaned daily. This list is built from the durable journal ({@code etl_jour}, kind FILLBACK), so a
 * submission stays visible after its per-date detail is gone — the detail page shows both, and the
 * page never implies that "latest batch" means "only backfill ever made".
 *
 * @param tid     table ID
 * @param entries submissions in reverse chronological order
 */
public record FillbackHistoryDto(long tid, List<Entry> entries)
{
    /**
     * @param batchId         batch id shared with the progress endpoint
     * @param submittedAt     submission time
     * @param submitter       requesting user
     * @param startDate       first requested date
     * @param endDate         last requested date
     * @param dateCount       number of requested dates (may include gaps)
     * @param enqueued        tasks actually enqueued for this table
     * @param detailAvailable whether the queue rows of this batch still exist for the progress view
     */
    public record Entry(
        String batchId,
        LocalDateTime submittedAt,
        String submitter,
        LocalDate startDate,
        LocalDate endDate,
        int dateCount,
        int enqueued,
        boolean detailAvailable
    )
    {
    }
}
