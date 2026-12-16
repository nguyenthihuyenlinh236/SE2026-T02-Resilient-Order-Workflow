package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class CaptureAttemptBudgetTests {
    @Test
    void capsEachPhaseAndReservesReplyHeadroomFromTheOriginalStart() {
        var clock = new AtomicLong();
        var budget = new CaptureAttemptBudget(clock::get, null);
        assertThat(budget.beginReplay()).isEqualTo(Duration.ofMillis(250));
        clock.set(Duration.ofMillis(200).toNanos());
        assertThat(budget.beginAuthority()).isEqualTo(Duration.ofMillis(750));
        clock.set(Duration.ofMillis(4100).toNanos());
        assertThat(budget.beginEffect()).isEqualTo(Duration.ofMillis(150));
        clock.set(Duration.ofMillis(4250).toNanos());
        assertThatThrownBy(budget::finishPhase).isInstanceOfSatisfying(PaymentException.class,
                error -> assertThat(error.status()).isEqualTo(503));
        assertThatThrownBy(budget::beginGate).isInstanceOf(PaymentException.class);
    }

    @Test
    void reportsActualAndRemainingForCompletedAndExpiredPhasesOnce() {
        var clock = new AtomicLong();
        var timings = new ArrayList<CaptureAttemptBudget.Timing>();
        var budget = new CaptureAttemptBudget(clock::get, timings::add);
        budget.beginReplay();
        clock.set(Duration.ofMillis(60).toNanos());
        budget.beginAuthority();
        clock.set(Duration.ofMillis(820).toNanos());
        budget.reportPhase();
        budget.reportPhase();

        assertThat(timings).extracting(CaptureAttemptBudget.Timing::phase)
                .containsExactly(CaptureAttemptBudget.Phase.REPLAY, CaptureAttemptBudget.Phase.AUTHORITY);
        assertThat(timings).extracting(CaptureAttemptBudget.Timing::elapsedNanos)
                .containsExactly(Duration.ofMillis(60).toNanos(), Duration.ofMillis(760).toNanos());
        assertThat(timings).extracting(CaptureAttemptBudget.Timing::remainingNanos)
                .containsExactly(Duration.ofMillis(190).toNanos(), Duration.ofMillis(-10).toNanos());
    }
}
