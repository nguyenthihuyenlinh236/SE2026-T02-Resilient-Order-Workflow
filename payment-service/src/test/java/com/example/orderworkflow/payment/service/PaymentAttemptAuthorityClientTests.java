package com.example.orderworkflow.payment.service;

import static com.example.orderworkflow.payment.service.CaptureAttemptBindingTests.COMMAND;
import static com.example.orderworkflow.payment.service.CaptureAttemptBindingTests.binding;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

class PaymentAttemptAuthorityClientTests {
    private static final String TOKEN = "payment_service_test_token_012345678901234567890";
    private static final Duration BUDGET = Duration.ofMillis(750);
    private final HttpClient http = mock(HttpClient.class);
    private final PaymentAttemptAuthorityClient client = new PaymentAttemptAuthorityClient(
            http, "https://order.example", TOKEN);

    @Test
    void sendsAuthenticatedGetWithoutBodyOrMutationKey() {
        respond(200, binding().toString());
        assertThat(client.lookup(COMMAND, BUDGET).ordinal()).isEqualTo(2);
        var captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(captor.capture(), any(HttpResponse.BodyHandler.class));
        var request = captor.getValue();
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.uri().toString()).isEqualTo(
                "https://order.example/internal/v1/saga/capture-attempt-authorities/" + COMMAND.intentId());
        assertThat(request.timeout()).contains(BUDGET);
        assertThat(request.bodyPublisher()).isEmpty();
        assertThat(request.headers().firstValue("Authorization")).contains("Bearer " + TOKEN);
        assertThat(request.headers().firstValue("X-Correlation-Id")).contains(COMMAND.correlationId());
        assertThat(request.headers().firstValue("X-Command-Id")).contains(COMMAND.commandId().toString());
        assertThat(request.headers().firstValue("Idempotency-Key")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"404,404", "409,409", "302,503", "401,503", "500,503"})
    void mapsDependencyResponsesWithoutGrant(int upstream, int expected) {
        respond(upstream, "");
        expectFailure(BUDGET, expected);
    }

    @Test
    void cancelsExchangeWhenResponseDoesNotFinishInBudget() {
        var pending = new CompletableFuture<HttpResponse<byte[]>>();
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(pending);
        expectFailure(Duration.ofMillis(25), 503);
        assertThat(pending).isCancelled();
    }

    @Test
    void rejectsExpiredBudgetBeforeHttp() {
        expectFailure(Duration.ZERO, 503);
        verifyNoInteractions(http);
    }

    private void expectFailure(Duration remaining, int status) {
        assertThatThrownBy(() -> client.lookup(COMMAND, remaining))
                .isInstanceOfSatisfying(PaymentException.class, error -> assertThat(error.status()).isEqualTo(status));
    }

    @SuppressWarnings("unchecked")
    private void respond(int status, String body) {
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
    }
}
