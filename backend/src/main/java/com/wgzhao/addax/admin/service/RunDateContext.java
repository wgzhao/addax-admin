package com.wgzhao.addax.admin.service;

import java.time.LocalDate;

/**
 * The dates one generation or execution is anchored to.
 *
 * <p>{@code effective} is the business date of the run itself and is what {@code biz_*} resolves
 * to; the table's own collection calendar decides it. The other three are the latest dates of the
 * natural, work and trade calendars for the same anchor and are only consulted when a template or
 * a partition binding asks for a cross-calendar value explicitly.</p>
 *
 * <p>The context is a caller-owned value rather than a process-wide setting: a fillback to a
 * historical date and the day-cut refresh of the current period must never share one, and a
 * refresh round pins one clock so tables that are refreshed around the switch time cannot end up
 * with two different answers.</p>
 */
public record RunDateContext(LocalDate effective, LocalDate natural, LocalDate work, LocalDate trade)
{
}
