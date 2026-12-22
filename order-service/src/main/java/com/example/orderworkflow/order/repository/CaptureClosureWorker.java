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
        executor=Executors.newSingleThreadScheduledExecutor(r -> new Thread(r,"capture-closure"));
        executor.scheduleWithFixedDelay(this::scan,0,5,TimeUnit.SECONDS);
    }

    private void scan() {
        try {
            if (fence==null) fence=caller.fence();
            if (fence==null) return;
            var rows=caller.page(cursor,fence);
            for (var row:rows) {
                if (!isRunning()) return;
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
                        caller.send(work);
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

    @Override public synchronized void stop() {
        if (!isRunning()) return;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(20,TimeUnit.SECONDS)) {
                executor.shutdownNow();
                if (!executor.awaitTermination(5,TimeUnit.SECONDS)) LOG.error("Closure shutdown timeout");
            }
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
