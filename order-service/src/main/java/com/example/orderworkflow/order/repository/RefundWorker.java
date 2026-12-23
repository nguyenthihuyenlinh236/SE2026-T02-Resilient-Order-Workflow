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
@org.springframework.context.annotation.Profile("(integration | test) & !prod & !production")
@ConditionalOnProperty(name="order.refund.enabled", havingValue="true")
final class RefundWorker implements SmartLifecycle {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(RefundWorker.class);
    private final RefundCaller caller;
    private final RefundTransport transport;
    private record Local(DurableRetryRepository.Owner owner, DurableRetryRepository.Awaited waiter) {}
    private final Map<UUID,Local> owners = new HashMap<>();
    private final java.util.Set<UUID> seen = new java.util.HashSet<>();
    private volatile ScheduledExecutorService executor;
    private UUID fence;
    private UUID cursor;

    RefundWorker(RefundCaller caller, RefundTransport transport) { this.caller=caller; this.transport=transport; }

    @Override public synchronized void start() {
        if (isRunning()) return;
        if (executor!=null && !executor.isTerminated()) {
            throw new IllegalStateException("Previous Refund executor still stopping");
        }
        var lane=Executors.newSingleThreadScheduledExecutor(r -> new Thread(r,"refund"));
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
                cursor=row.saga();
                var local=owners.get(cursor);
                RefundCaller.Work work;
                try {
                    work=caller.admit(row,local==null ? null : local.owner(),local==null ? null : local.waiter());
                } catch (RuntimeException failure) {
                    // A blocked aggregate must not starve the rest of this bounded page.
                    LOG.warn("Refund admission blocked saga={} failure={}",cursor,failure.getClass().getSimpleName());
                    continue;
                }
                if (work==null) {
                    owners.remove(cursor);
                    continue;
                }
                seen.add(cursor);
                owners.put(cursor,new Local(work.owner(),work.waiting()));
                if (work.started()!=null || work.terminal()) {
                    if (permit(lane)) caller.execute(work,transport);
                    return;
                }
            }
            if (rows.size()==32) return;
            owners.keySet().retainAll(seen);
            seen.clear();
            cursor=null;
            fence=null;
        } catch (RuntimeException failure) {
            LOG.warn("Technical Refund scan blocked step={} failure={}",cursor,failure.getClass().getSimpleName());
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
                if (!lane.awaitTermination(5,TimeUnit.SECONDS)) LOG.error("Refund shutdown timeout");
            }
        } catch (InterruptedException interrupted) {
            lane.shutdownNow();
            if (!lane.isTerminated()) LOG.warn("Refund shutdown interrupted before termination");
            Thread.currentThread().interrupt();
        }
    }
}
