package com.example.orderworkflow.payment.service;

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

class PaymentOrderGateClientTests {
    private static final String TOKEN = "payment_service_test_token_012345678901234567890";
    private static final String ACCEPTED = """
            {"invocationId":"00000001-0000-4000-8000-000000000001","decisionId":"00000001-0000-4000-8000-000000000002",
             "decision":"ACCEPTED","reasonCode":null,"decidedAt":"2026-12-09T04:00:00Z","generation":7}
            """;
    private static final UUID INVOCATION_ID = UUID.fromString("00000001-0000-4000-8000-000000000001");
    private static final UUID TARGET_ID = UUID.fromString("00000001-0000-4000-8000-000000000006");
    private static final CanonicalCaptureCommand COMMAND = new CanonicalCaptureCommand(
            UUID.fromString("00000001-0000-4000-8000-000000000004"), "corr-123",
            UUID.fromString("00000001-0000-4000-8000-000000000003"),
            UUID.fromString("00000001-0000-4000-8000-000000000005"), 7, "a".repeat(64), "ORD-001",
            UUID.fromString("00000004-0000-4000-8000-000000000001"),
            UUID.fromString("00000003-0000-4000-8000-000000000001"), "OWNER-1", "100.00", "VND", "capture-key");

    private final HttpClient http = mock(HttpClient.class);
    private final PaymentOrderGateClient client = client(Duration.ofSeconds(1));

    @Test
    void sendsTheOrderGateContractAndAcceptsOnlyTheReturnedDecision() throws Exception {
        respond(200, ACCEPTED);
        client.requireAccepted(COMMAND, INVOCATION_ID, TARGET_ID);
        var captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(captor.capture(), any(HttpResponse.BodyHandler.class));
        var request = captor.getValue();
        assertThat(request.uri().toString()).isEqualTo("https://order.example/internal/v1/saga/gate-invocations");
        assertThat(request.timeout()).contains(Duration.ofSeconds(1));
        assertThat(request.headers().firstValue("Authorization")).contains("Bearer " + TOKEN);
        assertThat(request.headers().firstValue("X-Correlation-Id")).contains("corr-123");
        assertThat(request.headers().firstValue("X-Command-Id")).contains(COMMAND.commandId().toString());
        assertThat(request.headers().firstValue("Idempotency-Key"))
                .contains("gate:" + COMMAND.intentId() + ":" + TARGET_ID + ":v1");
        var body = new ObjectMapper().readTree(readBody(request));
        assertThat(body.size()).isEqualTo(11);
        assertThat(body.path("attemptId").asText()).isEqualTo(COMMAND.attemptId().toString());
        assertThat(body.path("operation").asText()).isEqualTo("CAPTURE");
        assertThat(body.path("destinationService").asText()).isEqualTo("payment-service");
        assertThat(body.path("invocationId").asText()).isEqualTo(INVOCATION_ID.toString());
        assertThat(body.path("targetTransactionId").asText()).isEqualTo(TARGET_ID.toString());
        assertThat(body.path("orderId").asText()).isEqualTo(COMMAND.orderId());
        assertThat(body.path("intentId").asText()).isEqualTo(COMMAND.intentId().toString());
        assertThat(body.path("commandId").asText()).isEqualTo(COMMAND.commandId().toString());
        assertThat(body.path("claimToken").asText()).isEqualTo(COMMAND.claimToken().toString());
        assertThat(body.path("payloadHash").asText()).isEqualTo(COMMAND.payloadHash());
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
        assertFailure(new PaymentOrderGateClient(http, "", "", Duration.ofSeconds(1)), 503, "SERVICE_UNAVAILABLE");
        assertThatThrownBy(() -> new PaymentOrderGateClient(http, "http://order.example", TOKEN, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(http);
    }

    @Test
    @SuppressWarnings("unchecked")
    void oversizedResponseCancelsBodyAndFailsClosed() {
        var subscription = mock(Flow.Subscription.class);
        when(http.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
            HttpResponse.BodyHandler<byte[]> handler = call.getArgument(1);
            var subscriber = handler.apply(mock(HttpResponse.ResponseInfo.class));
            subscriber.onSubscribe(subscription);
            subscriber.onNext(java.util.List.of(ByteBuffer.allocate(16 * 1024 + 1)));
            return subscriber.getBody().toCompletableFuture().thenApply(bytes -> mock(HttpResponse.class));
        });
        assertFailure(client, 503, "SERVICE_UNAVAILABLE");
        verify(subscription).cancel();
        verify(http).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void captureClosureBindsOriginalAttemptAndHashWithFreshGateIdentityForEachTransaction() {
        UUID closureIntent = UUID.randomUUID();
        UUID closureCommand = UUID.randomUUID();
        var closureHash = "b".repeat(64);
        when(http.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            var body = new ObjectMapper().readTree(readBody(request));
            assertThat(body.size()).isEqualTo(11);
            assertThat(body.path("operation").asText()).isEqualTo("CLOSURE");
            assertThat(body.path("intentId").asText()).isEqualTo(closureIntent.toString());
            assertThat(body.path("commandId").asText()).isEqualTo(closureCommand.toString());
            assertThat(body.path("attemptId").asText()).isEqualTo(COMMAND.attemptId().toString());
            assertThat(body.path("payloadHash").asText()).isEqualTo(COMMAND.payloadHash());
            assertThat(request.headers().allValues("X-Command-Id")).containsExactly(closureCommand.toString());
            assertThat(request.headers().allValues("X-Closure-Intent-Id")).containsExactly(closureIntent.toString());
            assertThat(request.headers().allValues("X-Closure-Command-Id")).containsExactly(closureCommand.toString());
            assertThat(request.headers().allValues("X-Closure-Request-Hash")).containsExactly(closureHash);
            assertThat(request.headers().allValues("Idempotency-Key")).containsExactly(
                    "gate:" + closureIntent + ":" + body.path("targetTransactionId").asText() + ":v1");
            HttpResponse<byte[]> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(200);
            when(response.body()).thenReturn(ACCEPTED.replace(INVOCATION_ID.toString(),
                    body.path("invocationId").asText()).getBytes(StandardCharsets.UTF_8));
            return CompletableFuture.completedFuture(response);
        });
        var first = client.requireCaptureClosureAccepted(COMMAND.orderId(), closureIntent, closureCommand,
                COMMAND.attemptId(), COMMAND.payloadHash(), closureHash, COMMAND.claimToken(), 7, COMMAND.correlationId());
        var next = client.requireCaptureClosureAccepted(COMMAND.orderId(), closureIntent, closureCommand,
                COMMAND.attemptId(), COMMAND.payloadHash(), closureHash, COMMAND.claimToken(), 7, COMMAND.correlationId());
        assertThat(next.invocationId()).isNotEqualTo(first.invocationId());
        assertThat(next.targetTransactionId()).isNotEqualTo(first.targetTransactionId());
        assertThat(first.generation()).isEqualTo(7);
        assertThat(first.decisionId().toString()).isEqualTo("00000001-0000-4000-8000-000000000002");
    }

    @ParameterizedTest
    @ValueSource(strings = {"invocation", "generation", "denied", "extra", "duplicate", "trailing", "oversized", "http404"})
    @SuppressWarnings("unchecked")
    void closureRejectsInvalidOrDeniedAuthorityWithoutRetry(String variant) {
        when(http.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            var body = new ObjectMapper().readTree(readBody(request));
            String valid = ACCEPTED.replace(INVOCATION_ID.toString(), body.path("invocationId").asText());
            String invalid = switch (variant) {
                case "invocation" -> ACCEPTED;
                case "generation" -> valid.replace("\"generation\":7", "\"generation\":8");
                case "denied" -> valid.replace("ACCEPTED", "DENIED").replace("null", "\"STALE_GENERATION\"");
                case "extra" -> valid.replace("\"generation\":7", "\"generation\":7,\"extra\":true");
                case "duplicate" -> valid.replace("\"generation\":7", "\"generation\":7,\"generation\":7");
                case "trailing" -> valid + "{}";
                case "oversized" -> " ".repeat(16 * 1024 + 1);
                default -> valid;
            };
            HttpResponse.BodyHandler<byte[]> handler = call.getArgument(1);
            var subscriber = handler.apply(mock(HttpResponse.ResponseInfo.class));
            subscriber.onSubscribe(mock(Flow.Subscription.class));
            subscriber.onNext(java.util.List.of(ByteBuffer.wrap(invalid.getBytes(StandardCharsets.UTF_8))));
            subscriber.onComplete();
            return subscriber.getBody().toCompletableFuture().thenApply(bytes -> {
                HttpResponse<byte[]> response = mock(HttpResponse.class);
                when(response.statusCode()).thenReturn("http404".equals(variant) ? 404 : 200);
                when(response.body()).thenReturn(bytes);
                return response;
            });
        });
        assertThatThrownBy(() -> invokeClosure(client))
                .isInstanceOfSatisfying(PaymentException.class, error -> {
                    assertThat(error.status()).isEqualTo("denied".equals(variant) ? 409 : 503);
                    assertThat(error.code()).isEqualTo("denied".equals(variant) ? "GATE_DENIED" : "SERVICE_UNAVAILABLE");
                });
        verify(http).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    void closureLostResponseCancelsExchangeAndDoesNotRetry() {
        var pending = new CompletableFuture<HttpResponse<byte[]>>();
        when(http.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(pending);
        assertThatThrownBy(() -> invokeClosure(client(Duration.ofMillis(20))))
                .isInstanceOfSatisfying(PaymentException.class, error -> assertThat(error.status()).isEqualTo(503));
        assertThat(pending.isCancelled()).isTrue();
        verify(http).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }

    @Test
    void closureWithoutConfiguredCredentialsDoesNotDispatch() {
        assertThatThrownBy(() -> invokeClosure(new PaymentOrderGateClient(http, "", "", Duration.ofSeconds(1))))
                .isInstanceOfSatisfying(PaymentException.class, error -> assertThat(error.status()).isEqualTo(503));
        verifyNoInteractions(http);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null-order", "order", "null-correlation", "correlation", "blank-correlation", "comma", "h", "k", "generation"})
    void closureInvalidInputsFailBeforeNetwork(String variant) {
        String order = "null-order".equals(variant) ? null : "order".equals(variant) ? "invalid order" : COMMAND.orderId();
        String correlation = switch (variant) {
            case "null-correlation" -> null;
            case "blank-correlation" -> "   ";
            case "correlation" -> "corr\r\nInjected: value";
            case "comma" -> "one,two";
            default -> COMMAND.correlationId();
        };
        assertThatThrownBy(() -> client.requireCaptureClosureAccepted(order, UUID.randomUUID(), UUID.randomUUID(),
                COMMAND.attemptId(), "h".equals(variant) ? "bad" : COMMAND.payloadHash(),
                "k".equals(variant) ? "bad" : "b".repeat(64), COMMAND.claimToken(),
                "generation".equals(variant) ? 0 : 7, correlation))
                .isInstanceOfSatisfying(PaymentException.class, error -> {
                    assertThat(error.status()).isEqualTo(400);
                    assertThat(error.code()).isEqualTo(java.util.Set.of("h", "k").contains(variant)
                            ? "INVALID_PAYLOAD_HASH" : "VALIDATION_ERROR");
                });
        verifyNoInteractions(http);
    }

    private static PaymentOrderGateClient.AcceptedDecision invokeClosure(PaymentOrderGateClient gate) {
        return gate.requireCaptureClosureAccepted(COMMAND.orderId(), UUID.randomUUID(), UUID.randomUUID(),
                COMMAND.attemptId(), COMMAND.payloadHash(), "b".repeat(64), COMMAND.claimToken(), 7, COMMAND.correlationId());
    }

    private PaymentOrderGateClient client(Duration timeout) {
        return new PaymentOrderGateClient(http, "https://order.example", TOKEN, timeout);
    }

    @SuppressWarnings("unchecked")
    private void respond(int status, String json) {
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(json.getBytes(StandardCharsets.UTF_8));
        when(http.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
    }

    private static void assertFailure(PaymentOrderGateClient client, int status, String code) {
        assertThatThrownBy(() -> client.requireAccepted(COMMAND, INVOCATION_ID, TARGET_ID))
                .isInstanceOfSatisfying(PaymentException.class, error -> {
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
