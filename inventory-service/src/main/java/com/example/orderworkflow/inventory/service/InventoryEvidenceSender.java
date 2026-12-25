package com.example.orderworkflow.inventory.service;

import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.Action;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.Claim;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.Failure;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.PostDisposition;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.Queue;
import com.example.orderworkflow.inventory.repository.InventoryJournalProofs;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicit experimental pump. No scheduler calls this sender. */
@Service
@ConditionalOnProperty(name = "inventory.evidence-delivery.fixture-sender-enabled", havingValue = "true")
public class InventoryEvidenceSender {
    private static final Logger LOG = LoggerFactory.getLogger(InventoryEvidenceSender.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);

    private final InventoryEvidenceDeliveryClaims claims;
    private final InventoryJournalProofs proofs;
    private final InventoryEvidenceHttpsClient client;
    private final Semaphore slots = new Semaphore(2);
    private final AtomicInteger polls = new AtomicInteger();

    InventoryEvidenceSender(InventoryEvidenceDeliveryClaims claims, InventoryJournalProofs proofs,
            InventoryEvidenceHttpsClient client) {
        this.claims = claims;
        this.proofs = proofs;
        this.client = client;
    }

    /** Processes at most one claim and makes at most one HTTPS request. */
    public boolean runOnce() {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                || TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Evidence sender must run outside an Inventory transaction");
        }
        if (!slots.tryAcquire()) return false;
        try {
            boolean expired = (polls.getAndIncrement() & 1) != 0;
            var claim = claims.claimNext(expired ? Queue.EXPIRED : Queue.DUE);
            if (claim.isEmpty()) return false;
            deliver(claim.orElseThrow());
            return true;
        } finally {
            slots.release();
        }
    }

    private void deliver(Claim claim) {
        var envelope = proofs.findDeliveryEnvelope(claim);
        if (envelope.isEmpty()) {
            hold(claim, Failure.LOCAL_PROOF_MISMATCH);
            return;
        }
        JsonNode evidence = envelope.orElseThrow();
        InventoryEvidenceHttpsClient.Reply reply;
        try {
            reply = client.exchange(claim, evidence);
        } catch (IOException unavailable) {
            retryUnconfirmed(claim);
            return;
        }
        if (claim.action() == Action.POST) handlePost(claim, evidence, reply);
        else handleGet(claim, evidence, reply);
    }

    private void handlePost(Claim claim, JsonNode evidence, InventoryEvidenceHttpsClient.Reply reply) {
        if (reply.status() == 202) {
            try {
                var receipt = decode(reply.body());
                if (receipt.size() == 3 && evidence.path("evidenceId").equals(receipt.get("evidenceId"))) {
                    var disposition = PostDisposition.valueOf(receipt.path("disposition").asText());
                    var received = receivedAt(receipt);
                    if (claims.completePost(claim, disposition, received) && disposition == PostDisposition.STALE) {
                        LOG.warn("Inventory Evidence delivery operationId={} disposition=STALE", claim.operationId());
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

    private void handleGet(Claim claim, JsonNode evidence, InventoryEvidenceHttpsClient.Reply reply) {
        if (reply.status() == 200) {
            try {
                var stored = decode(reply.body());
                if (stored.size() == 2 && evidence.equals(stored.get("evidence"))) {
                    claims.completeGet(claim, receivedAt(stored));
                    return;
                }
            } catch (IOException | DateTimeParseException invalid) {
                // A malformed 200 response is not proof of a matching Order record.
            }
            hold(claim, Failure.GET_INVALID_PROOF);
        } else if (reply.status() >= 400 && reply.status() < 500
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
            LOG.warn("Inventory Evidence delivery operationId={} state=HELD code={}", claim.operationId(), failure);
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
