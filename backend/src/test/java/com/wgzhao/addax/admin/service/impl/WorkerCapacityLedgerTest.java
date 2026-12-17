package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.redis.WorkerHeartbeatService.WorkerInfo;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerCapacityLedgerTest
{
    @Test
    void workerCapacityTracksGlobalAndPerSourceSlotsAndCleansEmptySourceKeys()
    {
        WorkerCapacity capacity = new WorkerCapacity();

        WorkerCapacity.Token t1 = capacity.reserve();
        capacity.countSource(t1, 7);
        WorkerCapacity.Token t2 = capacity.reserve();
        capacity.countSource(t2, 7);
        WorkerCapacity.Token t3 = capacity.reserve();

        assertEquals(3, capacity.running());
        assertEquals(2, capacity.sourceRunningCounters().get(7).get());

        assertEquals(2, capacity.release(t1));
        assertEquals(1, capacity.sourceRunningCounters().get(7).get());

        assertEquals(1, capacity.release(t2));
        // Zeroed per-source counters are removed so heartbeat maps stay compact.
        assertFalse(capacity.sourceRunningCounters().containsKey(7));

        assertEquals(0, capacity.release(t3));
        assertEquals(0, capacity.running());
    }

    @Test
    void ledgerAccountsForReservationsUntilNewerHeartbeatSupersedesThem()
    {
        Instant baseTime = Instant.now().minusSeconds(10);
        WorkerInfo initial = new WorkerInfo(
            "worker-1", "host-1", 3, 1, 4, 1.0, Map.of(7, 1), null, baseTime);
        WorkerCapacityLedger ledger = new WorkerCapacityLedger(initial);

        assertEquals(1, ledger.running());
        assertEquals(3, ledger.availableSlots());
        assertEquals(1, ledger.sourceRunning(7));

        // Reserve two jobs inside the same heartbeat window; available slots shrink immediately.
        ledger.reserve(7);
        ledger.reserve(8);
        assertEquals(3, ledger.running());
        assertEquals(1, ledger.availableSlots());
        assertEquals(2, ledger.sourceRunning(7));
        assertEquals(1, ledger.sourceRunning(8));
        assertEquals(Map.of(7, 2, 8, 1), ledger.sourceRunningSnapshot());

        // Stale or equal heartbeat timestamp must be ignored so reservations are not prematurely dropped.
        WorkerInfo stale = new WorkerInfo(
            "worker-1", "host-1", 4, 0, 4, 1.0, Map.of(), null, baseTime);
        ledger.reconcile(stale);
        assertEquals(3, ledger.running());
        assertEquals(1, ledger.availableSlots());

        // A heartbeat strictly after the reservations absorbs them and avoids double-counting.
        Instant newerTime = Instant.now().plusSeconds(5);
        WorkerInfo refreshed = new WorkerInfo(
            "worker-1", "host-1", 2, 2, 4, 1.0, Map.of(7, 1, 8, 1), null, newerTime);
        ledger.reconcile(refreshed);
        assertEquals(2, ledger.running());
        assertEquals(2, ledger.availableSlots());
        assertEquals(1, ledger.sourceRunning(7));
        assertEquals(1, ledger.sourceRunning(8));
    }

    @Test
    void ledgerClampsAvailableSlotsAtZeroWhenOverSubscribed()
    {
        Instant now = Instant.now();
        WorkerInfo full = new WorkerInfo(
            "worker-2", "host-2", 0, 2, 2, 1.0, Map.of(), null, now);
        WorkerCapacityLedger ledger = new WorkerCapacityLedger(full);

        ledger.reserve(null);

        assertEquals(3, ledger.running());
        assertEquals(0, ledger.availableSlots());
        assertTrue(ledger.sourceRunningSnapshot().isEmpty());
    }
}
