package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class CanonicalCaptureHttpFacadeTests {
    private static final String TOKEN = "A".repeat(43);

    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final CanonicalCaptureReplayRepository replay = mock(CanonicalCaptureReplayRepository.class);
    private final CanonicalCaptureService capture = mock(CanonicalCaptureService.class);
    private final JsonNode snapshot = new ObjectMapper().createObjectNode().put("status", "SUCCEEDED");

    // Authority timeout is intentionally covered by the real PostgreSQL/HTTPS
    // ForwardCaptureHttpsIT fixture; this unit class must not fake transaction
    // synchronization around ExperimentalCaptureAttemptAdapter.

    @Test
    void emptyCohortRemainsReplayOnlyAndDoesNotCallAuthorityOrGate() {
        var command = command("ORDER-1", UUID.randomUUID());
        when(replay.replayForAuthenticatedOrder(command)).thenReturn(Optional.empty());
        var facade = new CanonicalCaptureHttpFacade(transactions, replay, capture, "", "", "", 500);

        assertThatThrownBy(() -> facade.capture(command))
                .isInstanceOf(PaymentException.class)
                .satisfies(error -> assertThat(((PaymentException) error).code()).isEqualTo("SERVICE_UNAVAILABLE"));
        verify(capture, never()).captureWithGate(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void malformedCohortFailsClosedAtStartup() {
        assertThatThrownBy(() -> new CanonicalCaptureHttpFacade(transactions, replay, capture,
                "ORDER-1:not-a-uuid", "https://order.example", TOKEN, 500))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT");
    }

    @Test
    void validCohortDeniesAnOrderOutsideTheFiniteAllowlist() {
        var command = command("ORDER-OUTSIDE", UUID.randomUUID());
        when(replay.replayForAuthenticatedOrder(command)).thenReturn(Optional.empty());
        var facade = new CanonicalCaptureHttpFacade(transactions, replay, capture,
                "ORDER-IN-COHORT:" + command.attemptId(), "https://order.example", TOKEN, 500);

        assertThatThrownBy(() -> facade.capture(command))
                .isInstanceOf(PaymentException.class)
                .satisfies(error -> assertThat(((PaymentException) error).code()).isEqualTo("SERVICE_UNAVAILABLE"));
        verify(capture, never()).captureWithGate(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void exactReplayReturnsBeforeCohortAuthorityOrEffect() {
        var command = command("ORDER-1", UUID.randomUUID());
        when(replay.replayForAuthenticatedOrder(command)).thenReturn(Optional.of(snapshot));
        var facade = new CanonicalCaptureHttpFacade(transactions, replay, capture,
                "", "", "", 500);

        assertThat(facade.capture(command)).isSameAs(snapshot);
        verify(capture, never()).captureWithGate(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }

    private static CanonicalCaptureCommand command(String orderId, UUID attemptId) {
        var command = mock(CanonicalCaptureCommand.class);
        when(command.orderId()).thenReturn(orderId);
        when(command.attemptId()).thenReturn(attemptId);
        return command;
    }
}
