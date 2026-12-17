package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.common.CalendarType;
import com.wgzhao.addax.admin.repository.SysItemRepo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CalendarServiceTest
{
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private SysItemRepo sysItemRepo;
    private DictService dictService;
    private StringRedisTemplate redisTemplate;
    private AlertService alertService;
    private CalendarService calendarService;

    @BeforeEach
    void setUp()
    {
        sysItemRepo = mock(SysItemRepo.class);
        dictService = mock(DictService.class);
        redisTemplate = mock(StringRedisTemplate.class);
        alertService = mock(AlertService.class);
        when(dictService.getSwitchTimeAsTime()).thenReturn(LocalTime.of(16, 30));
        calendarService = new CalendarService(sysItemRepo, dictService, redisTemplate, alertService);
    }

    @Test
    void evaluateNaturalAndUnknownCalendarAlwaysDueWithoutDictLookup()
    {
        LocalDate saturday = LocalDate.of(2026, 12, 12);

        CalendarService.Verdict natural = calendarService.evaluate("NATURAL_DAY", saturday);
        CalendarService.Verdict blank = calendarService.evaluate("", saturday);
        CalendarService.Verdict unknown = calendarService.evaluate("CUSTOM_UNKNOWN", saturday);

        assertTrue(natural.due());
        assertEquals(CalendarService.Reason.NATURAL_DAY, natural.reason());
        assertTrue(blank.due());
        assertEquals(CalendarService.Reason.NATURAL_DAY, blank.reason());
        assertTrue(unknown.due());
        assertEquals(CalendarService.Reason.NATURAL_DAY, unknown.reason());
        verify(sysItemRepo, never()).findMaxCalendarDate(anyInt());
    }

    @Test
    void evaluateDistinguishesBusinessDayHolidayAndExpiredCalendar()
    {
        LocalDate friday = LocalDate.of(2026, 12, 11);
        LocalDate saturday = LocalDate.of(2026, 12, 12);
        LocalDate pastExpiry = LocalDate.of(2027, 1, 5);

        when(sysItemRepo.findMaxCalendarDate(CalendarType.TRADE_DAY.getDictCode())).thenReturn("20261231");
        when(sysItemRepo.findLastCalendarDateBefore(CalendarType.TRADE_DAY.getDictCode(), "20261212"))
            .thenReturn("20261211");
        when(sysItemRepo.findLastCalendarDateBefore(CalendarType.TRADE_DAY.getDictCode(), "20261213"))
            .thenReturn("20261211");

        CalendarService.Verdict openDay = calendarService.evaluate("TRADE_DAY", friday);
        CalendarService.Verdict weekend = calendarService.evaluate("TRADE_DAY", saturday);
        CalendarService.Verdict expired = calendarService.evaluate("TRADE_DAY", pastExpiry);

        assertTrue(openDay.due());
        assertEquals(CalendarService.Reason.BUSINESS_DAY, openDay.reason());
        assertFalse(weekend.due());
        assertEquals(CalendarService.Reason.NOT_BUSINESS_DAY, weekend.reason());
        assertFalse(expired.due());
        assertEquals(CalendarService.Reason.CALENDAR_EXPIRED, expired.reason());

        // Max coverage lookup should be memoized across repeated evaluations within cache TTL.
        verify(sysItemRepo, times(1)).findMaxCalendarDate(CalendarType.TRADE_DAY.getDictCode());
    }

    @Test
    void evaluateTreatsMissingOrUnreadableCalendarAsExpired()
    {
        when(sysItemRepo.findMaxCalendarDate(CalendarType.WORK_DAY.getDictCode())).thenReturn(null);

        CalendarService.Verdict verdict = calendarService.evaluate("WORK_DAY", LocalDate.of(2026, 12, 11));

        assertFalse(verdict.due());
        assertEquals(CalendarService.Reason.CALENDAR_EXPIRED, verdict.reason());
    }

    @Test
    void businessPeriodDateAppliesSwitchTimeCutoffAcrossDayBoundary()
    {
        LocalDate saturday = LocalDate.of(2026, 12, 12);

        // Early morning before switch time still belongs to Friday's open business period.
        assertEquals(LocalDate.of(2026, 12, 11),
            calendarService.businessPeriodDate(saturday, LocalTime.of(1, 30)));
        assertEquals(LocalDate.of(2026, 12, 11),
            calendarService.businessPeriodDate(saturday, LocalTime.of(16, 29, 59)));
        assertEquals(saturday,
            calendarService.businessPeriodDate(saturday, LocalTime.of(16, 30, 0)));
        assertEquals(saturday,
            calendarService.businessPeriodDate(saturday, LocalTime.of(23, 59, 59)));
    }

    @Test
    void businessDateForTradeCalendarRollsBackAcrossHolidayAndFailsOpenWhenEmpty()
    {
        LocalDate monday = LocalDate.of(2026, 12, 14);
        // Before switch time cursor is Monday -> previous trading day strictly before Monday is Friday 12/11.
        when(sysItemRepo.findLastCalendarDateBefore(CalendarType.TRADE_DAY.getDictCode(), "20261214"))
            .thenReturn("20261211");
        // After switch time cursor is Tuesday -> latest trading day <= Monday is Monday 12/14.
        when(sysItemRepo.findLastCalendarDateBefore(CalendarType.TRADE_DAY.getDictCode(), "20261215"))
            .thenReturn("20261214");

        assertEquals(LocalDate.of(2026, 12, 11),
            calendarService.businessDate("TRADE_DAY", monday, LocalTime.of(9, 0)));
        assertEquals(LocalDate.of(2026, 12, 14),
            calendarService.businessDate("TRADE_DAY", monday, LocalTime.of(16, 30)));
        assertEquals(LocalDate.of(2026, 12, 14),
            calendarService.businessDate("TRADE_DAY", monday, LocalTime.of(23, 59, 59)));

        // Drained calendar fails open to natural previous day so data stamping never crashes.
        when(sysItemRepo.findLastCalendarDateBefore(CalendarType.WORK_DAY.getDictCode(), "20261214"))
            .thenReturn(null);
        assertEquals(LocalDate.of(2026, 12, 13),
            calendarService.businessDate("WORK_DAY", monday, LocalTime.of(9, 0)));
    }

    @Test
    void contextForTableDerivesCrossCalendarDatesFromEffectiveDateNotWallClock()
    {
        // Suppose Sunday after switch time for a NATURAL_DAY table: effective = Sunday 2026-12-13,
        // while WORK_DAY resolves to Saturday makeup workday 2026-12-12 and TRADE_DAY resolves to Friday 2026-12-11.
        LocalDate sunday = LocalDate.of(2026, 12, 13);
        when(sysItemRepo.findLastCalendarDateBefore(CalendarType.WORK_DAY.getDictCode(), "20261214"))
            .thenReturn("20261212");
        when(sysItemRepo.findLastCalendarDateBefore(CalendarType.TRADE_DAY.getDictCode(), "20261214"))
            .thenReturn("20261211");

        RunDateContext ctx = calendarService.contextForTable("NATURAL_DAY", sunday, LocalTime.of(17, 0));

        assertEquals(LocalDate.of(2026, 12, 13), ctx.effective());
        assertEquals(LocalDate.of(2026, 12, 13), ctx.natural());
        assertEquals(LocalDate.of(2026, 12, 12), ctx.work());
        assertEquals(LocalDate.of(2026, 12, 11), ctx.trade());
    }

    @Test
    void businessDatesInWindowHandlesNaturalDictBackedMalformedAndInvertedRanges()
    {
        LocalDate from = LocalDate.of(2026, 12, 10);
        LocalDate to = LocalDate.of(2026, 12, 12);

        assertEquals(List.of(), calendarService.businessDatesInWindow("NATURAL_DAY", to, from));
        assertEquals(
            List.of(LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 11), LocalDate.of(2026, 12, 12)),
            calendarService.businessDatesInWindow("NATURAL_DAY", from, to)
        );

        when(sysItemRepo.findCalendarDatesBetween(CalendarType.TRADE_DAY.getDictCode(), "20261210", "20261212"))
            .thenReturn(List.of("20261210", "bad-date", " ", "20261211"));

        assertEquals(
            List.of(LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 11)),
            calendarService.businessDatesInWindow("TRADE_DAY", from, to)
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportRefusalDeduplicatesExpiredAlertsPerDayAndIgnoresRoutineRestDays()
    {
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(sysItemRepo.findMaxCalendarDate(CalendarType.TRADE_DAY.getDictCode())).thenReturn("20261201");

        String todayKey = "etl:calendar:expired:TRADE_DAY:" + LocalDate.now().format(DATE_FMT);
        when(valueOps.setIfAbsent(eq(todayKey), eq("1"), eq(Duration.ofDays(2))))
            .thenReturn(true)
            .thenReturn(false);

        CalendarService.Verdict expired = new CalendarService.Verdict(false, CalendarService.Reason.CALENDAR_EXPIRED);
        CalendarService.Verdict restDay = new CalendarService.Verdict(false, CalendarService.Reason.NOT_BUSINESS_DAY);

        calendarService.reportRefusal(restDay, "TRADE_DAY", "source=1");
        verify(alertService, never()).sendToWeComRobot(anyString());

        calendarService.reportRefusal(expired, "TRADE_DAY", "source=1");
        calendarService.reportRefusal(expired, "TRADE_DAY", "source=2");

        verify(alertService, times(1)).sendToWeComRobot(contains("2026-12-01"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportRefusalStillAlertsWhenRedisMarkerWriteFails()
    {
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), eq("1"), any(Duration.class)))
            .thenThrow(new RuntimeException("redis down"));
        when(sysItemRepo.findMaxCalendarDate(CalendarType.WORK_DAY.getDictCode())).thenReturn("20261130");

        calendarService.reportRefusal(
            new CalendarService.Verdict(false, CalendarService.Reason.CALENDAR_EXPIRED),
            "WORK_DAY",
            "source=3"
        );

        verify(alertService, times(1)).sendToWeComRobot(contains("WORK_DAY"));
    }

    @Test
    void coverageWarningReportsExpiredExpiringSoonAndHealthyStates()
    {
        LocalDate today = LocalDate.now();

        assertEquals(Optional.empty(), calendarService.coverageWarning("NATURAL_DAY"));

        // Healthy coverage (>= 30 days ahead) produces no warning.
        CalendarService healthySvc = new CalendarService(sysItemRepo, dictService, redisTemplate, alertService);
        when(sysItemRepo.findMaxCalendarDate(CalendarType.TRADE_DAY.getDictCode()))
            .thenReturn(today.plusDays(45).format(DATE_FMT));
        assertEquals(Optional.empty(), healthySvc.coverageWarning("TRADE_DAY"));

        // Expiring within 30 days produces a timely refill warning.
        CalendarService soonSvc = new CalendarService(sysItemRepo, dictService, redisTemplate, alertService);
        when(sysItemRepo.findMaxCalendarDate(CalendarType.TRADE_DAY.getDictCode()))
            .thenReturn(today.plusDays(10).format(DATE_FMT));
        Optional<String> soonWarning = soonSvc.coverageWarning("TRADE_DAY");
        assertTrue(soonWarning.isPresent());
        assertTrue(soonWarning.get().contains("请及时导入后续日期"));

        // Already expired reports stopped collection.
        CalendarService expiredSvc = new CalendarService(sysItemRepo, dictService, redisTemplate, alertService);
        when(sysItemRepo.findMaxCalendarDate(CalendarType.TRADE_DAY.getDictCode()))
            .thenReturn(today.minusDays(1).format(DATE_FMT));
        Optional<String> expiredWarning = expiredSvc.coverageWarning("TRADE_DAY");
        assertTrue(expiredWarning.isPresent());
        assertTrue(expiredWarning.get().contains("已经过期"));
    }
}
