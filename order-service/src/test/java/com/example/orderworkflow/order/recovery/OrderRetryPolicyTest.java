package com.example.orderworkflow.order.recovery;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static com.example.orderworkflow.order.recovery.OrderRetryPolicy.Action.*;
import static com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class OrderRetryPolicyTest {
    private static final Instant START = Instant.parse("2026-12-11T00:00:00Z");
    private static final OrderRetryPolicyConfig DEMO = OrderRetryPolicyConfig.demo();
    private final OrderRetryPolicy policy = new OrderRetryPolicy(DEMO);

    @ParameterizedTest
    @EnumSource(OrderRetryPolicy.Operation.class)
    void initialSendFourBackoffsAndOperationSpecificExhaustion(OrderRetryPolicy.Operation operation) {
        var state = state(0, 0, 0, 0, null);
        var initial = policy.after(operation, state, INITIAL, null, START, Duration.ZERO);
        assertSlot(initial, SEND, START);
        for (int sends = 1; sends < 5; sends++) {
            state = state(sends, 0, 0, 0, null);
            var decision = policy.after(operation, state, TRANSIENT_RESEND_ELIGIBLE, null, START, Duration.ZERO);
            Instant due = START.plusSeconds(1L << (sends - 1));
            assertSlot(decision, operation.requiresJournalBeforeResend() ? QUERY_BEFORE_RESEND : SEND, due);
            if (operation.requiresJournalBeforeResend()) {
                var verified = policy.after(operation, state(sends, 1, 0, 0, null), VERIFIED_RESEND_ELIGIBLE,
                        decision.slot(), due, Duration.ZERO);
                assertSlot(verified, SEND, due);
            }
        }

        var exhausted = policy.after(operation, state(5, 1, 0, 0, null),
                TRANSIENT_RESEND_ELIGIBLE, null, START, Duration.ZERO);
        assertThat(exhausted.reason()).isEqualTo(OrderRetryPolicy.Reason.MAIN_SEND_EXHAUSTED);
        assertThat(exhausted.alert()).isTrue();
        switch (operation) {
            case RESERVE, CAPTURE -> assertSlot(exhausted, QUERY_EFFECT, START);
            case RELEASE, REFUND -> assertSlot(exhausted, BACKGROUND_SEND, START.plusSeconds(60));
            case CANCEL, COMMIT, UNDO_COMMIT, CLOSURE ->
                    assertSlot(exhausted, BACKGROUND_QUERY, START.plusSeconds(60));
        }
    }

    @ParameterizedTest
    @EnumSource(value = OrderRetryPolicy.Operation.class, names = {"CAPTURE", "REFUND"})
    void paymentConsumesTwelveAndEighteenWithInclusiveEndpoints(OrderRetryPolicy.Operation operation) {
        var decision = policy.after(operation, state(1, 0, 0, 0, null), IN_PROGRESS, null, START, Duration.ZERO);
        for (int query = 1; query <= 30; query++) {
            boolean fast = query <= 12;
            Instant due = START.plusSeconds(fast ? query * 5L : 60 + (query - 12) * 30L);
            var beforeStart = state(1, 0, Math.min(query - 1, 12), Math.max(query - 13, 0), START);
            assertSlot(decision, fast ? PAYMENT_FAST_QUERY : PAYMENT_SLOW_QUERY, due);
            assertThat(policy.resume(operation, beforeStart, decision, due)).isEqualTo(decision);
            assertThat(policy.resume(operation, beforeStart, decision, due.minusNanos(1))
                    .dueAt(due.minusNanos(1))).isFalse();
            var afterStart = state(1, 0, Math.min(query, 12), Math.max(query - 12, 0), START);
            decision = policy.after(operation, afterStart, QUERY_TIMEOUT, decision.slot(), due, Duration.ZERO);
            if (query == 30) {
                var verified = policy.after(operation, afterStart, SUCCEEDED, null, due, Duration.ZERO);
                assertThat(verified.reason()).isEqualTo(OrderRetryPolicy.Reason.FINAL_OUTCOME);
                assertThat(verified.slot()).isNull();
            }
        }
        assertSlot(decision, BACKGROUND_QUERY, START.plusSeconds(900));
        assertThat(decision.reason()).isEqualTo(OrderRetryPolicy.Reason.RECONCILIATION_REQUIRED);
        assertThat(decision.unknownSince()).isEqualTo(START);
        var backgroundTimeout = policy.after(operation, state(1, 0, 12, 18, START), QUERY_TIMEOUT,
                decision.slot(), START.plusSeconds(900), Duration.ZERO);
        assertSlot(backgroundTimeout, BACKGROUND_QUERY, START.plusSeconds(1200));
    }

    @ParameterizedTest
    @EnumSource(value = OrderRetryPolicy.Operation.class, names = {"CAPTURE", "REFUND"})
    void restartSkipsMissedPhasesAndDoesNotDriftOrBurst(OrderRetryPolicy.Operation operation) {
        var saved = policy.after(operation, state(1, 0, 0, 0, null), UNKNOWN, null, START, Duration.ZERO);
        var restarted = new OrderRetryPolicy(DEMO);
        var state = state(1, 0, 0, 0, START);
        Instant restart = START.plusSeconds(42);
        var resumed = restarted.resume(operation, state, saved, restart);
        assertSlot(resumed, PAYMENT_FAST_QUERY, START.plusSeconds(45));
        assertThat(resumed.dueAt(restart)).isFalse();
        assertThat(restarted.resume(operation, state, saved, restart)).isEqualTo(resumed);
        assertThat(restarted.resume(operation, state, resumed, restart)).isEqualTo(resumed);
        assertThat(restarted.resume(operation, state, resumed, START.plusSeconds(45))).isEqualTo(resumed);

        var next = restarted.after(operation, state(1, 0, 1, 0, START), QUERY_TIMEOUT,
                resumed.slot(), START.plusSeconds(45), Duration.ZERO);
        assertSlot(next, PAYMENT_FAST_QUERY, START.plusSeconds(50));
        assertThat(next.dueAt(START.plusSeconds(45))).isFalse();
        assertSlot(restarted.resume(operation, state, saved, START.plusSeconds(45)),
                PAYMENT_FAST_QUERY, START.plusSeconds(50));
        assertSlot(restarted.resume(operation, state, saved, START.plusSeconds(60)),
                PAYMENT_SLOW_QUERY, START.plusSeconds(90));
        assertSlot(restarted.resume(operation, state, saved, START.plusSeconds(91)),
                PAYMENT_SLOW_QUERY, START.plusSeconds(120));
        assertSlot(restarted.resume(operation, state, saved, START.plusSeconds(600)),
                BACKGROUND_QUERY, START.plusSeconds(900));
        assertSlot(restarted.resume(operation, state, saved, START.plusSeconds(601)),
                BACKGROUND_QUERY, START.plusSeconds(901));

        var finalSlot = restarted.resume(operation, state, saved, START.plusSeconds(599));
        assertSlot(finalSlot, PAYMENT_SLOW_QUERY, START.plusSeconds(600));
        assertThat(restarted.resume(operation, state, finalSlot, START.plusSeconds(600))).isEqualTo(finalSlot);
        assertSlot(restarted.resume(operation, state, finalSlot, START.plusSeconds(600).plusNanos(1)),
                BACKGROUND_QUERY, START.plusSeconds(900).plusNanos(1));
    }

    @ParameterizedTest
    @EnumSource(value = OrderRetryPolicy.Operation.class, names = {"CAPTURE", "REFUND"})
    void overdueSlowSlotsSkipAheadAndEndpointsRequireTheirOwnBudget(OrderRetryPolicy.Operation operation) {
        var initial = policy.after(operation, state(1, 0, 0, 0, null), UNKNOWN, null, START, Duration.ZERO);
        var state = state(1, 0, 11, 0, START);
        var fastEndpoint = policy.resume(operation, state, initial, START.plusSeconds(59));
        assertSlot(fastEndpoint, PAYMENT_FAST_QUERY, START.plusSeconds(60));
        assertThat(policy.resume(operation, state, fastEndpoint, START.plusSeconds(60))).isEqualTo(fastEndpoint);
        var fastExhausted = state(1, 0, 12, 0, START);
        var slow = policy.resume(operation, fastExhausted, fastEndpoint, START.plusSeconds(60));
        assertSlot(slow, PAYMENT_SLOW_QUERY, START.plusSeconds(90));

        Instant restart = START.plusSeconds(137);
        var resumed = policy.resume(operation, fastExhausted, slow, restart);
        assertSlot(resumed, PAYMENT_SLOW_QUERY, START.plusSeconds(150));
        assertThat(resumed.dueAt(restart)).isFalse();
        assertThat(policy.resume(operation, fastExhausted, resumed, restart)).isEqualTo(resumed);
        assertSlot(policy.resume(operation, fastExhausted, slow, START.plusSeconds(600)),
                BACKGROUND_QUERY, START.plusSeconds(900));

        var slowEndpoint = policy.resume(operation, fastExhausted, slow, START.plusSeconds(599));
        assertSlot(slowEndpoint, PAYMENT_SLOW_QUERY, START.plusSeconds(600));
        assertSlot(policy.resume(operation, state(1, 0, 12, 18, START), slowEndpoint, START.plusSeconds(600)),
                BACKGROUND_QUERY, START.plusSeconds(900));
    }

    @Test
    void budgetsCanCloseBeforeElapsedWindowAndDoNotBorrowSlots() {
        var operation = OrderRetryPolicy.Operation.CAPTURE;
        var noFastBudget = policy.after(operation, state(1, 3, 12, 0, START), UNKNOWN,
                null, START.plusSeconds(45), Duration.ZERO);
        assertSlot(noFastBudget, PAYMENT_SLOW_QUERY, START.plusSeconds(90));
        var exhausted = policy.after(operation, state(1, 3, 12, 18, START), UNKNOWN,
                null, START.plusSeconds(550), Duration.ZERO);
        assertSlot(exhausted, BACKGROUND_QUERY, START.plusSeconds(850));
        var slowExhausted = policy.after(operation, state(1, 3, 4, 18, START), UNKNOWN,
                null, START.plusSeconds(550), Duration.ZERO);
        assertSlot(slowExhausted, BACKGROUND_QUERY, START.plusSeconds(850));
    }

    @ParameterizedTest
    @EnumSource(value = OrderRetryPolicy.Operation.class, names = {"CANCEL", "COMMIT", "UNDO_COMMIT", "CLOSURE"})
    void journalTimeoutAndUnverifiedResultsNeverScheduleSend(OrderRetryPolicy.Operation operation) {
        var state = state(1, 31, 0, 0, null);
        var query = policy.after(operation, state, UNKNOWN, null, START, Duration.ZERO);
        assertSlot(query, QUERY_EFFECT, START);
        var timedOut = policy.after(operation, state, QUERY_TIMEOUT, query.slot(), START, Duration.ZERO);
        assertSlot(timedOut, BACKGROUND_QUERY, START.plusSeconds(60));
        var stillUnknown = policy.after(operation, state, IN_PROGRESS, timedOut.slot(), START.plusSeconds(121), Duration.ZERO);
        assertSlot(stillUnknown, BACKGROUND_QUERY, START.plusSeconds(180));
        assertThat(policy.after(operation, state, VERIFIED_RESEND_ELIGIBLE, null, START, Duration.ZERO).slot()).isNull();
        var verified = policy.after(operation, state, VERIFIED_RESEND_ELIGIBLE, timedOut.slot(),
                START.plusSeconds(60), Duration.ZERO);
        assertSlot(verified, SEND, START.plusSeconds(61));
    }

    @ParameterizedTest
    @EnumSource(OrderRetryPolicy.Operation.class)
    void uncertainSendCannotBecomeTransientResendWithoutVerifiedQuery(OrderRetryPolicy.Operation operation) {
        var initial = state(1, 0, 0, 0, null);
        var unresolved = policy.after(operation, initial, UNKNOWN, null, START, Duration.ZERO);
        var restored = state(1, 0, 0, 0, unresolved.unknownSince());
        var decision = policy.after(operation, restored, TRANSIENT_RESEND_ELIGIBLE, null, START, Duration.ZERO);
        assertThat(decision).isEqualTo(unresolved);
        assertThat(policy.after(operation, restored, VERIFIED_RESEND_ELIGIBLE, null, START, Duration.ZERO)
                .slot()).isNull();
        assertThatIllegalArgumentException().isThrownBy(() -> policy.after(operation, restored, QUERY_TIMEOUT,
                null, START, Duration.ZERO));
        var finalState = policy.after(operation, restored, SUCCEEDED, null, START, Duration.ZERO);
        assertThat(finalState.reason()).isEqualTo(OrderRetryPolicy.Reason.FINAL_OUTCOME);
        assertThat(finalState.slot()).isNull();
    }

    @Test
    void captureLookupStartsItsOwnPaymentWindowWhenEffectRemainsUnresolved() {
        var capture = OrderRetryPolicy.Operation.CAPTURE;
        var state = state(5, 0, 0, 0, null);
        var lookup = policy.after(capture, state, TRANSIENT_RESEND_ELIGIBLE, null, START, Duration.ZERO);
        var next = policy.after(capture, state(5, 1, 0, 0, null), QUERY_TIMEOUT, lookup.slot(),
                START.plusSeconds(2), Duration.ZERO);
        assertThat(next.unknownSince()).isEqualTo(START.plusSeconds(2));
        assertSlot(next, PAYMENT_FAST_QUERY, START.plusSeconds(7));
    }

    @Test
    void reservePollingAndCompensationDoNotUsePaymentBudget() {
        var reserve = OrderRetryPolicy.Operation.RESERVE;
        var release = OrderRetryPolicy.Operation.RELEASE;
        var refund = OrderRetryPolicy.Operation.REFUND;
        var state = state(5, 31, 0, 0, null);
        var lookup = policy.after(reserve, state, UNKNOWN, null, START, Duration.ZERO);
        var poll = policy.after(reserve, state, QUERY_TIMEOUT, lookup.slot(), START, Duration.ZERO);
        assertSlot(poll, BACKGROUND_QUERY, START.plusSeconds(30));

        for (var operation : List.of(release, refund)) {
            var background = policy.after(operation, state, TRANSIENT_RESEND_ELIGIBLE, null, START, Duration.ZERO);
            var again = policy.after(operation, state, TRANSIENT_RESEND_ELIGIBLE, background.slot(),
                    background.slot().dueAt().plusSeconds(14), Duration.ZERO);
            assertSlot(again, BACKGROUND_SEND, START.plusSeconds(120));
        }

        var releaseLookup = policy.after(release, state, UNKNOWN, null, START, Duration.ZERO);
        assertSlot(releaseLookup, QUERY_EFFECT, START);
        var uncertainRelease = policy.after(release, state, QUERY_TIMEOUT, releaseLookup.slot(), START, Duration.ZERO);
        assertThat(uncertainRelease.reason()).isEqualTo(OrderRetryPolicy.Reason.AWAIT_VERIFIED_EVIDENCE);
        assertThat(uncertainRelease.slot()).isNull();
    }

    @Test
    void finalRefundFailureAndGuardOrContractDenialsFailClosed() {
        var state = state(5, 0, 12, 18, START);
        var refund = OrderRetryPolicy.Operation.REFUND;
        var failed = policy.after(refund, state, FAILED, null, START.plusSeconds(700), Duration.ZERO);
        assertThat(failed.reason()).isEqualTo(OrderRetryPolicy.Reason.MANUAL_INTERVENTION);
        assertThat(failed.slot()).isNull();
        assertThat(failed.alert()).isTrue();
        for (var failure : List.of(VALIDATION_ERROR, IDEMPOTENCY_CONFLICT, GATE_DENIED, STALE_GENERATION)) {
            var decision = policy.after(refund, state, failure, null, START.plusSeconds(700), Duration.ZERO);
            assertThat(decision.slot()).isNull();
            assertThat(decision.reason().name()).isEqualTo(failure.name());
        }
    }

    @Test
    void acceleratedDurationsPreserveCountsAndBoundJitterToJournalResends() {
        Duration tick = Duration.ofMillis(1);
        var config = new OrderRetryPolicyConfig("test", List.of(tick, tick, tick, tick), tick,
                tick.multipliedBy(30), tick.multipliedBy(60), tick.multipliedBy(60),
                tick.multipliedBy(5), tick.multipliedBy(30), tick.multipliedBy(300));
        var accelerated = new OrderRetryPolicy(config);
        var state = new OrderRetryPolicy.State("test", 1, 0, 0, 0, null);
        assertSlot(accelerated.after(OrderRetryPolicy.Operation.CANCEL, state,
                TRANSIENT_RESEND_ELIGIBLE, null, START, tick), QUERY_BEFORE_RESEND, START.plusMillis(2));
        assertThatIllegalArgumentException().isThrownBy(() -> accelerated.after(OrderRetryPolicy.Operation.CANCEL,
                state, TRANSIENT_RESEND_ELIGIBLE, null, START, tick.multipliedBy(2)));
        var capture = OrderRetryPolicy.Operation.CAPTURE;
        var decision = accelerated.after(capture, state, UNKNOWN, null, START, tick);
        for (int query = 1; query <= 30; query++) {
            long elapsed = query <= 12 ? query * 5L : 60 + (query - 12) * 30L;
            Instant due = START.plusMillis(elapsed);
            assertSlot(decision, query <= 12 ? PAYMENT_FAST_QUERY : PAYMENT_SLOW_QUERY, due);
            var counted = new OrderRetryPolicy.State("test", 1, 0, Math.min(query, 12), Math.max(query - 12, 0), START);
            decision = accelerated.after(capture, counted, QUERY_TIMEOUT, decision.slot(), due, tick);
        }
        assertSlot(decision, BACKGROUND_QUERY, START.plusMillis(900));
        assertThatIllegalArgumentException().isThrownBy(() -> policy.after(capture, state, UNKNOWN, null,
                START, Duration.ZERO));
    }

    private static OrderRetryPolicy.State state(int sends, int queries, int fast, int slow, Instant unknownSince) {
        return new OrderRetryPolicy.State(DEMO.version(), sends, queries, fast, slow, unknownSince);
    }

    private static void assertSlot(OrderRetryPolicy.Decision decision, OrderRetryPolicy.Action action, Instant due) {
        assertThat(decision.slot()).isEqualTo(new OrderRetryPolicy.Slot(action, due));
        assertThat(decision.dueAt(due)).isTrue();
    }
}
