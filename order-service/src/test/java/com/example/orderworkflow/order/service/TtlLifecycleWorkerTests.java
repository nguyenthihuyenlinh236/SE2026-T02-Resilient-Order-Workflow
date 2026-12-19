package com.example.orderworkflow.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiryCandidate;
import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiringCandidate;
import com.example.orderworkflow.order.repository.OrderStateRepository.ExpiringCursor;
import com.example.orderworkflow.order.repository.TtlTransactionBudget;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class TtlLifecycleWorkerTests {
    private final TtlCandidateScanner pending = mock(TtlCandidateScanner.class);
    private final ExpiringCandidateScanner expiring = mock(ExpiringCandidateScanner.class);
    private final ExpiryCompensationContinuation initial = mock(ExpiryCompensationContinuation.class);
    private final ExpiryTakeoverContinuation takeover = mock(ExpiryTakeoverContinuation.class);
    private final OffsetDateTime cutoff = OffsetDateTime.parse("2026-12-19T00:00:00Z");

    @Test
    void configurationIsDefaultOffAndRejectsAnOversizedPage() {
        var context = new ApplicationContextRunner()
                .withInitializer(c -> c.getBeanFactory().setConversionService(
                        org.springframework.boot.convert.ApplicationConversionService.getSharedInstance()))
                .withUserConfiguration(TtlLifecycleConfiguration.class)
                .withBean(TtlCandidateScanner.class, () -> pending)
                .withBean(ExpiringCandidateScanner.class, () -> expiring)
                .withBean(ExpiryCompensationContinuation.class, () -> initial)
                .withBean(ExpiryTakeoverContinuation.class, () -> takeover);
        context.run(c -> assertThat(c).doesNotHaveBean(TtlLifecycleWorker.class));
        context.withPropertyValues("order.ttl-lifecycle.enabled=true", "order.ttl-lifecycle.page-size=21")
                .run(c -> {
                    assertThat(c).hasFailed();
                    assertThat(c.getStartupFailure()).hasRootCauseMessage("Invalid isolated TTL lifecycle configuration");
                });
        context.withPropertyValues("order.ttl-lifecycle.enabled=true")
                .run(c -> assertThat(c).hasSingleBean(TtlLifecycleWorker.class));
    }

    @Test
    void alternatesAfterScanFailureAndContinuesPastFailedCandidate() throws Exception {
        var trace = new CopyOnWriteArrayList<String>();
        var done = new CountDownLatch(1);
        var a = new ExpiryCandidate(cutoff, "a");
        var b = new ExpiryCandidate(cutoff, "b");
        var c = new ExpiringCandidate(new ExpiringCursor(cutoff, "c"), UUID.randomUUID(), 7);
        when(pending.scanSweep(2, null, null)).thenAnswer(call -> {
            trace.add("pending");
            return new TtlCandidateScanner.SweepPage(cutoff, List.of(a, b));
        });
        when(pending.scanSweep(2, b, cutoff)).thenAnswer(call -> {
            trace.add("pending-next");
            return new TtlCandidateScanner.SweepPage(cutoff, List.of());
        });
        when(expiring.scan(2, null, null)).thenAnswer(call -> {
            trace.add("expiring-failure");
            throw new IllegalStateException("scan");
        }).thenAnswer(call -> new ExpiringCandidateScanner.Page(cutoff, List.of(c)));
        when(initial.run(a)).thenAnswer(call -> {
            trace.add("a-failure");
            throw new IllegalStateException("candidate");
        });
        when(initial.run(b)).thenAnswer(call -> {
            trace.add("b");
            return Optional.empty();
        });
        when(takeover.run(c.cursor().orderId(), c.token(), c.generation())).thenAnswer(call -> {
            trace.add("c-exact");
            done.countDown();
            return Optional.empty();
        });
        var worker = worker(Duration.ofSeconds(2));
        worker.start();
        try {
            assertThat(done.await(4, TimeUnit.SECONDS)).isTrue();
        } finally {
            worker.stop();
        }
        assertThat(trace).startsWith("pending", "a-failure", "b", "expiring-failure", "pending-next", "c-exact");
    }

    @Test
    void drainsAdmittedCandidateAndRefusesRestartWhileItSurvives() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var a = new ExpiryCandidate(cutoff, "a");
        var b = new ExpiryCandidate(cutoff, "b");
        when(pending.scanSweep(2, null, null)).thenReturn(new TtlCandidateScanner.SweepPage(cutoff, List.of(a, b)));
        when(initial.run(eq(a))).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test did not release candidate");
            return Optional.empty();
        });
        when(initial.run(eq(b))).thenThrow(new AssertionError("candidate admitted after stop"));
        var worker = worker(Duration.ofMillis(30));
        worker.start();
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            worker.stop();
            assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class);
        } finally {
            release.countDown();
            worker.stop();
        }
        org.mockito.Mockito.verify(initial, org.mockito.Mockito.never()).run(b);
        verifyNoInteractions(expiring, takeover);
    }

    @Test
    void isolatedFiveSecondDelayYieldsTenSecondSameLaneCadence() throws Exception {
        var times = new CopyOnWriteArrayList<Long>();
        var completed = new CountDownLatch(3);
        when(pending.scanSweep(2, null, null)).thenAnswer(call -> {
            times.add(System.nanoTime());
            completed.countDown();
            return new TtlCandidateScanner.SweepPage(cutoff, List.of());
        });
        when(expiring.scan(2, null, null)).thenAnswer(call -> {
            times.add(System.nanoTime());
            completed.countDown();
            return new ExpiringCandidateScanner.Page(cutoff, List.of());
        });
        var worker = new TtlLifecycleWorker(pending, expiring, initial, takeover,
                new TtlTransactionBudget(Duration.ofSeconds(5), Duration.ofSeconds(1)), 2,
                Duration.ofSeconds(5), Duration.ofSeconds(2));
        worker.start();
        try {
            assertThat(completed.await(21, TimeUnit.SECONDS)).isTrue();
        } finally {
            worker.stop();
        }
        assertThat(times).hasSize(3);
        long firstDelay = TimeUnit.NANOSECONDS.toMillis(times.get(1) - times.get(0));
        long sameLane = TimeUnit.NANOSECONDS.toMillis(times.get(2) - times.get(0));
        assertThat(firstDelay).isGreaterThanOrEqualTo(5000);
        assertThat(sameLane).isGreaterThanOrEqualTo(10000);
        System.out.println("TTL isolated fixed-delay tick: " + firstDelay + " ms; same lane: " + sameLane + " ms");
    }

    @Test
    void stopDuringScanDrainsOnlyScanAndDoesNotAdmitItsResults() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var a = new ExpiryCandidate(cutoff, "after-stop");
        when(pending.scanSweep(2, null, null)).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("scan was not released");
            return new TtlCandidateScanner.SweepPage(cutoff, List.of(a));
        });
        var worker = worker(Duration.ofSeconds(2));
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        worker.start();
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            long start = System.nanoTime();
            var stopping = executor.submit(() -> { worker.stop(); });
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(1)).until(() -> !worker.isRunning());
            assertThat(stopping.isDone()).isFalse();
            release.countDown();
            stopping.get(2, TimeUnit.SECONDS);
            System.out.println("TTL isolated scan stop/drain: "
                    + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) + " ms");
            verifyNoInteractions(initial, expiring, takeover);
        } finally {
            release.countDown();
            worker.stop();
            executor.shutdownNow();
        }
    }

    private TtlLifecycleWorker worker(Duration drain) {
        return new TtlLifecycleWorker(pending, expiring, initial, takeover,
                new TtlTransactionBudget(Duration.ofSeconds(5), Duration.ofSeconds(1)),
                2, Duration.ofMillis(40), drain);
    }
}
