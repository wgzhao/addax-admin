package com.wgzhao.addax.admin.alert;

import com.wgzhao.addax.admin.alert.dto.AlertSilenceDto;
import com.wgzhao.addax.admin.alert.dto.AlertSilenceRequest;
import com.wgzhao.addax.admin.alert.model.AlertSilence;
import com.wgzhao.addax.admin.alert.repo.AlertSilenceRepo;
import com.wgzhao.addax.admin.exception.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AlertSilenceServiceTest
{
    private AlertSilenceRepo silenceRepo;
    private AlertSilenceService service;

    @BeforeEach
    void setUp()
    {
        silenceRepo = mock(AlertSilenceRepo.class);
        service = new AlertSilenceService(silenceRepo);
    }

    @Test
    void createValidatesScopeWindowAndReasonBounds()
    {
        Instant start = Instant.parse("2026-12-17T10:00:00Z");
        Instant end = Instant.parse("2026-12-17T12:00:00Z");

        ApiException badScope = assertThrows(ApiException.class,
            () -> service.create(new AlertSilenceRequest("CLUSTER", "x", start, end, "maint"), "admin"));
        assertEquals(400, badScope.getCode());

        ApiException missingValue = assertThrows(ApiException.class,
            () -> service.create(new AlertSilenceRequest("SOURCE", "  ", start, end, "maint"), "admin"));
        assertEquals(400, missingValue.getCode());

        ApiException missingTime = assertThrows(ApiException.class,
            () -> service.create(new AlertSilenceRequest("ALL", null, null, end, "maint"), "admin"));
        assertEquals(400, missingTime.getCode());

        ApiException invertedWindow = assertThrows(ApiException.class,
            () -> service.create(new AlertSilenceRequest("ALL", null, end, start, "maint"), "admin"));
        assertEquals(400, invertedWindow.getCode());

        ApiException equalWindow = assertThrows(ApiException.class,
            () -> service.create(new AlertSilenceRequest("ALL", null, start, start, "maint"), "admin"));
        assertEquals(400, equalWindow.getCode());

        ApiException longReason = assertThrows(ApiException.class,
            () -> service.create(new AlertSilenceRequest("ALL", null, start, end, "r".repeat(256)), "admin"));
        assertEquals(400, longReason.getCode());
    }

    @Test
    void createNormalizesAllScopeAndComputesActiveFlag()
    {
        Instant activeStart = Instant.now().minusSeconds(600);
        Instant activeEnd = Instant.now().plusSeconds(600);

        AlertSilenceDto activeDto = service.create(
            new AlertSilenceRequest(" all ", "ignored-value", activeStart, activeEnd, "  maintenance  "),
            "alice"
        );

        assertEquals("ALL", activeDto.scopeType());
        assertNull(activeDto.scopeValue());
        assertEquals("maintenance", activeDto.reason());
        assertEquals("alice", activeDto.createdBy());
        assertTrue(activeDto.active());
        verify(silenceRepo).save(any(AlertSilence.class));

        Instant futureStart = Instant.now().plusSeconds(3600);
        Instant futureEnd = Instant.now().plusSeconds(7200);
        AlertSilenceDto futureDto = service.create(
            new AlertSilenceRequest("table", "crm.orders", futureStart, futureEnd, "   "),
            "bob"
        );
        assertEquals("TABLE", futureDto.scopeType());
        assertEquals("crm.orders", futureDto.scopeValue());
        assertNull(futureDto.reason());
        assertFalse(futureDto.active());
    }

    @Test
    void deleteThrowsNotFoundForMissingId()
    {
        when(silenceRepo.findById(99L)).thenReturn(Optional.empty());

        ApiException ex = assertThrows(ApiException.class, () -> service.delete(99L));
        assertEquals(404, ex.getCode());
    }

    @Test
    void findActiveForMatchesAllSourceAndTableForms()
    {
        AlertSilence sourceSilence = silence("SOURCE", "CRM");
        AlertSilence tableIdSilence = silence("TABLE", "77");
        AlertSilence qualifiedTableSilence = silence("TABLE", "erp.invoices");
        AlertSilence bareTableSilence = silence("TABLE", "ledger");
        when(silenceRepo.findActive(any(Instant.class)))
            .thenReturn(List.of(sourceSilence, tableIdSilence, qualifiedTableSilence, bareTableSilence));

        assertEquals(Optional.of(sourceSilence),
            service.findActiveFor("TABLE", "10", "crm", "users"));
        assertEquals(Optional.of(tableIdSilence),
            service.findActiveFor("TABLE", "77", "other", "other_tbl"));
        assertEquals(Optional.of(qualifiedTableSilence),
            service.findActiveFor("TABLE", "88", "ERP", "INVOICES"));
        assertEquals(Optional.of(bareTableSilence),
            service.findActiveFor("TABLE", "89", "fin", "LEDGER"));
        assertEquals(Optional.empty(),
            service.findActiveFor("TABLE", "90", "fin", "other_tbl"));

        AlertSilence globalSilence = silence("ALL", null);
        when(silenceRepo.findActive(any(Instant.class))).thenReturn(List.of(globalSilence));
        assertEquals(Optional.of(globalSilence),
            service.findActiveFor("TABLE", "90", "fin", "other_tbl"));
    }

    private AlertSilence silence(String scopeType, String scopeValue)
    {
        AlertSilence s = new AlertSilence();
        s.setScopeType(scopeType);
        s.setScopeValue(scopeValue);
        s.setStartsAt(Instant.now().minusSeconds(60));
        s.setEndsAt(Instant.now().plusSeconds(60));
        return s;
    }
}
