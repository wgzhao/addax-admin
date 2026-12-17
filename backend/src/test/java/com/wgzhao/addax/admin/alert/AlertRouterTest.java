package com.wgzhao.addax.admin.alert;

import com.wgzhao.addax.admin.alert.model.AlertChannel;
import com.wgzhao.addax.admin.alert.model.AlertEvent;
import com.wgzhao.addax.admin.alert.model.AlertRule;
import com.wgzhao.addax.admin.alert.repo.AlertChannelRepo;
import com.wgzhao.addax.admin.alert.repo.AlertRuleRepo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AlertRouterTest
{
    private AlertRuleRepo ruleRepo;
    private AlertChannelRepo channelRepo;
    private AlertRouter router;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp()
    {
        ruleRepo = mock(AlertRuleRepo.class);
        channelRepo = mock(AlertChannelRepo.class);
        router = new AlertRouter(ruleRepo, channelRepo);
    }

    @Test
    void routeFallsBackToAllEnabledChannelsWhenNoRuleMatches()
    {
        when(channelRepo.findByEnabledTrueOrderByIdAsc()).thenReturn(List.of(channel(1L), channel(2L)));
        when(ruleRepo.findByEnabledTrueOrderByIdAsc()).thenReturn(List.of());

        AlertEvent event = event("COLLECT_FAILURE", "P2", "TABLE", "42", "crm", "orders");

        AlertRouter.RouteResult result = router.route(event);

        assertFalse(result.matchedRule());
        assertEquals(AlertSeverity.P2, result.severity());
        assertEquals(List.of(1L, 2L), result.channelIds());
    }

    @Test
    void routeMergesMatchedRulesFiltersDisabledChannelsAndSelectsMostSevere()
    {
        when(channelRepo.findByEnabledTrueOrderByIdAsc()).thenReturn(List.of(channel(1L), channel(3L)));

        AlertRule allRule = rule("COLLECT_FAILURE", "P3", "ALL", null, List.of(1L, 2L));
        AlertRule sourceRule = rule("COLLECT_FAILURE", "P1", "SOURCE", "CRM", List.of(3L, 1L));
        AlertRule otherType = rule("SYSTEM", "P1", "ALL", null, List.of(99L));
        when(ruleRepo.findByEnabledTrueOrderByIdAsc()).thenReturn(List.of(allRule, sourceRule, otherType));

        AlertEvent event = event("COLLECT_FAILURE", "P2", "TABLE", "42", "crm", "orders");

        AlertRouter.RouteResult result = router.route(event);

        assertTrue(result.matchedRule());
        // Most severe across matching rules wins (P1 over P3).
        assertEquals(AlertSeverity.P1, result.severity());
        // Channel 2 is disabled so omitted; channel 1 is deduplicated preserving order.
        assertEquals(List.of(1L, 3L), result.channelIds());
    }

    @Test
    void matchesSupportsSourceFallbackAndTableScopeVariants()
    {
        AlertRule sourceRule = rule("COLLECT_FAILURE", "P2", "SOURCE", "CoreDb", List.of(1L));
        AlertEvent sourceOnlyScope = event("COLLECT_FAILURE", "P2", "SOURCE", "coredb", null, null);
        assertTrue(router.matches(sourceRule, sourceOnlyScope));

        AlertEvent tableEvent = event("COLLECT_FAILURE", "P1", "TABLE", "55", "CoreDb", "Accounts");

        assertTrue(router.matches(rule("COLLECT_FAILURE", "P1", "TABLE", "55", List.of(1L)), tableEvent));
        assertTrue(router.matches(rule("COLLECT_FAILURE", "P1", "TABLE", "coredb.accounts", List.of(1L)), tableEvent));
        assertTrue(router.matches(rule("COLLECT_FAILURE", "P1", "TABLE", "ACCOUNTS", List.of(1L)), tableEvent));
        assertFalse(router.matches(rule("COLLECT_FAILURE", "P1", "TABLE", "other_db.accounts", List.of(1L)), tableEvent));
        assertFalse(router.matches(rule("COLLECT_FAILURE", "P1", "TABLE", null, List.of(1L)), tableEvent));
    }

    private AlertChannel channel(long id)
    {
        AlertChannel ch = new AlertChannel();
        ch.setId(id);
        ch.setName("ch-" + id);
        ch.setEnabled(true);
        return ch;
    }

    private AlertRule rule(String eventType, String severity, String scopeType, String scopeValue, List<Long> channelIds)
    {
        AlertRule r = new AlertRule();
        r.setEventType(eventType);
        r.setSeverity(severity);
        r.setScopeType(scopeType);
        r.setScopeValue(scopeValue);
        r.setChannelIds(channelIds);
        r.setEnabled(true);
        return r;
    }

    private AlertEvent event(String eventType, String severity, String scopeType, String scopeValue,
        String sourceDb, String sourceTable)
    {
        AlertEvent e = new AlertEvent();
        e.setEventType(eventType);
        e.setSeverity(severity);
        e.setScopeType(scopeType);
        e.setScopeValue(scopeValue);
        ObjectNode root = objectMapper.createObjectNode();
        ObjectNode data = objectMapper.createObjectNode();
        if (sourceDb != null) {
            data.put("sourceDb", sourceDb);
        }
        if (sourceTable != null) {
            data.put("sourceTable", sourceTable);
        }
        root.set("data", data);
        e.setPayload(root);
        return e;
    }
}
