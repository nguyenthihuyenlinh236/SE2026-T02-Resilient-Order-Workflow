package com.example.orderworkflow.inventory.service;

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

final class InventoryEvidenceDeliveryWorker implements SmartLifecycle {
    static final long SHUTDOWN_SECONDS = 7;
    private static final Logger LOG = LoggerFactory.getLogger(InventoryEvidenceDeliveryWorker.class);
    private final Object lock = new Object();
    private final Runnable verifyAdmission;
    private final Runnable deliver;
    private ScheduledThreadPoolExecutor executor;
    private boolean starting;
    private boolean running;
    private boolean stopping;
    private boolean interruptedExecutor;
    private long grace;
    private long deadline;

    InventoryEvidenceDeliveryWorker(Runnable verifyAdmission, Runnable deliver) {
        this.verifyAdmission = verifyAdmission;
        this.deliver = deliver;
    }

    @Override
    public void start() {
        synchronized (lock) {
            if (running || starting || (executor != null && !executor.isTerminated())) return;
            starting = true;
            stopping = false;
        }
        try {
            verifyAdmission.run();
            synchronized (lock) {
                if (stopping) return;
                executor = new ScheduledThreadPoolExecutor(1, task -> {
                    var thread = new Thread(task, "inventory-evidence-delivery");
                    thread.setDaemon(true);
                    return thread;
                });
                executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
                executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
                interruptedExecutor = false;
                running = true;
                var epoch = executor;
                epoch.scheduleWithFixedDelay(() -> tick(epoch), 0, 1, TimeUnit.SECONDS);
            }
        } finally {
            synchronized (lock) {
                starting = false;
            }
        }
    }

    private void tick(ScheduledThreadPoolExecutor epoch) {
        synchronized (lock) {
            if (!running || executor != epoch) return;
        }
        try {
            deliver.run();
        } catch (RuntimeException failure) {
            LOG.warn("Inventory Evidence tick failed ({})", failure.getClass().getSimpleName());
        }
    }

    @Override
    public boolean isRunning() {
        synchronized (lock) {
            return running || starting || (executor != null && !executor.isTerminated());
        }
    }

    @Override
    public void stop() {
        stop(() -> {});
    }

    @Override
    public void stop(Runnable callback) {
        try {
            drain();
        } finally {
            callback.run();
        }
    }

    private void drain() {
        ScheduledThreadPoolExecutor epoch;
        long gracefulUntil;
        long waitUntil;
        synchronized (lock) {
            stopping = true;
            epoch = executor;
            if (running) {
                running = false;
                long now = System.nanoTime();
                grace = now + TimeUnit.SECONDS.toNanos(6);
                deadline = now + TimeUnit.SECONDS.toNanos(SHUTDOWN_SECONDS);
                epoch.shutdown();
            }
            gracefulUntil = grace;
            waitUntil = deadline;
        }
        if (epoch == null) return;
        try {
            if (await(epoch, gracefulUntil)) return;
            synchronized (lock) {
                if (executor == epoch && !interruptedExecutor && !epoch.isTerminated()) {
                    interruptedExecutor = true;
                    epoch.shutdownNow();
                }
            }
            if (!await(epoch, waitUntil)) LOG.warn("Inventory Evidence worker did not terminate within shutdown budget");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean await(ScheduledThreadPoolExecutor epoch, long until) throws InterruptedException {
        return epoch.awaitTermination(Math.max(0L, until - System.nanoTime()), TimeUnit.NANOSECONDS);
    }
}
