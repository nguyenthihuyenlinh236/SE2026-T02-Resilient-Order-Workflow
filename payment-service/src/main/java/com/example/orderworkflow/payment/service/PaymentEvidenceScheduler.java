package com.example.orderworkflow.payment.service;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/** One fixed-delay task. Only the sender owns claims and retries. */
final class PaymentEvidenceScheduler implements SmartLifecycle, org.springframework.beans.factory.DisposableBean {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentEvidenceScheduler.class);
    private final PaymentEvidenceSender sender;
    private final PaymentDemoAdmissionCapability demo;
    private final Runnable verifyDatabase;
    private final Object admission = new Object();
    private ScheduledThreadPoolExecutor executor;
    private ScheduledFuture<?> task;
    private boolean running;
    private boolean starting;
    private boolean cancelStart;
    private boolean destroyed;
    private boolean escalated;
    private long stopAt;

    PaymentEvidenceScheduler(PaymentEvidenceSender sender, Runnable verifyDatabase) {
        this(sender, verifyDatabase, null);
    }

    PaymentEvidenceScheduler(PaymentEvidenceSender sender,
            Runnable verifyDatabase, PaymentDemoAdmissionCapability demo) {
        this.sender = sender;
        this.verifyDatabase = verifyDatabase;
        this.demo = demo;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    @Override
    public void start() {
        synchronized (admission) {
            if (destroyed) throw new IllegalStateException("Payment Evidence scheduler destroyed");
            if (running) return;
            if (starting || (executor != null && !executor.isTerminated())) {
                throw new IllegalStateException("Payment Evidence worker still starting or draining");
            }
            starting = true;
            cancelStart = false;
        }
        try {
            verifyDatabase.run();
            synchronized (admission) {
                if (cancelStart) return;
                var lane = new ScheduledThreadPoolExecutor(1, job -> {
                    var thread = new Thread(job, "payment-evidence-scheduler");
                    thread.setDaemon(true);
                    return thread;
                });
                lane.setRemoveOnCancelPolicy(true);
                lane.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
                try {
                    task = lane.scheduleWithFixedDelay(() -> poll(lane), 500, 500, TimeUnit.MILLISECONDS);
                    executor = lane;
                    escalated = false;
                    running = true;
                } catch (RuntimeException failure) {
                    lane.shutdownNow();
                    throw failure;
                }
            }
        } finally {
            synchronized (admission) {
                starting = false;
            }
        }
    }

    private void poll(ScheduledThreadPoolExecutor lane) {
        synchronized (admission) {
            if (!running || executor != lane) return;
            // This invocation is admitted. Stop drains it outside the monitor.
        }
        try {
            if (demo == null) {
                sender.runOnce();
            } else {
                sender.runDemoOnce(demo);
            }
        } catch (RuntimeException failure) {
            LOG.warn("Payment Evidence poll failed; durable state retained");
        }
    }

    @Override
    public boolean isRunning() {
        synchronized (admission) {
            // Spring must call stop even if an epoch is still verifying its database.
            return running || (starting && !cancelStart);
        }
    }

    @Override
    public void destroy() {
        synchronized (admission) {
            destroyed = true;
        }
        stop();
    }

    private void escalate(ScheduledThreadPoolExecutor lane) {
        synchronized (admission) {
            if (executor != lane || escalated || lane.isTerminated()) return;
            escalated = true;
        }
        lane.shutdownNow();
    }

    @Override
    public void stop(Runnable callback) {
        try {
            stop();
        } finally {
            callback.run();
        }
    }

    @Override
    public void stop() {
        ScheduledThreadPoolExecutor lane;
        long deadline;
        synchronized (admission) {
            cancelStart = true;
            lane = executor;
            if (lane == null || lane.isTerminated()) return;
            if (running) {
                running = false;
                stopAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                task.cancel(false);
                lane.shutdown();
            }
            deadline = stopAt;
        }
        try {
            if (!lane.awaitTermination(deadline - TimeUnit.SECONDS.toNanos(1) - System.nanoTime(),
                    TimeUnit.NANOSECONDS)) {
                escalate(lane);
                lane.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            }
        } catch (InterruptedException interrupted) {
            escalate(lane);
            Thread.currentThread().interrupt();
        }
        if (!lane.isTerminated()) LOG.warn("Payment Evidence worker has not terminated");
    }
}
