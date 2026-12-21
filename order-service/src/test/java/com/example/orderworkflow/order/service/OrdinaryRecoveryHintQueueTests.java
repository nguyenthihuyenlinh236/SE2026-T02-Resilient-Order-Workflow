package com.example.orderworkflow.order.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryCandidate;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryCursor;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryDisposition;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryResult;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class OrdinaryRecoveryHintQueueTests {
    private static final Duration FALLBACK = Duration.ofSeconds(5);
    private static final Duration BUDGET = Duration.ofSeconds(1);
    private final AtomicLong clock = new AtomicLong();
    private final OrdinaryRecoveryDiscovery source = mock(OrdinaryRecoveryDiscovery.class);
    private final List<RecoveryCandidate> admitted = new ArrayList<>();

    @Test
    void fullFutureQueueResumesBeforeUnretainedKeyWithinSameFence() {
        var queue = singleFutureSlot();
        when(source.fence()).thenReturn(id(6));
        when(source.chunk(null, id(6), 2)).thenReturn(List.of(future(1, 4), future(2, 1)));
        when(source.chunk(id(1), id(6), 2)).thenReturn(List.of(ready(2), skip(3)));
        when(source.chunk(id(3), id(6), 2)).thenReturn(List.of(skip(4), skip(5)));
        when(source.chunk(id(5), id(6), 2)).thenReturn(List.of(skip(6)));

        tick(queue);
        assertThat(admitted).isEmpty();
        verify(source).chunk(null, id(6), 2);
        verify(source).fence();
        verifyNoMoreInteractions(source);

        clock.set(Duration.ofSeconds(4).toNanos());
        queue.execute(() -> true, false, FALLBACK, this::admit, c -> {});
        assertThat(admitted).containsExactly(candidate(1));
        clock.set(FALLBACK.toNanos());
        tick(queue);
        verify(source).chunk(id(1), id(6), 2);
        verify(source).chunk(id(3), id(6), 2);
        assertThat(admitted).containsExactly(candidate(1), candidate(2));
        tick(queue);
        verify(source).chunk(id(5), id(6), 2);
        verify(source).fence();
        verifyNoMoreInteractions(source);
        assertThat(admitted).containsExactly(candidate(1), candidate(2));
    }

    @Test
    void fullFutureQueueStillClassifiesCachedAndOutOfWindowHints() {
        var queue = singleFutureSlot();
        when(source.fence()).thenReturn(id(4));
        when(source.chunk(null, id(4), 2)).thenReturn(List.of(future(1, 4), future(2, 5)));
        when(source.chunk(id(2), id(4), 2)).thenReturn(List.of(future(3, 6), skip(4)));
        tick(queue);
        tick(queue);
        verify(source, times(2)).chunk(id(2), id(4), 2);
        clock.set(FALLBACK.toNanos());
        queue.execute(() -> true, false, FALLBACK, this::admit, c -> {});
        assertThat(admitted).containsExactly(candidate(1));
    }

    private OrdinaryRecoveryHintQueue singleFutureSlot() {
        return new OrdinaryRecoveryHintQueue(source,
                new OrdinaryRecoveryHintQueue.Settings(2, 2, 4, 1, 2, 4, BUDGET, BUDGET), clock::get);
    }

    private static OrdinaryRecoveryDiscovery.Hint future(int n, int seconds) {
        return new OrdinaryRecoveryDiscovery.Hint(id(n), candidate(n), Duration.ofSeconds(seconds));
    }

    private static OrdinaryRecoveryDiscovery.Hint skip(int n) {
        return new OrdinaryRecoveryDiscovery.Hint(id(n), null, Duration.ZERO);
    }

    @Test
    void preservesFirstUnadmittedKeyAndWrapsOnlyAfterFence() {
        var queue = queue(2, 2, 1, 1);
        when(source.fence()).thenReturn(id(3), id(4));
        when(source.chunk(null, id(3), 2)).thenReturn(List.of(ready(1), ready(2)));
        when(source.chunk(id(1), id(3), 2)).thenReturn(List.of(ready(2), ready(3)));
        when(source.chunk(id(2), id(3), 2)).thenReturn(List.of(ready(3)));
        when(source.chunk(null, id(4), 2)).thenReturn(List.of(ready(4)));
        for (int i = 0; i < 4; i++) tick(queue);
        assertThat(admitted).containsExactly(candidate(1), candidate(2), candidate(3), candidate(4));
        verify(source, times(2)).fence();
    }

    @Test
    void retainsCursorOnOutageAndKeepsFreshAndDueRetryFair() {
        var queue = queue(1, 2, 4, 2);
        when(source.fence()).thenReturn(id(4));
        when(source.chunk(null, id(4), 2)).thenReturn(List.of(ready(1), ready(2)));
        when(source.chunk(id(2), id(4), 2))
                .thenThrow(new DataAccessResourceFailureException("test read outage"))
                .thenReturn(List.of(ready(3), ready(4)));
        queue.newWindow();
        queue.discover(() -> true, FALLBACK);
        queue.execute(() -> true, false, FALLBACK, c -> {
            admitted.add(c);
            return c.equals(candidate(1)) ? RecoveryDisposition.DATABASE_REJECTED : RecoveryDisposition.RECOVERED;
        }, c -> {});
        clock.addAndGet(FALLBACK.toNanos());
        queue.newWindow();
        assertThatThrownBy(() -> queue.discover(() -> true, FALLBACK))
                .isInstanceOf(DataAccessResourceFailureException.class);
        tick(queue);
        assertThat(admitted).containsExactly(candidate(1), candidate(2), candidate(1), candidate(3));
        verify(source, times(2)).chunk(id(2), id(4), 2);
    }

    @Test
    void futureHintUsesOnlyRemainingBudgetAndDropsRejectedSnapshot() {
        var queue = queue(2, 2, 2, 1);
        when(source.fence()).thenReturn(id(2));
        when(source.chunk(null, id(2), 2)).thenReturn(List.of(ready(1),
                new OrdinaryRecoveryDiscovery.Hint(id(2), candidate(2), Duration.ofSeconds(2))));
        queue.newWindow();
        queue.discover(() -> true, FALLBACK);
        assertThat(queue.earlyDelay(FALLBACK.toNanos())).isEqualTo(Duration.ofSeconds(2).toNanos());
        queue.execute(() -> true, true, FALLBACK, this::admit, c -> {});
        assertThat(admitted).isEmpty();
        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        var rejected = new ArrayList<RecoveryCandidate>();
        queue.execute(() -> true, false, FALLBACK, c -> {
            admitted.add(c);
            return RecoveryDisposition.OWNERSHIP_REQUIRED;
        }, rejected::add);
        queue.execute(() -> true, false, FALLBACK, this::admit, rejected::add);
        assertThat(admitted).containsExactly(candidate(1));
        assertThat(rejected).containsExactly(candidate(1));
    }

    @Test
    void expiryHintFitsInsideTheExistingWindowAndDoesNotCreateMoreAdmissions() {
        var queue = queue(1, 2, 2, 1);
        when(source.fence()).thenReturn(id(1));
        when(source.chunk(null, id(1), 2)).thenReturn(List.of(
                new OrdinaryRecoveryDiscovery.Hint(id(1), candidate(1), Duration.ofSeconds(2))));
        queue.newWindow();
        queue.discover(() -> true, FALLBACK);
        assertThat(queue.earlyDelay(FALLBACK.toNanos())).isEqualTo(Duration.ofSeconds(2).toNanos());
        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        queue.execute(() -> true, false, FALLBACK, c -> {
            admitted.add(c);
            return RecoveryDisposition.OWNERSHIP_REQUIRED;
        }, c -> {});
        queue.discover(() -> true, FALLBACK);
        queue.execute(() -> true, false, FALLBACK, this::admit, c -> {});
        assertThat(admitted).containsExactly(candidate(1));
        verify(source).chunk(null, id(1), 2);
        assertThat(queue.earlyDelay(Duration.ofSeconds(3).toNanos())).isEqualTo(Duration.ofSeconds(3).toNanos());
    }

    @Test
    void rejectsUnboundedConfiguration() {
        assertThatThrownBy(() -> new OrdinaryRecoveryHintQueue.Settings(1, 21, 1, 1, 1, 1, BUDGET, BUDGET))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OrdinaryRecoveryHintQueue.Settings(1, 20, 1, 1, 1, 1,
                Duration.ZERO, BUDGET)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void optionalDiscoveryDoesNotStartWhenWorkerIsDisabled() {
        var context = new ApplicationContextRunner().withUserConfiguration(OrdinaryRecoveryConfiguration.class)
                .withPropertyValues("order.ordinary-recovery.expiry-aware.enabled=true");
        context.run(application -> {
            assertThat(application).doesNotHaveBean(OrdinaryRecoveryWorker.class);
            assertThat(application).doesNotHaveBean(OrdinaryRecoveryDiscovery.class);
        });
    }

    @Test
    void invalidOptInFailsBeforeScheduling() {
        new ApplicationContextRunner().withUserConfiguration(OrdinaryRecoveryConfiguration.class)
                .withInitializer(context ->
                    context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
                .withBean(RecoveryCoordinator.class, () -> mock(RecoveryCoordinator.class))
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withPropertyValues("order.ordinary-recovery.enabled=true",
                        "order.ordinary-recovery.scan-interval=5s", "order.ordinary-recovery.claim-lease=30s",
                        "order.ordinary-recovery.expiry-aware.enabled=true", "order.ordinary-recovery.expiry-aware.chunks=1",
                        "order.ordinary-recovery.expiry-aware.chunk-size=21", "order.ordinary-recovery.expiry-aware.ready-capacity=2",
                        "order.ordinary-recovery.expiry-aware.future-capacity=2", "order.ordinary-recovery.expiry-aware.retry-capacity=2",
                        "order.ordinary-recovery.expiry-aware.admissions=1", "order.ordinary-recovery.expiry-aware.discovery-budget=1s",
                        "order.ordinary-recovery.expiry-aware.execution-budget=1s")
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseMessage("Invalid expiry-aware recovery budget or queue capacity"));
    }

    @Test
    void retainsCompletedRecoveryOwnerForFallbackAfterStaleRevision() {
        var coordinator = mock(RecoveryCoordinator.class);
        var acquired = new Owner(id(300), 2);
        var seen = new ArrayList<Map<UUID, Owner>>();
        when(coordinator.runPage(nullable(RecoveryCursor.class), anyInt(), anyInt(), any(), anyMap(), anyMap()))
                .thenAnswer(call -> {
                    seen.add(call.getArgument(4));
                    return new RecoveryCoordinator.Page(List.of(), null, Map.of());
                });
        when(coordinator.admitOrdinaryHint(any(), nullable(Owner.class), any()))
                .thenReturn(new RecoveryResult(RecoveryDisposition.RECOVERED, acquired),
                        new RecoveryResult(RecoveryDisposition.CANDIDATE_CHANGED, null));
        when(source.fence()).thenReturn(id(1));
        when(source.chunk(null, id(1), 2)).thenReturn(List.of(ready(1)));
        var worker = new OrdinaryRecoveryWorker(coordinator, FALLBACK, Duration.ofSeconds(30), 1, 1, source,
                new OrdinaryRecoveryHintQueue.Settings(1, 2, 2, 2, 2, 1, BUDGET, BUDGET));
        worker.start();
        try {
            worker.tick();
            worker.tick();
            worker.tick();
            assertThat(seen).containsExactly(Map.of(), Map.of(id(11), acquired), Map.of(id(11), acquired));
        } finally {
            worker.stop();
        }
    }

    @Test
    void fullContinuationCapacityDefersNewClaimInsteadOfEvictingCompletedOwner() {
        var coordinator = mock(RecoveryCoordinator.class);
        var owner = new Owner(id(300), 2);
        when(coordinator.runPage(nullable(RecoveryCursor.class), anyInt(), anyInt(), any(), anyMap(), anyMap()))
                .thenReturn(new RecoveryCoordinator.Page(List.of(), null, Map.of()));
        when(coordinator.admitOrdinaryHint(any(), nullable(Owner.class), any()))
                .thenReturn(new RecoveryResult(RecoveryDisposition.RECOVERED, owner));
        when(source.fence()).thenReturn(id(2));
        when(source.chunk(null, id(2), 2)).thenReturn(List.of(ready(1), ready(2)));
        when(source.chunk(id(1), id(2), 2)).thenReturn(List.of(ready(2)));
        var worker = new OrdinaryRecoveryWorker(coordinator, FALLBACK, Duration.ofSeconds(30), 1, 1, source,
                new OrdinaryRecoveryHintQueue.Settings(1, 2, 1, 2, 2, 1, BUDGET, BUDGET));
        worker.start();
        try {
            worker.tick();
            worker.tick();
            verify(coordinator).admitOrdinaryHint(any(), nullable(Owner.class), any());
        } finally {
            worker.stop();
        }
    }

    @Test
    void restartWaitsForTheOldInvocationEvenAfterItsDrainTimeout() throws Exception {
        var coordinator = mock(RecoveryCoordinator.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(coordinator.runPage(nullable(RecoveryCursor.class), anyInt(), anyInt(), any(), anyMap(), anyMap()))
                .thenAnswer(call -> {
                    entered.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                    return new RecoveryCoordinator.Page(List.of(), null, Map.of());
                });
        var worker = new OrdinaryRecoveryWorker(coordinator, FALLBACK, Duration.ofSeconds(30), 1, 1);
        worker.start();
        var invocation = new Thread(worker::tick);
        invocation.start();
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            worker.stop();
            worker.start();
            assertThat(worker.isRunning()).isFalse();
        } finally {
            release.countDown();
            invocation.join(3000);
        }
        worker.start();
        try {
            assertThat(worker.isRunning()).isTrue();
            verify(coordinator).runPage(nullable(RecoveryCursor.class), anyInt(), anyInt(), any(), anyMap(), anyMap());
        } finally {
            worker.stop();
        }
    }

    private OrdinaryRecoveryHintQueue queue(int chunks, int size, int capacity, int admissions) {
        return new OrdinaryRecoveryHintQueue(source,
                new OrdinaryRecoveryHintQueue.Settings(chunks, size, capacity, 2, 2, admissions, BUDGET, BUDGET),
                clock::get);
    }

    private void tick(OrdinaryRecoveryHintQueue queue) {
        queue.newWindow();
        queue.discover(() -> true, FALLBACK);
        queue.execute(() -> true, false, FALLBACK, this::admit, c -> {});
    }

    private RecoveryDisposition admit(RecoveryCandidate candidate) {
        admitted.add(candidate);
        return RecoveryDisposition.RECOVERED;
    }

    private static OrdinaryRecoveryDiscovery.Hint ready(int n) {
        return new OrdinaryRecoveryDiscovery.Hint(id(n), candidate(n), Duration.ZERO);
    }

    private static RecoveryCandidate candidate(int n) {
        return new RecoveryCandidate(new RecoveryCursor(id(n + 10), id(n)), "ORD-" + n,
                id(n + 100), "SUCCESS", "UNKNOWN", 1, 1, 1);
    }

    private static UUID id(int n) {
        return new UUID(0, n);
    }
}
