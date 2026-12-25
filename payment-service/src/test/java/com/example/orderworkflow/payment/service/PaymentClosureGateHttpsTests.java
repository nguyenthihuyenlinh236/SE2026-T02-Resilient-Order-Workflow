package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Real TLS transport to an isolated protocol peer; the peer does not supply Order runtime authority. */
class PaymentClosureGateHttpsTests {
    @Test
    void sendsAuthenticatedClosureOverTlsAndRejectsLostOrDeniedDecisions() throws Exception {
        try (var peer = new EvidenceHttpsFixture()) {
            var token = "payment_closure_fixture_token_012345678901234567890";
            var http = HttpClient.newBuilder().sslContext(peer.clientTls).connectTimeout(Duration.ofSeconds(1))
                    .followRedirects(HttpClient.Redirect.NEVER).build();
            var gate = new PaymentOrderGateClient(http, peer.origin(), token, Duration.ofSeconds(2));
            var cIntent = UUID.randomUUID();
            var cCommand = UUID.randomUUID();
            var attempt = UUID.randomUUID();
            var claim = UUID.randomUUID();
            var decision = UUID.randomUUID();
            peer.replies.add(request -> new EvidenceHttpsFixture.Reply(200, new ObjectMapper().createObjectNode()
                    .put("invocationId", request.body().path("invocationId").asText())
                    .put("decisionId", decision.toString()).put("decision", "ACCEPTED").putNull("reasonCode")
                    .put("decidedAt", "2026-12-20T00:00:00Z").put("generation", 7).toString()));
            var accepted = gate.requireCaptureClosureAccepted("ORD-1", cIntent, cCommand, attempt,
                    "a".repeat(64), "b".repeat(64), claim, 7, "corr closure");
            assertThat(accepted.decisionId()).isEqualTo(decision);
            var sent = peer.requests.remove();
            assertThat(sent.headers().get("X-Correlation-Id")).containsExactly("corr closure");
            assertThat(sent.method()).isEqualTo("POST");
            assertThat(sent.path()).isEqualTo("/internal/v1/saga/gate-invocations");
            assertThat(sent.headers().get("Authorization")).containsExactly("Bearer " + token);
            assertThat(sent.headers().get("X-Closure-Intent-Id")).containsExactly(cIntent.toString());
            assertThat(sent.headers().get("X-Closure-Command-Id")).containsExactly(cCommand.toString());
            assertThat(sent.headers().get("X-Closure-Request-Hash")).containsExactly("b".repeat(64));
            assertThat(sent.body().path("operation").asText()).isEqualTo("CLOSURE");
            assertThat(sent.body().path("attemptId").asText()).isEqualTo(attempt.toString());
            assertThat(sent.body().path("payloadHash").asText()).isEqualTo("a".repeat(64));

            peer.replies.add(request -> new EvidenceHttpsFixture.Reply(200, new ObjectMapper().createObjectNode()
                    .put("invocationId", request.body().path("invocationId").asText())
                    .put("decisionId", UUID.randomUUID().toString()).put("decision", "DENIED")
                    .put("reasonCode", "STALE_GENERATION").put("decidedAt", "2026-12-20T00:00:01Z")
                    .put("generation", 7).toString()));
            assertThatThrownBy(() -> gate.requireCaptureClosureAccepted("ORD-1", cIntent, cCommand, attempt,
                    "a".repeat(64), "b".repeat(64), claim, 7, "corr closure"))
                    .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.code()).isEqualTo("GATE_DENIED"));
            var denied = peer.requests.remove();
            assertThat(denied.body().path("invocationId").asText()).isNotEqualTo(accepted.invocationId().toString());
            assertThat(denied.body().path("targetTransactionId").asText()).isNotEqualTo(accepted.targetTransactionId().toString());

            peer.replies.add(request -> null);
            assertThatThrownBy(() -> gate.requireCaptureClosureAccepted("ORD-1", cIntent, cCommand, attempt,
                    "a".repeat(64), "b".repeat(64), claim, 7, "corr closure"))
                    .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.status()).isEqualTo(503));
            assertThat(peer.requests).hasSize(1);
        }
    }
}
