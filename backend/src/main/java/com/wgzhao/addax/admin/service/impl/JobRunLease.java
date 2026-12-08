package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.service.EtlJobQueueService;
import com.wgzhao.addax.admin.utils.ProcessGuard;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Ownership heartbeat for one queue row.
 *
 * <p>Renewal is what keeps the row ours. When it fails definitively (the row was released and
 * possibly reclaimed) or repeatedly (the database is unreachable), the run is fenced: it never
 * writes table state, and its addax process is destroyed before the lease can expire, so the
 * next owner of the row cannot overlap with it.</p>
 */
@Slf4j
final class JobRunLease
{
    // The lease is the ownership fence: a running row may only be re-dispatched after its lease
    // expires, and the owner renews it every RENEW_INTERVAL_SECONDS. Keeping the lease short bounds
    // crash recovery; keeping it longer than the renewal interval tolerates brief DB/GC stalls.
    static final int DEFAULT_LEASE_SECONDS = 120;
    // Provisional lease granted at claim time, before delivery is confirmed. A job whose assignment
    // message is lost (master crash between claim and publish, dead subscription, reconnect gap) is
    // recovered by the lease sweep instead of stranding. The worker extends it to DEFAULT_LEASE_SECONDS
    // at execution start; the gap between the two values is what lets releaseClaim() distinguish an
    // undelivered claim from one the worker already confirmed.
    static final int CLAIM_LEASE_SECONDS = 60;
    static final int RELEASE_GUARD_SECONDS = DEFAULT_LEASE_SECONDS - 30;
    static final int RENEW_INTERVAL_SECONDS = 20;
    // Conservative fencing: if ownership cannot be confirmed for three consecutive renewals
    // (database down, network partition), kill the local addax process. This happens well before
    // the lease expires, so no successor can start while the old process is still writing.
    static final int RENEW_FAILURE_TOLERANCE = 3;
    static final int LEASE_SWEEP_INTERVAL_SECONDS = 10;

    static final Settings DEFAULT_SETTINGS =
        new Settings(DEFAULT_LEASE_SECONDS, RENEW_INTERVAL_SECONDS, RENEW_FAILURE_TOLERANCE);

    /**
     * The duplicate-prevention guarantee depends on these relations. They live in two classes
     * (the lease policy and the process wrapper), so a tuning change must fail at startup instead
     * of silently opening a window where a successor can claim a row before the old process is dead.
     */
    static void validatePolicy()
    {
        if (CLAIM_LEASE_SECONDS >= DEFAULT_LEASE_SECONDS || RELEASE_GUARD_SECONDS <= CLAIM_LEASE_SECONDS) {
            throw new IllegalStateException("Invalid lease policy: a provisional claim must be "
                + "distinguishable from a confirmed one (claim=" + CLAIM_LEASE_SECONDS
                + "s, confirmed=" + DEFAULT_LEASE_SECONDS + "s, releaseGuard=" + RELEASE_GUARD_SECONDS + "s)");
        }
        if (RENEW_INTERVAL_SECONDS * RENEW_FAILURE_TOLERANCE >= ProcessGuard.LEASE_FRESHNESS_SECONDS) {
            throw new IllegalStateException("Invalid lease policy: Java fence ("
                + (RENEW_INTERVAL_SECONDS * RENEW_FAILURE_TOLERANCE) + "s) must fire before the wrapper "
                + "kills a stale run (" + ProcessGuard.LEASE_FRESHNESS_SECONDS + "s)");
        }
        if (ProcessGuard.LEASE_FRESHNESS_SECONDS >= DEFAULT_LEASE_SECONDS) {
            throw new IllegalStateException("Invalid lease policy: the wrapper stale threshold ("
                + ProcessGuard.LEASE_FRESHNESS_SECONDS + "s) must be below the lease ("
                + DEFAULT_LEASE_SECONDS + "s)");
        }
        log.info("Lease policy: claim={}s confirmed={}s renew={}s fenceAfter={}s wrapperStale={}s sweep={}s",
            CLAIM_LEASE_SECONDS, DEFAULT_LEASE_SECONDS, RENEW_INTERVAL_SECONDS,
            RENEW_INTERVAL_SECONDS * RENEW_FAILURE_TOLERANCE, ProcessGuard.LEASE_FRESHNESS_SECONDS,
            LEASE_SWEEP_INTERVAL_SECONDS);
    }

    /** Timing is owned by the lease policy so startup validation and runtime agree. */
    record Settings(int leaseSeconds, int renewIntervalSeconds, int failureTolerance)
    {
    }

    private final long jobId;
    private final String ownerInstanceId;
    private final EtlJobQueueService queue;
    private final ScheduledExecutorService scheduler;
    private final Settings settings;
    private final Path leaseFile;
    private final AtomicReference<String> fenceReason = new AtomicReference<>();
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private volatile ScheduledFuture<?> renewer;
    // Set once the process has exited and we are about to write the terminal queue state.
    // A renewal that races that write must not fence a run that just finished successfully.
    private volatile boolean done;

    JobRunLease(long jobId, String ownerInstanceId, EtlJobQueueService queue,
        ScheduledExecutorService scheduler, Settings settings) throws IOException
    {
        this.jobId = jobId;
        this.ownerInstanceId = ownerInstanceId;
        this.queue = queue;
        this.scheduler = scheduler;
        this.settings = settings;
        this.leaseFile = ProcessGuard.newLeaseFile(jobId);
        // The wrapper must see a fresh heartbeat before it starts the child.
        ProcessGuard.touchLease(leaseFile);
    }

    void start()
    {
        renewer = scheduler.scheduleAtFixedRate(this::renew,
            settings.renewIntervalSeconds(), settings.renewIntervalSeconds(), TimeUnit.SECONDS);
    }

    String fenceReason()
    {
        return fenceReason.get();
    }

    Path leaseFile()
    {
        return leaseFile;
    }

    private void renew()
    {
        if (done || fenceReason.get() != null) {
            return;
        }
        try {
            if (!queue.renewLease(jobId, ownerInstanceId, settings.leaseSeconds())) {
                if (!done) {
                    fence("queue row is no longer owned by " + ownerInstanceId);
                }
                return;
            }
            if (done) {
                return;
            }
            ProcessGuard.touchLease(leaseFile);
            consecutiveFailures.set(0);
        }
        catch (Exception e) {
            if (done) {
                return;
            }
            int failures = consecutiveFailures.incrementAndGet();
            if (failures >= settings.failureTolerance()) {
                fence("lease renewal failed " + failures + " times: " + e.getMessage());
            }
            else {
                log.warn("Lease renewal {}/{} failed for jobId={}: {}",
                    failures, settings.failureTolerance(), jobId, e.getMessage());
            }
        }
    }

    /**
     * Final ownership check before table state is written. Successful renewal also means the
     * wrapper's heartbeat file stays fresh while the process is finishing.
     */
    boolean stillOwned()
    {
        if (fenceReason.get() != null) {
            return false;
        }
        try {
            if (!queue.renewLease(jobId, ownerInstanceId, settings.leaseSeconds())) {
                fence("queue row is no longer owned by " + ownerInstanceId);
                return false;
            }
            ProcessGuard.touchLease(leaseFile);
            return true;
        }
        catch (Exception e) {
            fence("ownership check failed: " + e.getMessage());
            return false;
        }
    }

    /** The process finished; stop renewing while the terminal queue update is written. */
    void finish()
    {
        done = true;
        if (renewer != null) {
            renewer.cancel(false);
        }
    }

    void stop()
    {
        done = true;
        if (renewer != null) {
            renewer.cancel(false);
        }
        ProcessGuard.deleteLease(leaseFile);
    }

    private void fence(String reason)
    {
        if (fenceReason.compareAndSet(null, reason)) {
            log.warn("Fencing run of jobId={}: {}", jobId, reason);
        }
    }
}
