package com.creed.simple.audit;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.client.HttpClientErrorException;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Takes events off the request threads and stores them in batches, so a slow or absent store never slows an API call.
 * The price: events wait in memory (up to {@code flush-interval}, longer while the store is away) and are lost if the
 * process is killed; a normal shutdown flushes. A full queue drops the newest and says how many.
 */
@Slf4j
public class AuditEventRecorder {

    private final AuditEventClient client;
    private final int batchSize;
    private final BlockingQueue<AuditEvent> queue;
    private final AtomicLong dropped = new AtomicLong();
    private final ScheduledExecutorService flusher = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("audit-event-flusher").daemon().factory());

    /** Taken off the queue but not stored yet; flusher thread only (and {@link #close} once that has stopped). */
    private List<AuditEvent> batch = new ArrayList<>();

    public AuditEventRecorder(AuditEventClient client, AuditEventProperties.Capture settings) {
        this.client = client;
        this.batchSize = settings.batchSize();
        this.queue = new ArrayBlockingQueue<>(settings.queueCapacity());
        long interval = settings.flushInterval().toMillis();
        flusher.scheduleWithFixedDelay(this::flush, interval, interval, TimeUnit.MILLISECONDS);
    }

    public void record(AuditEvent event) {
        if (!queue.offer(event)) {
            dropped.incrementAndGet();
        }
    }

    private void flush() {
        try {
            long lost = dropped.getAndSet(0);
            if (lost > 0) {
                log.error("audit events LOST: {} dropped, the queue was full (creed.audit-event.capture.queue-capacity)", lost);
            }
            while (true) {
                if (batch.isEmpty() && queue.drainTo(batch, batchSize) == 0) {
                    return;
                }
                try {
                    client.store(batch);
                } catch (HttpClientErrorException e) {
                    // the store refuses this batch and always will: repeating it would block every later one
                    log.error("audit events LOST: the store refused a batch of {}: {}", batch.size(), e.getMessage());
                }
                batch = new ArrayList<>();
            }
        } catch (Exception e) { // an exception would end the schedule
            log.warn("audit events not stored, {} waiting, next try follows: {}", batch.size() + queue.size(), e.toString());
        }
    }

    /** After the web server has stopped (bean destruction follows the lifecycle beans): nothing is recorded any more. */
    public void close() throws InterruptedException {
        flusher.shutdown();
        flusher.awaitTermination(10, TimeUnit.SECONDS);
        flush();
        int left = batch.size() + queue.size();
        if (left > 0) {
            log.error("audit events LOST: {} not stored at shutdown", left);
        }
    }
}
