package com.example.orderworkflow.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class OrderGateClientTests {
    private static final String TOKEN = "inventory_service_test_token_012345678901234567890";
    private static final String ACCEPTED = """
            {"invocationId":"00000001-0000-4000-8000-000000000001","decisionId":"00000001-0000-4000-8000-000000000002",
             "decision":"ACCEPTED","reasonCode":null,"decidedAt":"2026-12-09T04:00:00Z","generation":7}
            """;
    private static final OrderGateClient.Invocation INVOCATION = new OrderGateClient.Invocation(
            UUID.fromString("00000001-0000-4000-8000-000000000001"), "ORD-001",
            UUID.fromString("00000001-0000-4000-8000-000000000003"), OrderGateClient.Operation.RESERVE,
            UUID.fromString("00000001-0000-4000-8000-000000000004"), "ITX-001", "a".repeat(64),
            UUID.fromString("00000001-0000-4000-8000-000000000005"), 7);

    private final HttpClient http = mock(HttpClient.class);
    private final OrderGateClient client = client(Duration.ofSeconds(1));

    @Test
    void sendsTheOrderGateContractAndAcceptsOnlyTheReturnedDecision() throws Exception {
        respond(200, ACCEPTED);
        client.requireAccepted(INVOCATION, "corr-123");
        var captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(captor.capture(), any(HttpResponse.BodyHandler.class));
        var request = captor.getValue();
        assertThat(request.uri().toString()).isEqualTo("https://order.example/internal/v1/saga/gate-invocations");
        assertThat(request.timeout()).contains(Duration.ofSeconds(1));
        assertThat(request.headers().firstValue("Authorization")).contains("Bearer " + TOKEN);
        assertThat(request.headers().firstValue("X-Correlation-Id")).contains("corr-123");
        assertThat(request.headers().firstValue("X-Command-Id")).contains(INVOCATION.commandId().toString());
        assertThat(request.headers().firstValue("Idempotency-Key"))
                .contains("gate:" + INVOCATION.intentId() + ":ITX-001:v1");
        var body = new ObjectMapper().readTree(readBody(request));
        assertThat(body.size()).isEqualTo(11);
        assertThat(body.path("attemptId").isNull()).isTrue();
        assertThat(body.path("operation").asText()).isEqualTo("RESERVE");
        assertThat(body.path("destinationService").asText()).isEqualTo("inventory-service");
        assertThat(body.path("invocationId").asText()).isEqualTo(INVOCATION.invocationId().toString());
        assertThat(body.path("targetTransactionId").asText()).isEqualTo("ITX-001");
        assertThat(body.path("generation").asLong()).isEqualTo(7);
    }

    @ParameterizedTest
    @ValueSource(strings = {"invocation", "generation", "fraction", "reason", "decision-id", "unknown", "extra",
            "duplicate", "timestamp", "missing", "trailing"})
    void invalidDecisionFailsClosed(String variant) {
        String response = switch (variant) {
            case "invocation" -> ACCEPTED.replace("000000000001", "000000000009");
            case "generation" -> ACCEPTED.replace("\"generation\":7", "\"generation\":8");
            case "fraction" -> ACCEPTED.replace("\"generation\":7", "\"generation\":7.0");
            case "reason" -> ACCEPTED.replace("null", "\"STALE_GENERATION\"");
            case "decision-id" -> ACCEPTED.replace("00000001-0000-4000-8000-000000000002", "not-a-uuid");
            case "unknown" -> ACCEPTED.replace("ACCEPTED", "UNKNOWN");
            case "extra" -> ACCEPTED.replace("\"generation\":7", "\"generation\":7,\"extra\":true");
            case "duplicate" -> ACCEPTED.replace("\"generation\":7", "\"generation\":7,\"generation\":7");
            case "timestamp" -> ACCEPTED.replace("2026-12-09T04:00:00Z", "invalidZ");
            case "missing" -> ACCEPTED.replace("\"reasonCode\":null,", "");
            default -> ACCEPTED + "{}";
        };
        respond(200, response);
        assertFailure(client, 503, "SERVICE_UNAVAILABLE");
    }

    @Test
    void handlesDenialWithoutRetry() {
        respond(200, ACCEPTED.replace("ACCEPTED", "DENIED").replace("null", "\"STALE_GENERATION\""));
        assertFailure(client, 409, "GATE_DENIED");
        verify(http).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    void doesNotTreatNonSuccessfulHttpStatusAsAuthority() {
        respond(302, ACCEPTED);
        assertFailure(client, 503, "SERVICE_UNAVAILABLE");
        verify(http).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    void timesOutAndCancelsAnIncompleteExchangeWithoutRetry() {
        var pending = new CompletableFuture<HttpResponse<byte[]>>();
        when(http.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(pending);
        assertFailure(client(Duration.ofMillis(20)), 503, "SERVICE_UNAVAILABLE");
        assertThat(pending.isCancelled()).isTrue();
        verify(http).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    void missingConfigurationDoesNotDispatchAndPlainHttpIsRejected() {
        assertFailure(new OrderGateClient(http, "", "", Duration.ofSeconds(1)), 503, "SERVICE_UNAVAILABLE");
        assertThatThrownBy(() -> new OrderGateClient(http, "http://order.example", TOKEN, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(http);
    }

    private OrderGateClient client(Duration timeout) {
        return new OrderGateClient(http, "https://order.example", TOKEN, timeout);
    }

    @SuppressWarnings("unchecked")
    private void respond(int status, String json) {
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(json.getBytes(StandardCharsets.UTF_8));
        when(http.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
    }

    private static void assertFailure(OrderGateClient client, int status, String code) {
        assertThatThrownBy(() -> client.requireAccepted(INVOCATION, "corr-123"))
                .isInstanceOfSatisfying(InventoryException.class, error -> {
                    assertThat(error.status()).isEqualTo(status);
                    assertThat(error.code()).isEqualTo(code);
                });
    }

    private static byte[] readBody(HttpRequest request) throws Exception {
        var result = new CompletableFuture<byte[]>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer buffer) {
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            @Override public void onError(Throwable failure) { result.completeExceptionally(failure); }
            @Override public void onComplete() { result.complete(bytes.toByteArray()); }
        });
        return result.get(1, TimeUnit.SECONDS);
    }
}
