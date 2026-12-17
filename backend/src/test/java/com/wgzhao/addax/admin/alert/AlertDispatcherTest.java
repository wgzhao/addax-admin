package com.wgzhao.addax.admin.alert;

import com.wgzhao.addax.admin.alert.model.AlertChannel;
import com.wgzhao.addax.admin.alert.model.AlertDelivery;
import com.wgzhao.addax.admin.alert.model.AlertEvent;
import com.wgzhao.addax.admin.alert.model.AlertSilence;
import com.wgzhao.addax.admin.alert.repo.AlertChannelRepo;
import com.wgzhao.addax.admin.alert.repo.AlertDeliveryRepo;
import com.wgzhao.addax.admin.alert.repo.AlertEventRepo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AlertDispatcherTest
{
    private AlertEventRepo eventRepo;
    private AlertDeliveryRepo deliveryRepo;
    private AlertChannelRepo channelRepo;
    private AlertRouter router;
    private AlertSilenceService silenceService;
    private AlertMessageFactory messageFactory;
    private JdbcTemplate jdbcTemplate;
    private AlertDispatcher dispatcher;

    @BeforeEach
    void setUp()
    {
        eventRepo = mock(AlertEventRepo.class);
        deliveryRepo = mock(AlertDeliveryRepo.class);
        channelRepo = mock(AlertChannelRepo.class);
        router = mock(AlertRouter.class);
        silenceService = mock(AlertSilenceService.class);
        ObjectMapper mapper = new ObjectMapper();
        messageFactory = new AlertMessageFactory(mapper);
        jdbcTemplate = mock(JdbcTemplate.class);
        dispatcher = new AlertDispatcher(
            eventRepo, deliveryRepo, channelRepo, router, silenceService, messageFactory, mapper, jdbcTemplate);

        when(eventRepo.save(any(AlertEvent.class))).thenAnswer(inv -> {
            AlertEvent e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(100L);
            }
            return e;
        });
    }

    @Test
    void publishCollectionFailureDeduplicatesOpenEventByIncrementingFireCount()
    {
        AlertEvent open = new AlertEvent();
        open.setId(50L);
        open.setEventKey("COLLECT_FAILURE:TABLE:42");
        open.setStatus(AlertEventStatus.FIRING);
        open.setFireCount(2);

        when(eventRepo.findFirstByEventKeyAndStatusInOrderByIdDesc(eq("COLLECT_FAILURE:TABLE:42"), anyList()))
            .thenReturn(Optional.of(open));

        boolean created = dispatcher.publishCollectionFailure(42L, "crm", "orders", "timeout", 2, 3);

        assertFalse(created);
        assertEquals(3, open.getFireCount());
        verify(eventRepo).save(open);
        verify(deliveryRepo, never()).save(any());
    }

    @Test
    void publishCollectionFailureMarksEventAndDeliveriesSilencedDuringActiveWindow()
    {
        when(eventRepo.findFirstByEventKeyAndStatusInOrderByIdDesc(eq("COLLECT_FAILURE:TABLE:42"), anyList()))
            .thenReturn(Optional.empty());
        when(router.route(any(AlertEvent.class)))
            .thenReturn(new AlertRouter.RouteResult(List.of(1L), AlertSeverity.P1, true));
        AlertSilence silence = new AlertSilence();
        silence.setReason("planned upgrade");
        when(silenceService.findActiveFor("TABLE", "42", "crm", "orders")).thenReturn(Optional.of(silence));
        when(channelRepo.findAllById(List.of(1L))).thenReturn(List.of(channel(1L, "ops-wecom", true)));

        boolean created = dispatcher.publishCollectionFailure(42L, "crm", "orders", "timeout", 3, 3);

        assertTrue(created);
        ArgumentCaptor<AlertEvent> eventCaptor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(eventRepo).save(eventCaptor.capture());
        assertEquals(AlertEventStatus.SILENCED, eventCaptor.getValue().getStatus());

        ArgumentCaptor<AlertDelivery> deliveryCaptor = ArgumentCaptor.forClass(AlertDelivery.class);
        verify(deliveryRepo).save(deliveryCaptor.capture());
        assertEquals(AlertDeliveryStatus.SILENCED, deliveryCaptor.getValue().getStatus());
        assertTrue(deliveryCaptor.getValue().getResponseBody().contains("planned upgrade"));
    }

    @Test
    void publishDailyDoesNotBroadcastWhenNoRuleSubscribed()
    {
        // Even though channel 1 is enabled and returned by default routing, DAILY requires matchedRule=true.
        when(router.route(any(AlertEvent.class)))
            .thenReturn(new AlertRouter.RouteResult(List.of(1L), AlertSeverity.P3, false));
        when(silenceService.findActiveFor("ALL", null, null, null)).thenReturn(Optional.empty());

        boolean created = dispatcher.publishDaily("2026-12-15", "每日汇总", "all green", Map.of());

        assertTrue(created);
        ArgumentCaptor<AlertEvent> eventCaptor = ArgumentCaptor.forClass(AlertEvent.class);
        verify(eventRepo).save(eventCaptor.capture());
        assertEquals(AlertEventStatus.RESOLVED, eventCaptor.getValue().getStatus());
        assertNotNull(eventCaptor.getValue().getResolvedAt());

        ArgumentCaptor<AlertDelivery> deliveryCaptor = ArgumentCaptor.forClass(AlertDelivery.class);
        verify(deliveryRepo).save(deliveryCaptor.capture());
        assertEquals(AlertDeliveryStatus.SKIPPED_NO_CHANNEL, deliveryCaptor.getValue().getStatus());
        assertTrue(deliveryCaptor.getValue().getResponseBody().contains("信息类事件未订阅"));
    }

    @Test
    void publishDailyDeliversWhenExplicitRuleMatches()
    {
        when(router.route(any(AlertEvent.class)))
            .thenReturn(new AlertRouter.RouteResult(List.of(2L), AlertSeverity.P3, true));
        when(silenceService.findActiveFor("ALL", null, null, null)).thenReturn(Optional.empty());
        when(channelRepo.findAllById(List.of(2L))).thenReturn(List.of(channel(2L, "daily-digest", true)));

        dispatcher.publishDaily("2026-12-15", "每日汇总", "all green", Map.of("date", "2026-12-15"));

        ArgumentCaptor<AlertDelivery> deliveryCaptor = ArgumentCaptor.forClass(AlertDelivery.class);
        verify(deliveryRepo).save(deliveryCaptor.capture());
        assertEquals(AlertDeliveryStatus.PENDING, deliveryCaptor.getValue().getStatus());
        assertEquals(2L, deliveryCaptor.getValue().getChannelId());
    }

    @Test
    void publishCollectionRecoveryNotifiesOnlyEnabledChannelsFromOriginalFailure()
    {
        AlertEvent failure = new AlertEvent();
        failure.setId(80L);
        failure.setEventKey("COLLECT_FAILURE:TABLE:42");
        failure.setStatus(AlertEventStatus.FIRING);
        failure.setFirstSeen(Instant.parse("2026-12-15T01:00:00Z"));
        failure.setFireCount(3);

        when(eventRepo.findFirstByEventKeyAndStatusInOrderByIdDesc(eq("COLLECT_FAILURE:TABLE:42"), anyList()))
            .thenReturn(Optional.of(failure));
        when(deliveryRepo.findChannelIdsByEventId(eq(80L), anyList())).thenReturn(List.of(1L, 2L));
        AlertChannel ch1 = channel(1L, "active-ch", true);
        AlertChannel ch2Disabled = channel(2L, "disabled-ch", false);
        when(channelRepo.findAllById(List.of(1L, 2L))).thenReturn(List.of(ch1, ch2Disabled));
        when(channelRepo.findAllById(List.of(1L))).thenReturn(List.of(ch1));
        when(silenceService.findActiveFor("TABLE", "42", "crm", "orders")).thenReturn(Optional.empty());

        boolean recovered = dispatcher.publishCollectionRecovery(42L, "crm", "orders");

        assertTrue(recovered);
        assertEquals(AlertEventStatus.RESOLVED, failure.getStatus());
        assertNotNull(failure.getResolvedAt());

        ArgumentCaptor<AlertDelivery> deliveryCaptor = ArgumentCaptor.forClass(AlertDelivery.class);
        verify(deliveryRepo, times(1)).save(deliveryCaptor.capture());
        assertEquals(1L, deliveryCaptor.getValue().getChannelId());
        assertEquals(AlertDeliveryStatus.PENDING, deliveryCaptor.getValue().getStatus());
    }

    @Test
    void resolveOpenScheduleEventsHonorsPrefixAndKeepKeys()
    {
        AlertEvent toClose = new AlertEvent();
        toClose.setId(1L);
        toClose.setEventKey("SCHEDULE:DAY_CUT:HARD_FAIL");
        toClose.setStatus(AlertEventStatus.FIRING);

        AlertEvent toKeep = new AlertEvent();
        toKeep.setId(2L);
        toKeep.setEventKey("SCHEDULE:DAY_CUT:PARTIAL");
        toKeep.setStatus(AlertEventStatus.FIRING);

        AlertEvent unrelated = new AlertEvent();
        unrelated.setId(3L);
        unrelated.setEventKey("SCHEDULE:LIVENESS");
        unrelated.setStatus(AlertEventStatus.FIRING);

        when(eventRepo.findByEventTypeAndStatusIn(eq(AlertEventType.SCHEDULE.name()), anyList()))
            .thenReturn(List.of(toClose, toKeep, unrelated));

        List<AlertEvent> closed = dispatcher.resolveOpenScheduleEvents(
            "SCHEDULE:DAY_CUT:", Set.of("SCHEDULE:DAY_CUT:PARTIAL"));

        assertEquals(List.of(toClose), closed);
        assertEquals(AlertEventStatus.RESOLVED, toClose.getStatus());
        assertEquals(AlertEventStatus.FIRING, toKeep.getStatus());
        assertEquals(AlertEventStatus.FIRING, unrelated.getStatus());
    }

    private AlertChannel channel(long id, String name, boolean enabled)
    {
        AlertChannel ch = new AlertChannel();
        ch.setId(id);
        ch.setName(name);
        ch.setEnabled(enabled);
        return ch;
    }
}
