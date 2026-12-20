package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiringCursor;
import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiryCandidate;
import com.example.orderworkflow.order.repository.TtlTransactionBudget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

final class TtlLifecycleWorker implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(TtlLifecycleWorker.class);
    private final Object admission = new Object();
    private final TtlCandidateScanner pending;
    private final ExpiringCandidateScanner expiring;
    private final ExpiryCompensationContinuation initial;
    private final ExpiryTakeoverContinuation takeover;
    private final TtlTransactionBudget budget;
    private final int pageSize;
    private final Duration interval;
    private final Duration drain;
    private final Lanes lanes = new Lanes();
    private ScheduledThreadPoolExecutor executor;
    private ScheduledFuture<?> future;
    private boolean running;

    private static final class Sweep<C> {
        C cursor;
        OffsetDateTime cutoff;

        void reset() {
            cursor = null;
            cutoff = null;
        }
    }

    private static final class Lanes {
        final Sweep<ExpiryCandidate> pending = new Sweep<>();
        final Sweep<ExpiringCursor> expiring = new Sweep<>();
        boolean pendingNext = true;
    }

    TtlLifecycleWorker(TtlCandidateScanner pending, ExpiringCandidateScanner expiring,
            ExpiryCompensationContinuation initial, ExpiryTakeoverContinuation takeover,
            TtlTransactionBudget budget, int pageSize, Duration interval, Duration drain) {
        this.pending = pending;
        this.expiring = expiring;
        this.initial = initial;
        this.takeover = takeover;
        this.budget = budget;
        this.pageSize = pageSize;
        this.interval = interval;
        this.drain = drain;
    }

    @Override
    public void start() {
        synchronized (admission) {
            if (running) return;
            if (executor != null && !executor.isTerminated()) {
                throw new IllegalStateException("Previous TTL lifecycle worker is still draining");
            }
            executor = new ScheduledThreadPoolExecutor(1, task -> {
                var thread = new Thread(task, "order-ttl-lifecycle");
                thread.setDaemon(true);
                return thread;
            });
            running = true;
            future = executor.scheduleWithFixedDelay(() -> tick(lanes), interval.toMillis(),
                    interval.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    private void tick(Lanes lanes) {
        if (!admit()) return;
        boolean pendingTurn = lanes.pendingNext;
        lanes.pendingNext = !pendingTurn;
        try {
            if (pendingTurn) {
                var sweep = lanes.pending;
                var page = budget.run(() -> pending.scanSweep(pageSize, sweep.cursor, sweep.cutoff));
                process(sweep, page.cutoff(), page.candidates(), Function.identity(), initial::run);
            } else {
                var sweep = lanes.expiring;
                var page = budget.run(() -> expiring.scan(pageSize, sweep.cursor, sweep.cutoff));
                process(sweep, page.cutoff(), page.candidates(), candidate -> candidate.cursor(),
                        candidate -> takeover.run(candidate.cursor().orderId(), candidate.token(), candidate.generation()));
            }
        } catch (RuntimeException failure) {
            LOG.warn("TTL {} page failed ({})", pendingTurn ? "PENDING" : "EXPIRING",
                    failure.getClass().getSimpleName());
        }
    }

    private <C, R> void process(Sweep<C> sweep, OffsetDateTime cutoff, List<R> page,
            Function<R, C> cursor, Consumer<R> action) {
        sweep.cutoff = cutoff;
        for (R row : page) {
            if (!admit()) return;
            try {
                budget.run(() -> invoke(action, row));
            } catch (RuntimeException failure) {
                LOG.warn("TTL candidate failed ({})", failure.getClass().getSimpleName());
            } finally {
                sweep.cursor = cursor.apply(row);
            }
        }
        if (page.size() < pageSize) sweep.reset();
    }

    private static <R> Void invoke(Consumer<R> action, R row) {
        action.accept(row);
        return null;
    }

    private boolean admit() {
        synchronized (admission) {
            return running;
        }
    }

    @Override
    public void stop() {
        ScheduledThreadPoolExecutor stopped;
        synchronized (admission) {
            if (executor == null) return;
            running = false;
            future.cancel(false);
            stopped = executor;
            stopped.shutdown();
        }
        try {
            if (!stopped.awaitTermination(drain.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.error("TTL worker still draining after {} ms; overlapping restart refused", drain.toMillis());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOG.warn("TTL drain wait interrupted; worker termination has not been verified");
        }
    }

    @Override
    public boolean isRunning() {
        return admit();
    }
}
