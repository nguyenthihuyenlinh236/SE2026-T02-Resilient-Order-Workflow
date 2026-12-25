package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Action;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Claim;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Failure;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.PostDisposition;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Queue;
import com.example.orderworkflow.payment.service.PaymentEvidenceHttpsClient.Reply;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.TransactionSystemException;

class PaymentEvidenceSenderTests {
    private static final String TOKEN = "payment_fixture_sender_token_012345678901234567";
    private static final String RECEIVED = "2026-12-17T00:00:00Z";
    private final PaymentEvidenceDeliveryClaims claims = mock(PaymentEvidenceDeliveryClaims.class);
    private final PaymentEffectRepository proofs = mock(PaymentEffectRepository.class);
    private final PaymentEvidenceHttpsClient client = mock(PaymentEvidenceHttpsClient.class);
    private final PaymentEvidenceSender sender = new PaymentEvidenceSender(claims, proofs, client);
    private final ObjectMapper json = new ObjectMapper();
    private final JsonNode envelope = json.createObjectNode()
            .put("evidenceId", "evidence-1").put("operation", "CAPTURE").put("commandId", UUID.randomUUID().toString())
            .put("resourceVersion", BigInteger.ONE);

    @ParameterizedTest
    @EnumSource(Action.class)
    void untrustedCaHoldsWithoutSendingAnHttpRequest(Action action) throws Exception {
        try (var https = new EvidenceHttpsFixture()) {
            var realClient = new PaymentEvidenceHttpsClient(https.origin(), TOKEN, null);
            try {
                var claim = prepare(action);
                var actualSender = new PaymentEvidenceSender(claims, proofs, realClient);
                assertThat(actualSender.runOnce()).isTrue();
                verifyTlsHoldAndNoRetry(claim);
                verify(claims).claimNext(any(Queue.class));
                when(claims.claimNext(any(Queue.class))).thenReturn(Optional.empty());
                assertThat(actualSender.runOnce()).isFalse();
                assertThat(https.requests).isEmpty();
            } finally {
                realClient.close();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Action.class)
    void wrappedHostnameVerificationFailureHolds(Action action) throws Exception {
        var claim = prepare(action);
        when(client.exchange(claim, envelope))
                .thenThrow(new IOException("transport wrapper", new SSLPeerUnverifiedException("fixture mismatch")));
        assertThat(sender.runOnce()).isTrue();
        verifyTlsHoldAndNoRetry(claim);
        verify(client).exchange(claim, envelope);
        verifyNoMoreInteractions(client);
    }

    @ParameterizedTest
    @EnumSource(Action.class)
    void wrappedTlsTimeoutStillRetries(Action action) throws Exception {
        var claim = prepare(action);
        when(client.exchange(claim, envelope))
                .thenThrow(new SSLException("fixture timeout", new SocketTimeoutException()));
        assertThat(sender.runOnce()).isTrue();
        verify(claims).retry(claim, action == Action.POST ? Action.GET : Action.POST,
                action == Action.POST ? Failure.POST_UNCERTAIN : Failure.GET_UNCONFIRMED);
        verify(client).exchange(claim, envelope);
        verifyNoMoreInteractions(client);
    }

    private void verifyTlsHoldAndNoRetry(Claim claim) {
        verify(claims).hold(claim, claim.action() == Action.POST ? Failure.POST_UNAUTHENTICATED : Failure.GET_CLIENT_ERROR);
        verify(claims, org.mockito.Mockito.never()).retry(any(), any(), any());
    }

    @Test
    void senderAndClientAreAbsentByDefault() {
        new ApplicationContextRunner().withUserConfiguration(PaymentEvidenceSender.class, PaymentEvidenceHttpsClient.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(PaymentEvidenceSender.class);
                    assertThat(context).doesNotHaveBean(PaymentEvidenceHttpsClient.class);
                });
    }

    @Test
    void localProofMismatchHoldsWithoutHttps() {
        var claim = prepare(Action.POST);
        when(proofs.findDeliveryEnvelope(claim)).thenReturn(Optional.empty());

        assertThat(sender.runOnce()).isTrue();

        verify(claims).hold(claim, Failure.LOCAL_PROOF_MISMATCH);
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @CsvSource({"400,POST_INVALID_REQUEST", "401,POST_UNAUTHENTICATED", "403,POST_FORBIDDEN",
            "404,POST_BINDING_NOT_FOUND", "409,POST_CONFLICT"})
    void postRejectionsHold(int status, Failure failure) throws Exception {
        var claim = prepare(Action.POST);
        when(client.exchange(claim, envelope)).thenReturn(new Reply(status, null));

        assertThat(sender.runOnce()).isTrue();

        verify(claims).hold(claim, failure);
        verify(client).exchange(claim, envelope);
        verifyNoMoreInteractions(client);
    }

    @Test
    void lostPostReplySchedulesGetWithoutAnotherRequest() throws Exception {
        var claim = prepare(Action.POST);
        when(client.exchange(claim, envelope)).thenThrow(new IOException("fixture response loss"));

        assertThat(sender.runOnce()).isTrue();

        verify(claims).retry(claim, Action.GET, Failure.POST_UNCERTAIN);
        verify(client).exchange(claim, envelope);
        verifyNoMoreInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(ints = {404, 503})
    void unconfirmedGetSchedulesPost(int status) throws Exception {
        var claim = prepare(Action.GET);
        when(client.exchange(claim, envelope)).thenReturn(new Reply(status, null));

        assertThat(sender.runOnce()).isTrue();

        verify(claims).retry(claim, Action.POST, Failure.GET_UNCONFIRMED);
        verify(client).exchange(claim, envelope);
        verifyNoMoreInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"evidence\":{\"evidenceId\":\"other\"},\"receivedAt\":\"2026-12-17T00:00:00Z\"}",
            "{\"evidence\":", ""})
    void invalidGetProofHolds(String body) throws Exception {
        var claim = prepare(Action.GET);
        when(client.exchange(claim, envelope)).thenReturn(new Reply(200, body.isEmpty() ? null : bytes(body)));

        assertThat(sender.runOnce()).isTrue();

        verify(claims).hold(claim, Failure.GET_INVALID_PROOF);
    }

    @Test
    void getAuthErrorHolds() throws Exception {
        var claim = prepare(Action.GET);
        when(client.exchange(claim, envelope)).thenReturn(new Reply(401, null));

        assertThat(sender.runOnce()).isTrue();

        verify(claims).hold(claim, Failure.GET_CLIENT_ERROR);
    }

    @Test
    void ambiguousCompletionReadsDurableStateBeforeAnotherClaimCanSend() throws Exception {
        var claim = prepare(Action.POST);
        when(client.exchange(claim, envelope)).thenReturn(new Reply(202, bytes(receipt())));
        when(claims.completePost(claim, PostDisposition.DUPLICATE, Instant.parse(RECEIVED)))
                .thenThrow(new TransactionSystemException("fixture uncertain commit"));
        when(claims.findState(claim.deliveryId())).thenReturn(Optional.of("DELIVERED"));

        assertThat(sender.runOnce()).isTrue();

        verify(claims).findState(claim.deliveryId());
        verify(client).exchange(claim, envelope);
        verifyNoMoreInteractions(client);
    }

    @Test
    void httpsPostAndGetSendOneRequestPerClaimAndCompleteMatchingReplies() throws Exception {
        try (var https = new EvidenceHttpsFixture()) {
            var realClient = new PaymentEvidenceHttpsClient(https.origin(), TOKEN, https.clientTls);
            try {
                var actualSender = new PaymentEvidenceSender(claims, proofs, realClient);
                var post = prepare(Action.POST);
                https.replies.add(request -> new EvidenceHttpsFixture.Reply(202, receipt()));
                assertThat(actualSender.runOnce()).isTrue();
                assertThat(https.requests).hasSize(1);
                var sentPost = https.requests.remove();
                assertThat(sentPost.method()).isEqualTo("POST");
                assertThat(sentPost.path()).isEqualTo("/internal/v1/saga/evidence");
                assertThat(sentPost.headers().getFirst("Authorization")).isEqualTo("Bearer " + TOKEN);
                assertThat(sentPost.headers().getFirst("Idempotency-Key"))
                        .isEqualTo("evidence:payment-service:CAPTURE:evidence-1:v1");
                assertThat(sentPost.headers().getFirst("X-Command-Id")).isEqualTo(envelope.path("commandId").asText());
                assertThat(sentPost.headers().getFirst("X-Correlation-Id")).isEqualTo(post.correlationId());
                verify(claims).completePost(post, PostDisposition.DUPLICATE, Instant.parse(RECEIVED));

                var get = prepare(Action.GET);
                https.replies.add(request -> new EvidenceHttpsFixture.Reply(200,
                        "{\"evidence\":" + envelope + ",\"receivedAt\":\"" + RECEIVED + "\"}"));
                assertThat(actualSender.runOnce()).isTrue();
                assertThat(https.requests).hasSize(1);
                var sentGet = https.requests.remove();
                assertThat(sentGet.method()).isEqualTo("GET");
                assertThat(sentGet.path()).isEqualTo("/internal/v1/saga/evidence/evidence-1");
                assertThat(sentGet.headers().getFirst("X-Correlation-Id")).isEqualTo(get.correlationId());
                verify(claims).completeGet(get, Instant.parse(RECEIVED));
            } finally {
                realClient.close();
            }
        }
    }

    @Test
    void httpsClientDoesNotFollowRedirects() throws Exception {
        try (var https = new EvidenceHttpsFixture()) {
            var realClient = new PaymentEvidenceHttpsClient(https.origin(), TOKEN, https.clientTls);
            try {
                var claim = prepare(Action.GET);
                https.replies.add(request -> new EvidenceHttpsFixture.Reply(307, "", https.origin() + "/different"));
                https.replies.add(request -> new EvidenceHttpsFixture.Reply(200, "{}"));
                assertThat(realClient.exchange(claim, envelope).status()).isEqualTo(307);
                assertThat(https.requests).hasSize(1);
            } finally {
                realClient.close();
            }
        }
    }


    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void matchingGetAcceptsLocalIntegerNode(boolean longNode) throws Exception {
        var claim = prepare(Action.GET);
        var local = json.createObjectNode();
        local.setAll((com.fasterxml.jackson.databind.node.ObjectNode) envelope);

        if (longNode) {
            local.put("resourceVersion", 1L);
        } else {
            local.put("resourceVersion", 1);
        }

        local.putNull("resourceId");
        local.putNull("amount");
        local.put("status", "NO_EFFECT");

        when(proofs.findDeliveryEnvelope(claim))
                .thenReturn(Optional.of(local));

        when(client.exchange(claim, local))
                .thenReturn(new Reply(200, bytes(
                        "{\"evidence\":" + local
                                + ",\"receivedAt\":\"" + RECEIVED + "\"}")));

        assertThat(sender.runOnce()).isTrue();

        verify(claims).completeGet(claim, Instant.parse(RECEIVED));
        verify(claims, org.mockito.Mockito.never()).hold(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "1.0", "\"1\"", "null"})
    void changedGetResourceVersionStillHolds(String version) throws Exception {
        var claim = prepare(Action.GET);
        var changed = json.createObjectNode();
        changed.setAll((com.fasterxml.jackson.databind.node.ObjectNode) envelope);
        changed.set("resourceVersion", json.readTree(version));

        when(client.exchange(claim, envelope))
                .thenReturn(new Reply(200, bytes(
                        "{\"evidence\":" + changed
                                + ",\"receivedAt\":\"" + RECEIVED + "\"}")));

        assertThat(sender.runOnce()).isTrue();

        verify(claims).hold(claim, Failure.GET_INVALID_PROOF);
        verify(claims, org.mockito.Mockito.never()).completeGet(any(), any());
    }


    @ParameterizedTest
    @ValueSource(strings = {
            "missing", "extra", "hash", "identity", "duplicate", "trailing"
    })
    void exactGetProofRejectsStructuralAndWireMismatch(String kind) throws Exception {
        var claim = prepare(Action.GET);
        var local = envelope.deepCopy();
        var expected = (com.fasterxml.jackson.databind.node.ObjectNode) local;
        expected.put("evidenceHash", "a".repeat(64));

        when(proofs.findDeliveryEnvelope(claim))
                .thenReturn(Optional.of(expected));

        var changed = expected.deepCopy();

        switch (kind) {
            case "missing" -> changed.remove("operation");
            case "extra" -> changed.put("unexpected", true);
            case "hash" -> changed.put("evidenceHash", "b".repeat(64));
            case "identity" -> changed.put("commandId", UUID.randomUUID().toString());
            default -> { }
        }

        String body = "{\"evidence\":" + changed
                + ",\"receivedAt\":\"" + RECEIVED + "\"}";

        if (kind.equals("duplicate")) {
            body = body.replace("\"resourceVersion\":1",
                    "\"resourceVersion\":1,\"resourceVersion\":1");
            assertThat(body).contains("\"resourceVersion\":1,\"resourceVersion\":1");
        } else if (kind.equals("trailing")) {
            body += "{}";
        }

        when(client.exchange(claim, expected))
                .thenReturn(new Reply(200, bytes(body)));

        assertThat(sender.runOnce()).isTrue();

        verify(claims).hold(claim, Failure.GET_INVALID_PROOF);
        verify(claims, org.mockito.Mockito.never()).completeGet(any(), any());
    }

    private Claim prepare(Action action) {
        var claim = new Claim(UUID.randomUUID(), UUID.randomUUID(), "original-correlation", action, 1,
                Instant.now().plusSeconds(15));
        when(claims.claimNext(any(Queue.class))).thenReturn(Optional.of(claim));
        when(proofs.findDeliveryEnvelope(claim)).thenReturn(Optional.of(envelope));
        return claim;
    }

    private static String receipt() {
        return "{\"evidenceId\":\"evidence-1\",\"disposition\":\"DUPLICATE\",\"receivedAt\":\"" + RECEIVED + "\"}";
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
