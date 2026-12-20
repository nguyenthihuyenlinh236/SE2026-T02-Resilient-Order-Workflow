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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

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

    private ForwardDispatcher dispatcher(Duration drain) {
        return new ForwardDispatcher(runner, sagas, Duration.ofMillis(10), LEASE, drain, 2);
    }

    private static ForwardClaim claim(String id) {
        return new ForwardClaim(id, new Claim(UUID.randomUUID(), 1, Instant.now().plus(LEASE)));
    }
}
