package com.example.orderworkflow.payment.service;

import com.example.orderworkflow.payment.repository.CaptureSqlDeadline;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Action;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Claim;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Failure;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.PostDisposition;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Queue;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLPeerUnverifiedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicit experimental pump. No scheduler calls this sender. */
@Service
@ConditionalOnProperty(name = "payment.evidence-delivery.fixture-sender-enabled", havingValue = "true")
public class PaymentEvidenceSender {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentEvidenceSender.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);

    private final PaymentEvidenceDeliveryClaims claims;
    private final PaymentEffectRepository proofs;
    private final PaymentEvidenceHttpsClient client;
    private final Semaphore slots = new Semaphore(2);
    private final AtomicInteger polls = new AtomicInteger();

    PaymentEvidenceSender(PaymentEvidenceDeliveryClaims claims, PaymentEffectRepository proofs,
            PaymentEvidenceHttpsClient client) {
        this.claims = claims;
        this.proofs = proofs;
        this.client = client;
    }

    /** Processes at most one claim and makes at most one HTTPS request. */
    public boolean runOnce() {
        return runOnce(null);
    }

    boolean runDemoOnce(PaymentDemoAdmissionCapability demo) {
        return runOnce(java.util.Objects.requireNonNull(demo));
    }

    private boolean runOnce(PaymentDemoAdmissionCapability demo) {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                || TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Evidence sender must run outside a Payment transaction");
        }
        if (!slots.tryAcquire()) return false;
        try {
            boolean expired = (polls.getAndIncrement() & 1) != 0;
            var claim = claims.claimNext(expired ? Queue.EXPIRED : Queue.DUE);
            if (claim.isEmpty()) return false;
            Claim active = claim.orElseThrow();
            try {
                deliver(active, demo);
            } catch (DataAccessException | TransactionException uncertain) {
                // A failed commit can still have persisted the transition. Recovery uses the durable row.
                var state = claims.findState(active.deliveryId());
                LOG.warn("Payment Evidence delivery deliveryId={} reconciledState={}",
                        active.deliveryId(), state.orElse("MISSING"));
            }
            return true;
        } finally {
            slots.release();
        }
    }

    private void deliver(
            Claim claim, PaymentDemoAdmissionCapability demo) {
        long deadline = System.nanoTime() + Duration.ofSeconds(1).toNanos();
        var envelope = CaptureSqlDeadline.within(() -> proofTimeRemaining(deadline),
                () -> demo == null
                        ? proofs.findDeliveryEnvelope(claim)
                        : proofs.findDemoDeliveryEnvelope(
                                claim, demo.sessionId(),
                                demo.principalId(), demo.maxAttempts()));
        // In particular, a result whose read-only commit returned late cannot start HTTPS.
        proofTimeRemaining(deadline);
        if (envelope.isEmpty()) {
            hold(claim, Failure.LOCAL_PROOF_MISMATCH);
            return;
        }
        JsonNode evidence = envelope.orElseThrow();
        PaymentEvidenceHttpsClient.Reply reply;
        try {
            reply = client.exchange(claim, evidence);
        } catch (IOException unavailable) {
            if (isPeerVerificationFailure(unavailable)) {
                hold(claim, claim.action() == Action.POST ? Failure.POST_UNAUTHENTICATED : Failure.GET_CLIENT_ERROR);
            } else {
                retryUnconfirmed(claim);
            }
            return;
        }
        if (claim.action() == Action.POST) handlePost(claim, evidence, reply);
        else handleGet(claim, evidence, reply);
    }

    private static boolean isPeerVerificationFailure(IOException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof CertificateException || cause instanceof SSLPeerUnverifiedException) {
                return true;
            }
        }
        return false;
    }

    private static Duration proofTimeRemaining(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining < 1_000_000) {
            throw new QueryTimeoutException("Payment Evidence proof-read deadline expired");
        }
        return Duration.ofNanos(remaining);
    }

    private void handlePost(Claim claim, JsonNode evidence, PaymentEvidenceHttpsClient.Reply reply) {
        if (reply.status() == 202) {
            try {
                var receipt = decode(reply.body());
                if (receipt.size() == 3 && evidence.path("evidenceId").equals(receipt.get("evidenceId"))) {
                    var disposition = PostDisposition.valueOf(receipt.path("disposition").asText());
                    var received = receivedAt(receipt);
                    if (claims.completePost(claim, disposition, received) && disposition == PostDisposition.STALE) {
                        LOG.warn("Payment Evidence delivery deliveryId={} disposition=STALE", claim.deliveryId());
                    }
                    return;
                }
            } catch (IOException | IllegalArgumentException | DateTimeParseException invalid) {
                // An invalid receipt cannot tell us whether Order committed the evidence.
            }
        }
        var failure = switch (reply.status()) {
            case 400 -> Failure.POST_INVALID_REQUEST;
            case 401 -> Failure.POST_UNAUTHENTICATED;
            case 403 -> Failure.POST_FORBIDDEN;
            case 404 -> Failure.POST_BINDING_NOT_FOUND;
            case 409 -> Failure.POST_CONFLICT;
            default -> Failure.POST_UNCERTAIN;
        };
        if (failure == Failure.POST_UNCERTAIN) retryUnconfirmed(claim);
        else hold(claim, failure);
    }

    private void handleGet(Claim claim, JsonNode evidence, PaymentEvidenceHttpsClient.Reply reply) {
        if (reply.status() == 200) {
            try {
                var stored = decode(reply.body());
                var expected = JSON.readTree(evidence.toString());
                if (stored.size() == 2 && expected.equals(stored.get("evidence"))) {
                    claims.completeGet(claim, receivedAt(stored));
                    return;
                }
            } catch (IOException | DateTimeParseException invalid) {
                // A malformed 200 response is not proof of a matching Order record.
            }
            hold(claim, Failure.GET_INVALID_PROOF);
        } else if (reply.status() >= 300 && reply.status() < 500
                && reply.status() != 404 && reply.status() != 408 && reply.status() != 429) {
            hold(claim, Failure.GET_CLIENT_ERROR);
        } else {
            retryUnconfirmed(claim);
        }
    }

    private void retryUnconfirmed(Claim claim) {
        if (claim.action() == Action.POST) claims.retry(claim, Action.GET, Failure.POST_UNCERTAIN);
        else claims.retry(claim, Action.POST, Failure.GET_UNCONFIRMED);
    }

    private void hold(Claim claim, Failure failure) {
        if (claims.hold(claim, failure)) {
            LOG.warn("Payment Evidence delivery deliveryId={} state=HELD code={}", claim.deliveryId(), failure);
        }
    }

    private static JsonNode decode(byte[] body) throws IOException {
        if (body == null) throw new IOException("Missing or oversized Evidence response");
        var parsed = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString());
        if (parsed == null || !parsed.isObject()) throw new IOException("Expected Evidence response object");
        return parsed;
    }

    private static Instant receivedAt(JsonNode node) {
        String value = node.path("receivedAt").textValue();
        if (value == null || !value.endsWith("Z")) throw new DateTimeParseException("Expected UTC timestamp", "", 0);
        return Instant.parse(value);
    }
}
