package com.wgzhao.addax.admin.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Dates of a fillback request that already have a successful run recorded for the table.
 *
 * <p>This is advisory: the submit path deliberately does not deduplicate against finished runs,
 * because re-collecting a date is how a run with bad data is repaired. The answer lets the UI say
 * which dates will be executed again instead of hiding that behind an empty-looking selection.
 *
 * @param tid   table ID
 * @param dates collected dates, newest success time per date
 */
public record FillbackCollectedDto(long tid, List<CollectedDate> dates)
{
    /**
     * @param date          business date that already ran successfully
     * @param lastSuccessAt the latest successful run for that date
     */
    public record CollectedDate(LocalDate date, LocalDateTime lastSuccessAt)
    {
    }
}
