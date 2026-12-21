package com.example.orderworkflow.order.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.repository.SagaRepository.ForwardClaim;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

class ForwardDispatcherTests {
    private static final Duration LEASE = Duration.ofSeconds(30);
    private final ForwardRunner runner = mock(ForwardRunner.class);
    private final SagaRepository sagas = mock(SagaRepository.class);

    @Test
    void missingFlagCreatesNoDispatcher() {
        new ApplicationContextRunner().withUserConfiguration(ForwardDispatcherConfiguration.class)
                .run(context -> assertThat(context).doesNotHaveBean(ForwardDispatcher.class));
    }

    @Test
    void waitingClaimDoesNotPreventNextOrderFromRunning() throws Exception {
        var first = claim("first");
        var second = claim("second");
        var secondRan = new CountDownLatch(1);
        when(runner.claimNext(LEASE)).thenReturn(Optional.of(first), Optional.of(second), Optional.empty());
        when(sagas.isLiveForwardClaim(first)).thenReturn(true);
        when(sagas.isLiveForwardClaim(second)).thenReturn(true);
        when(runner.runOnce(first)).thenReturn(ForwardRunner.Outcome.WAITING);
        when(runner.runOnce(second)).thenAnswer(invocation -> {
            secondRan.countDown();
            return ForwardRunner.Outcome.OBSERVED;
        });

        var dispatcher = dispatcher(Duration.ofSeconds(1));
        dispatcher.start();
        try {
            assertThat(secondRan.await(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            dispatcher.stop();
        }
    }

    @Test
    void stopDuringDiscoveryPreventsActionAndRefusesOverlappingRestart() throws Exception {
        var handle = claim("held");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(runner.claimNext(LEASE)).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test did not release discovery");
            return Optional.of(handle);
        });

        var dispatcher = dispatcher(Duration.ofMillis(30));
        dispatcher.start();
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            dispatcher.stop();
            assertThatThrownBy(dispatcher::start).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("still draining");
        } finally {
            release.countDown();
            dispatcher.stop();
        }
        verify(runner, never()).runOnce(handle);
    }

    @Test
    void stopWhileActionIsBlockedDoesNotAdmitAnotherTick() throws Exception {
        var handle = claim("blocked");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(runner.claimNext(LEASE)).thenReturn(Optional.of(handle));
        when(sagas.isLiveForwardClaim(handle)).thenReturn(true);
        when(runner.runOnce(handle)).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test did not release action");
            return ForwardRunner.Outcome.OBSERVED;
        });

        var dispatcher = dispatcher(Duration.ofMillis(30));
        dispatcher.start();
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            dispatcher.stop();
            assertThatThrownBy(dispatcher::start).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("still draining");
        } finally {
            release.countDown();
            dispatcher.stop();
        }
        verify(runner).claimNext(LEASE);
        verify(runner).runOnce(handle);
    }

    @Test
    void expiredOrDisplacedHandleDoesNotRun() throws Exception {
        var stale = claim("stale");
        var live = claim("live");
        var liveRan = new CountDownLatch(1);
        when(runner.claimNext(LEASE)).thenReturn(Optional.of(stale), Optional.of(live), Optional.empty());
        when(sagas.isLiveForwardClaim(live)).thenReturn(true);
        when(runner.runOnce(live)).thenAnswer(invocation -> {
            liveRan.countDown();
            return ForwardRunner.Outcome.WAITING;
        });

        var dispatcher = dispatcher(Duration.ofSeconds(1));
        dispatcher.start();
        try {
            assertThat(liveRan.await(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            dispatcher.stop();
        }
        verify(runner, never()).runOnce(stale);
    }

    @Test
    void shortLeaseFiveOrdersAllSendInSixtyTicks() {
        var simulation = new DispatchSimulation(Duration.ofMillis(1500), 4, "A", "B", "C", "D", "E");
        simulation.runTicks(60);

        System.out.printf("F02 60 ticks: SEND=%s, claims=%s, peakCached=%d%n",
                simulation.sends, simulation.generations, simulation.peakCached);
        assertThat(simulation.sends).containsExactly(
                Map.entry("A", 1), Map.entry("B", 1), Map.entry("C", 1), Map.entry("D", 1), Map.entry("E", 1));
        assertThat(simulation.claimsOnDifferentTicks).isZero();
        assertThat(simulation.invalidActions).isZero();
        assertThat(simulation.peakCached).isLessThanOrEqualTo(4);
    }

    @Test
    void proofContinuationGetsATurnWhileNewOrdersAreEligible() {
        var simulation = new DispatchSimulation(Duration.ofSeconds(30), 4, "A", "B", "C", "D", "E");
        simulation.runTicks(1);
        simulation.proofs.add("A");
        simulation.runTicks(1);
        assertThat(simulation.advanced).containsExactly("A");
        assertThat(simulation.sends).containsExactly(Map.entry("A", 1));
        simulation.runTicks(10);
        assertThat(simulation.sends).containsKeys("B", "C", "D", "E");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2})
    void fullCacheServesContinuationAndAdmitsNewWorkWhenSpaceOpens(int capacity) {
        var simulation = new DispatchSimulation(Duration.ofSeconds(30), capacity, "A", "B", "C");
        simulation.runTicks(6);
        assertThat(simulation.sends).hasSize(capacity);
        assertThat(simulation.peakCached).isEqualTo(capacity);

        simulation.proofs.add("A");
        simulation.runTicks(6);
        assertThat(simulation.advanced).containsExactly("A");
        assertThat(simulation.sends).hasSize(capacity + 1);
        assertThat(simulation.peakCached).isEqualTo(capacity);
        assertThat(simulation.invalidActions).isZero();
    }

    @Test
    void repeatedTakeoversDoNotQueueSupersededGenerations() {
        var simulation = new DispatchSimulation(Duration.ofMillis(1500), 4, "A", "B");
        // Simulate an authoritative guard that withholds SEND until after several lease turns.
        simulation.sendAfter = Instant.EPOCH.plusMillis(10_100);
        simulation.runTicks(60);

        assertThat(simulation.generations).containsExactly(Map.entry("A", 6), Map.entry("B", 1));
        assertThat(simulation.sends).containsExactly(Map.entry("A", 1), Map.entry("B", 1));
        assertThat(simulation.duplicateCachedOrders).isFalse();
        assertThat(simulation.invalidActions).isZero();
        assertThat(simulation.peakCached).isLessThanOrEqualTo(4);
    }

    @Test
    void ttlExpiryBetweenDiscoveryAndExecutionDoesNotRunTheClaim() {
        var simulation = new DispatchSimulation(Duration.ofMillis(1500), 1, "A");
        simulation.expireOnClaim = true;
        simulation.runTicks(3);

        assertThat(simulation.generations).containsExactly(Map.entry("A", 1));
        assertThat(simulation.sends).isEmpty();
        verify(runner, never()).runOnce(org.mockito.ArgumentMatchers.any());
    }

    private final class DispatchSimulation {
        private final Instant start = Instant.EPOCH;
        private Instant now = start;
        private Instant ttl = start.plusSeconds(90);
        private final ArrayDeque<ForwardClaim> cache = new ArrayDeque<>();
        private final Map<String, ForwardClaim> owners = new LinkedHashMap<>();
        private final Map<String, Integer> generations = new LinkedHashMap<>();
        private final Map<String, Instant> acquiredAt = new LinkedHashMap<>();
        private final Map<String, Integer> sends = new LinkedHashMap<>();
        private final ForwardDispatcher dispatcher;
        private final Set<String> proofs = new HashSet<>();
        private final Set<String> advanced = new HashSet<>();
        private Instant sendAfter = Instant.EPOCH;
        private boolean duplicateCachedOrders;
        private boolean expireOnClaim;
        private int peakCached;
        private int invalidActions;
        private int claimsOnDifferentTicks;

        DispatchSimulation(Duration lease, int capacity, String... orders) {
            dispatcher = new ForwardDispatcher(runner, sagas, Duration.ofSeconds(1), lease, Duration.ofSeconds(1), capacity);
            ReflectionTestUtils.setField(dispatcher, "running", true);
            when(runner.claimNext(lease)).thenAnswer(invocation -> {
                for (String order : orders) {
                    if (sends.containsKey(order) || !now.isBefore(ttl)) continue;
                    var old = owners.get(order);
                    if (old != null && live(old)) continue;
                    int generation = generations.merge(order, 1, Integer::sum);
                    var handle = new ForwardClaim(order, new Claim(UUID.randomUUID(), generation, now.plus(lease)));
                    owners.put(order, handle);
                    acquiredAt.put(order, now);
                    if (expireOnClaim) ttl = now;
                    return Optional.of(handle);
                }
                return Optional.empty();
            });
            when(sagas.isLiveForwardClaim(org.mockito.ArgumentMatchers.any()))
                    .thenAnswer(invocation -> live(invocation.getArgument(0)));
            when(runner.runOnce(org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
                ForwardClaim handle = invocation.getArgument(0);
                if (!live(handle)) {
                    invalidActions++;
                    return ForwardRunner.Outcome.WAITING;
                }
                if (sends.containsKey(handle.orderId())) {
                    if (!proofs.contains(handle.orderId())) return ForwardRunner.Outcome.WAITING;
                    advanced.add(handle.orderId());
                    return ForwardRunner.Outcome.ADVANCED;
                }
                if (now.isBefore(sendAfter)) return ForwardRunner.Outcome.WAITING;
                if (!now.equals(acquiredAt.get(handle.orderId()))) claimsOnDifferentTicks++;
                sends.merge(handle.orderId(), 1, Integer::sum);
                return ForwardRunner.Outcome.OBSERVED;
            });
        }

        private boolean live(ForwardClaim handle) {
            return !advanced.contains(handle.orderId()) && now.isBefore(ttl) && now.isBefore(handle.claim().leaseUntil())
                    && handle.equals(owners.get(handle.orderId()));
        }

        private void runTicks(int count) {
            for (int tick = 0; tick < count; tick++) {
                ReflectionTestUtils.invokeMethod(dispatcher, "tick", cache);
                peakCached = Math.max(peakCached, cache.size());
                duplicateCachedOrders |= cache.stream().map(ForwardClaim::orderId).distinct().count() != cache.size();
                now = now.plusMillis(1010);
            }
        }
    }

    private ForwardDispatcher dispatcher(Duration drain) {
        return new ForwardDispatcher(runner, sagas, Duration.ofMillis(10), LEASE, drain, 2);
    }

    private static ForwardClaim claim(String id) {
        return new ForwardClaim(id, new Claim(UUID.randomUUID(), 1, Instant.now().plus(LEASE)));
    }
}
