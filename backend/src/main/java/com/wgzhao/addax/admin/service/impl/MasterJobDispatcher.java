package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.model.EtlJobQueue;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService;
import com.wgzhao.addax.admin.service.EtlExecutionService;
import com.wgzhao.addax.admin.service.EtlJobQueueService;
import com.wgzhao.addax.admin.service.TableService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * Master-side job dispatcher and lease recovery coordinator.
 *
 * <p>Reads alive workers from heartbeats, tracks per-worker reservations between heartbeat
 * snapshots via {@link WorkerCapacityLedger}, selects target workers with Smooth Weighted Round
 * Robin (SWRR), enforces cluster-wide and per-worker source concurrency limits, atomically claims
 * DB queue rows under a provisional lease, and publishes assignments to each worker's Redis
 * channel.</p>
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class MasterJobDispatcher
{
    /** Redis channel prefix for task assignments: master -> worker. */
    static final String TASK_ASSIGN_CHANNEL_PREFIX = "addax:task:assign:";
    private static final int PENDING_JOB_PEEK_LIMIT = 200;

    private final WorkerHeartbeatService heartbeatService;
    private final EtlJobQueueService jobQueueService;
    private final TableService tableService;
    private final EtlExecutionService executionService;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;

    // Serializes every dispatch invocation: the periodic poll and async dispatches triggered by
    // job completions run on the same scheduler pool. Capacity check-then-reserve on the
    // per-worker ledger is only safe within a single dispatch pass.
    private final ReentrantLock dispatchLock = new ReentrantLock();
    // SWRR state: master-only, tracks accumulated weight per worker between dispatch cycles.
    private final ConcurrentHashMap<String, Double> swrrCurrentWeight = new ConcurrentHashMap<>();
    // Master-side worker capacity ledger between heartbeat snapshots.
    private final ConcurrentHashMap<String, WorkerCapacityLedger> workerLedgers = new ConcurrentHashMap<>();

    /** Clear in-memory SWRR and reservation bookkeeping on master role transitions. */
    public void resetState()
    {
        swrrCurrentWeight.clear();
        workerLedgers.clear();
    }

    /** Run one serialized master dispatch cycle. */
    public void dispatch()
    {
        dispatchLock.lock();
        try {
            dispatchLocked();
        }
        finally {
            dispatchLock.unlock();
        }
    }

    /**
     * Recover expired DB queue leases and fail any orphaned running executions.
     *
     * @return true if at least one expired lease was recovered and a dispatch cycle should follow
     */
    public boolean recoverExpiredLeases()
    {
        int recovered = jobQueueService.recoverExpiredLeases();
        // Requeued/terminal rows no longer have an owner, so their executions cannot still be
        // running. Close them here as well; a crash (no graceful shutdown) has no other hook.
        executionService.failOrphanedRunningExecutions();
        if (recovered > 0) {
            log.info("Recovered {} expired leases, triggering dispatch", recovered);
            return true;
        }
        return false;
    }

    /**
     * Master-only: read alive workers, assign pending jobs from DB queue via Redis pub/sub.
     * Callers must hold dispatchLock — capacity bookkeeping and SWRR state are not thread-safe.
     *
     * <p>Uses Smooth Weighted Round Robin (SWRR) to distribute tasks proportionally to worker weights.
     * Source-level concurrency is checked against worker.sourceRunning from the heartbeat plus
     * in-cycle reservations across all workers.</p>
     */
    private void dispatchLocked()
    {
        List<WorkerHeartbeatService.WorkerInfo> workers = heartbeatService.getAliveWorkers();
        if (workers.isEmpty()) {
            log.debug("No alive workers found, skipping dispatch");
            return;
        }

        // Ownership is never released from heartbeat absence. A heartbeat can disappear during a
        // Redis blip while the worker's addax processes keep writing; releasing that claim would
        // dispatch the same (tid, biz_date) to a second worker. Claims are recovered only when
        // their database lease expires (recoverExpiredLeases), and the lease renewer fences the
        // old process before that can happen.
        Set<String> currentWorkerIds = workers.stream()
            .map(WorkerHeartbeatService.WorkerInfo::instanceId)
            .collect(Collectors.toSet());

        // Clean up SWRR state for workers that are no longer alive.
        swrrCurrentWeight.keySet().retainAll(currentWorkerIds);
        // Evict capacity ledgers of dead workers too: instanceId embeds the host pid, so every
        // worker restart creates a new id and dead ledgers (with their reservation deque) would
        // otherwise leak on a long-lived master for the process lifetime.
        workerLedgers.keySet().retainAll(currentWorkerIds);

        // Reconcile the master's capacity ledger with the latest heartbeat snapshot.
        // The ledger is mutated on every successful assignment, so dispatch cycles do not
        // depend on heartbeat freshness alone.
        List<WorkerSlot> slots = workers.stream()
            .map(w -> {
                WorkerCapacityLedger ledger = workerLedgers.compute(w.instanceId(), (id, existing) -> {
                    if (existing == null) {
                        return new WorkerCapacityLedger(w);
                    }
                    existing.reconcile(w);
                    return existing;
                });
                return new WorkerSlot(ledger);
            })
            .collect(Collectors.toCollection(ArrayList::new));

        List<EtlJobQueue> pendingJobs = jobQueueService.peekPendingJobs(PENDING_JOB_PEEK_LIMIT);
        if (pendingJobs.isEmpty()) {
            return;
        }

        // Load the routing facts once per cycle. Evaluating a candidate for every worker used to
        // issue two point queries per (candidate, worker) pair, which at the 3s poll and 200
        // pending jobs turned a single dispatch pass into thousands of SQL statements.
        Set<Long> pendingTids = pendingJobs.stream()
            .map(EtlJobQueue::getTid)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
        Map<Long, Integer> tableSids = tableService.findTableSids(pendingTids);
        Map<Long, Integer> maxConcurrencyByTid = tableService.findMaxConcurrency(pendingTids);

        // Cluster-wide per-source running totals (heartbeat + in-cycle reservations across all
        // workers). Source maxConcurrency is a cluster-level guarantee: without this sum it is
        // silently multiplied by the number of workers.
        Map<Integer, Integer> clusterSourceRunning = new HashMap<>();
        for (WorkerSlot slot : slots) {
            slot.ledger.sourceRunningSnapshot().forEach((sid, count) -> clusterSourceRunning.merge(sid, count, Integer::sum));
        }

        Set<Long> consumedJobIds = new HashSet<>();
        Set<String> exhaustedWorkers = new HashSet<>();
        while (true) {
            Selection selection = selectWorkerSwrr(slots, exhaustedWorkers);
            if (selection == null) {
                return;
            }
            WorkerSlot selected = selection.slot();

            Optional<JobClaim> maybe = findClaimableJobForWorker(selected, pendingJobs, consumedJobIds,
                clusterSourceRunning, tableSids, maxConcurrencyByTid);
            if (maybe.isEmpty()) {
                // This turn assigned nothing, so it must not move the SWRR credit either.
                rollbackSelection(selection);
                exhaustedWorkers.add(selected.instanceId());
                continue;
            }

            JobClaim claim = maybe.get();
            EtlJobQueue job = claim.job();
            Integer trackedSid = claim.trackedSid();
            boolean settled = false;

            // Publish job to worker's channel
            try {
                String assignPayload = objectMapper.writeValueAsString(job);
                String channel = TASK_ASSIGN_CHANNEL_PREFIX + selected.instanceId();
                int runningBefore = selected.running();
                int sourceRunningBefore = trackedSid != null ? selected.sourceRunning(trackedSid) : -1;
                Long receivers = stringRedisTemplate.convertAndSend(channel, assignPayload);
                if (receivers == null || receivers == 0) {
                    // No subscriber heard us: the worker heartbeats but is not listening (boot-time
                    // subscription failure or reconnect gap). Its claim is released and the short
                    // provisional lease lets the lease sweep recover it even if this release races.
                    log.error("No listener on channel {} for job {} (tid={}, worker deaf) - releasing claim",
                        channel, job.getId(), job.getTid());
                    jobQueueService.releaseClaim(job.getId(), 2, selected.instanceId(),
                        JobRunLease.RELEASE_GUARD_SECONDS);
                    rollbackSelection(selection);
                    exhaustedWorkers.add(selected.instanceId());
                    continue;
                }
                commitSelection(selection);
                settled = true;
                selected.reserve(trackedSid);
                if (trackedSid != null) {
                    clusterSourceRunning.merge(trackedSid, 1, Integer::sum);
                }
                log.info("Assigned job {} (tid={}) to worker {} [source sid={} sourceRunning={} globalRunning={}/{}]",
                    job.getId(), job.getTid(), selected.instanceId(),
                    trackedSid != null ? String.valueOf(trackedSid) : "-",
                    trackedSid != null ? String.valueOf(sourceRunningBefore) : "-",
                    runningBefore, selected.concurrentLimit());
                selected.slots--;
                consumedJobIds.add(job.getId());
            }
            catch (Exception e) {
                log.error("Failed to publish task assignment for jobId={} to worker={}", job.getId(), selected.instanceId(), e);
                if (!settled) {
                    rollbackSelection(selection);
                    exhaustedWorkers.add(selected.instanceId());
                }
                consumedJobIds.add(job.getId());
                try {
                    jobQueueService.releaseClaim(job.getId(), 5, selected.instanceId(),
                        JobRunLease.RELEASE_GUARD_SECONDS);
                }
                catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * Find the first pending job that is still feasible for the selected worker and claim it atomically.
     */
    private Optional<JobClaim> findClaimableJobForWorker(WorkerSlot selected,
                                                         List<EtlJobQueue> candidates,
                                                         Set<Long> consumedJobIds,
                                                         Map<Integer, Integer> clusterSourceRunning,
                                                         Map<Long, Integer> tableSids,
                                                         Map<Long, Integer> maxConcurrencyByTid)
    {
        for (EtlJobQueue candidate : candidates) {
            long jobId = candidate.getId();
            if (consumedJobIds.contains(jobId)) {
                continue;
            }

            JobCheck check = assessJobForWorker(selected, candidate, clusterSourceRunning,
                tableSids, maxConcurrencyByTid);
            if (!check.assignable()) {
                continue;
            }

            // Claim with a provisional short lease: delivery is only confirmed when the worker
            // renews at execution start, after which the lease is extended to DEFAULT_LEASE_SECONDS.
            Optional<EtlJobQueue> claimed = jobQueueService.assignSpecificJobToWorker(
                jobId, selected.instanceId(), JobRunLease.CLAIM_LEASE_SECONDS);
            if (claimed.isPresent()) {
                consumedJobIds.add(jobId);
                return Optional.of(new JobClaim(claimed.get(), check.trackedSid()));
            }

            consumedJobIds.add(jobId);
        }

        return Optional.empty();
    }

    /**
     * Check whether the current worker ledger can still accept this job without claiming it first.
     */
    private JobCheck assessJobForWorker(WorkerSlot selected, EtlJobQueue job,
                                        Map<Integer, Integer> clusterSourceRunning,
                                        Map<Long, Integer> tableSids,
                                        Map<Long, Integer> maxConcurrencyByTid)
    {
        if (selected.running() >= selected.concurrentLimit()) {
            return new JobCheck(false, null);
        }

        // The maps were loaded once for the whole cycle from etl_table / the source view.
        Integer sid = tableSids.get(job.getTid());
        if (sid == null) {
            return new JobCheck(true, null);
        }

        Integer maxConcurrency = maxConcurrencyByTid.get(job.getTid());
        if (maxConcurrency == null || maxConcurrency <= 0) {
            return new JobCheck(true, null);
        }

        // Cluster-wide gate: source maxConcurrency bounds total concurrent pulls from the source
        // across ALL workers, so it must be checked against the cluster sum, not only this worker.
        if (clusterSourceRunning.getOrDefault(sid, 0) >= maxConcurrency) {
            return new JobCheck(false, null);
        }

        int effectiveLimit = Math.max(1, Math.min(
            (int) Math.floor(maxConcurrency * selected.weight()),
            selected.concurrentLimit()
        ));
        int workerSrcRunning = selected.sourceRunning(sid);
        if (workerSrcRunning >= effectiveLimit) {
            return new JobCheck(false, null);
        }

        return new JobCheck(true, sid);
    }

    /**
     * Smooth Weighted Round Robin selection.
     *
     * <p>A call only opens a provisional turn: every eligible worker has accumulated its weight
     * and one of them has been picked, but nothing is settled until the caller assigns a job and
     * calls {@link #commitSelection}. A turn that assigns nothing must be rolled back via
     * {@link #rollbackSelection} and that worker exhausted for the rest of the cycle.</p>
     *
     * <p>Credit must never move on blocked attempts. When a source sits at its cluster-wide
     * concurrency cap, every 3s dispatch cycle finds pending jobs it cannot assign; if those
     * attempts kept adding weight, the heavier worker ended each cycle with net-positive credit
     * while the lighter one lost ground, so all released slots went to the heavier node forever.</p>
     */
    private Selection selectWorkerSwrr(List<WorkerSlot> slots, Set<String> exhausted)
    {
        if (slots.isEmpty()) {
            return null;
        }

        Map<String, Double> added = new HashMap<>();
        for (WorkerSlot s : slots) {
            if (exhausted.contains(s.instanceId())) {
                continue;
            }
            added.merge(s.instanceId(), s.weight(), Double::sum);
        }
        if (added.isEmpty()) {
            return null;
        }
        added.forEach((id, weight) -> swrrCurrentWeight.merge(id, weight, Double::sum));

        // Select the worker with the highest accumulated weight that has a free slot.
        WorkerSlot selected = null;
        double maxCw = Double.NEGATIVE_INFINITY;
        for (WorkerSlot s : slots) {
            if (s.slots <= 0 || exhausted.contains(s.instanceId())) {
                continue;
            }
            double cw = swrrCurrentWeight.getOrDefault(s.instanceId(), 0.0);
            if (cw > maxCw) {
                maxCw = cw;
                selected = s;
            }
        }

        if (selected == null) {
            rollbackSelection(added);
            return null;
        }

        double totalWeight = added.values().stream().mapToDouble(Double::doubleValue).sum();
        return new Selection(selected, added, totalWeight);
    }

    /** Settle a turn that actually assigned a job: the winner pays the full weight of the round. */
    private void commitSelection(Selection selection)
    {
        swrrCurrentWeight.merge(selection.slot().instanceId(), -selection.totalWeight(), Double::sum);
    }

    private void rollbackSelection(Selection selection)
    {
        rollbackSelection(selection.added());
    }

    private void rollbackSelection(Map<String, Double> added)
    {
        added.forEach((id, weight) -> swrrCurrentWeight.merge(id, -weight, Double::sum));
    }

    private record Selection(WorkerSlot slot, Map<String, Double> added, double totalWeight)
    {
    }

    private record JobClaim(EtlJobQueue job, Integer trackedSid)
    {
    }

    private record JobCheck(boolean assignable, Integer trackedSid)
    {
    }
}
