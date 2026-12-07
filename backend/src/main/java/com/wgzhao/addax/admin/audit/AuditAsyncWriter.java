package com.wgzhao.addax.admin.audit;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded, asynchronous sink for the audit events that are written outside a business transaction
 * (rejected tokens, failed logins, denials). Those events are produced by unauthenticated traffic;
 * writing each one in its own transaction ties up a pooled connection per bad request, so a burst of
 * invalid tokens can starve the pool for every other request.
 *
 * <p>The queue is bounded on purpose: under sustained abuse the events that do not fit are dropped
 * and counted rather than letting an unbounded backlog exhaust the heap. Dropped events are logged
 * with enough detail for the security log to remain usable as evidence.
 */
@Component
@Slf4j
public class AuditAsyncWriter
{
    private static final int BATCH_SIZE = 200;
    private static final long POLL_MILLIS = 500;
    private static final long SHUTDOWN_DRAIN_MILLIS = 5000;
    private static final long RETRY_DELAY_MILLIS = 200;

    private final AuditWriter auditWriter;
    private final BlockingQueue<AuditEventData> queue;
    private final AtomicLong dropped = new AtomicLong();
    private final Thread worker;

    private volatile boolean running = true;

    public AuditAsyncWriter(
        AuditWriter auditWriter,
        @Value("${audit.async-queue-capacity:4096}") int capacity
    )
    {
        this.auditWriter = auditWriter;
        this.queue = new ArrayBlockingQueue<>(Math.max(16, capacity));
        this.worker = new Thread(this::drainLoop, "audit-writer");
        this.worker.setDaemon(true);
    }

    @PostConstruct
    public void start()
    {
        worker.start();
    }

    public void enqueue(AuditEventData event)
    {
        if (event == null || queue.offer(event)) {
            return;
        }
        long total = dropped.incrementAndGet();
        // 异常流量下每个事件都打一行会放大日志压力，这里只打首个和每 100 个。
        if (total == 1 || total % 100 == 0) {
            log.warn("Audit queue is full, dropped {} independent audit events so far (action={}, outcome={}, path={})",
                total, event.action(), event.outcome(), event.requestPath());
        }
    }

    public long droppedCount()
    {
        return dropped.get();
    }

    public int pendingCount()
    {
        return queue.size();
    }

    private void drainLoop()
    {
        List<AuditEventData> batch = new ArrayList<>(BATCH_SIZE);
        while (running || !queue.isEmpty()) {
            try {
                AuditEventData first = queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.add(first);
                queue.drainTo(batch, BATCH_SIZE - 1);
                flush(batch);
            }
            catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
            catch (Exception ex) {
                log.error("Audit batch write failed", ex);
            }
            finally {
                batch.clear();
            }
        }
        log.info("Audit writer stopped with {} pending, {} dropped", queue.size(), dropped.get());
    }

    private void flush(List<AuditEventData> batch)
    {
        try {
            auditWriter.writeBatch(batch);
        }
        catch (RuntimeException firstFailure) {
            // A transient database hiccup should not cost a whole batch of security events; one
            // retry covers the common case without blocking the drain thread indefinitely.
            try {
                Thread.sleep(RETRY_DELAY_MILLIS);
                auditWriter.writeBatch(batch);
            }
            catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw firstFailure;
            }
            catch (RuntimeException retryFailure) {
                log.error("Dropped {} audit events after a failed retry", batch.size(), retryFailure);
            }
        }
    }

    @PreDestroy
    public void stop()
    {
        running = false;
        try {
            worker.join(SHUTDOWN_DRAIN_MILLIS);
            if (worker.isAlive()) {
                log.warn("Audit writer did not drain within {}ms, {} events pending",
                    SHUTDOWN_DRAIN_MILLIS, queue.size());
            }
        }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
