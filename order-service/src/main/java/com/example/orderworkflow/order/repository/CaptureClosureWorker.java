package com.example.orderworkflow.order.repository;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="order.capture-closure.enabled", havingValue="true")
final class CaptureClosureWorker implements SmartLifecycle {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(CaptureClosureWorker.class);
    private final CaptureClosureCaller caller;
    private final Map<UUID,DurableRetryRepository.Owner> owners = new HashMap<>();
    private volatile ScheduledExecutorService executor;
    private UUID fence;
    private UUID cursor;

    CaptureClosureWorker(CaptureClosureCaller caller) { this.caller=caller; }

    @Override public synchronized void start() {
        if (isRunning()) return;
        if (executor!=null && !executor.isTerminated()) {
            throw new IllegalStateException("Previous Closure executor still stopping");
        }
        var lane=Executors.newSingleThreadScheduledExecutor(r -> new Thread(r,"capture-closure"));
        executor=lane;
        lane.scheduleWithFixedDelay(() -> scan(lane),0,5,TimeUnit.SECONDS);
    }

    // Grant one operation at a time under the same monitor as shutdown.
    // Already admitted calls may finish; never hold the monitor across JDBC or HTTP.
    private synchronized boolean permit(ScheduledExecutorService lane) {
        return executor==lane && !lane.isShutdown();
    }

    private void scan(ScheduledExecutorService lane) {
        try {
            if (!permit(lane)) return;
            if (fence==null) fence=caller.fence();
            if (fence==null || !permit(lane)) return;
            var rows=caller.page(cursor,fence);
            for (var row:rows) {
                if (!permit(lane)) return;
                if (row.lane()==null) {
                    cursor=row.id();
                    owners.remove(cursor);
                    continue;
                }
                // Single-thread admission. Only tokens returned to this worker can be reused.
                try {
                    var work=caller.admit(row,owners.remove(row.id()));
                    if (work!=null) {
                        owners.put(work.row().id(),work.owner());
                        // Leave an already committed start in-flight for canonical recovery.
                        if (permit(lane)) caller.send(work);
                        return;
                    }
                } finally {
                    cursor=row.id();
                }
            }
            cursor=null;
            fence=null;
        } catch (RuntimeException failure) {
            LOG.warn("Technical Closure scan blocked step={} failure={}",cursor,failure.getClass().getSimpleName());
        }
    }

    @Override public boolean isRunning() {
        var service=executor;
        return service!=null && !service.isShutdown();
    }

    @Override public void stop() {
        final ScheduledExecutorService lane;
        synchronized (this) {
            lane=executor;
            if (lane==null || lane.isTerminated()) return;
            lane.shutdown();
        }
        try {
            if (!lane.awaitTermination(20,TimeUnit.SECONDS)) {
                lane.shutdownNow();
                if (!lane.awaitTermination(5,TimeUnit.SECONDS)) LOG.error("Closure shutdown timeout");
            }
        } catch (InterruptedException interrupted) {
            lane.shutdownNow();
            if (!lane.isTerminated()) LOG.warn("Closure shutdown interrupted before termination");
            Thread.currentThread().interrupt();
        }
    }
}
