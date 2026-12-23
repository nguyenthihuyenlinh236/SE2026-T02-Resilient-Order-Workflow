package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.*;

import com.example.orderworkflow.inventory.repository.InventoryClosureBindings;
import com.example.orderworkflow.inventory.repository.InventoryClosureBindings.Binding;
import com.example.orderworkflow.inventory.repository.InventoryJournalProofs;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.*;
import com.example.orderworkflow.inventory.repository.InventoryOperations;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.repository.InventoryRepository;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.example.orderworkflow.inventory.service.OrderGateClient.AcceptedDecision;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.math.BigInteger;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Owner persistence fixtures only. No caller, stock transition or runtime Gate authority. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
                "management.health.rabbit.enabled=false",
                "INVENTORY_INTERNAL_ORDER_TOKEN=order_service_test_token_012345678901234567890"})
class InventoryCancelProofIntegrationTests {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate http;
    @Autowired InventoryOperations operations;
    @Autowired InventoryRepository inventory;
    @Autowired InventoryJournalProofs proofs;
    @Autowired InventoryEvidenceDeliveryClaims claims;
    @Autowired PlatformTransactionManager manager;
    private TransactionTemplate tx;
    private InventoryJournalProofs enqueue;
    private static final String STATUS = "CANCELLATION_RECORDED";
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    @BeforeEach
    void setup() {
        tx = new TransactionTemplate(manager);
        enqueue = new InventoryJournalProofs(jdbc, true);
    }

    private CommandIdentity command(String order, String reservation) {
        return new CommandIdentity("CANCEL", order, reservation, UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), "inventory:cancel:" + order + ":v1", "a".repeat(64), "canonical-v1");
    }

    private void journal(CommandIdentity id, String status, boolean missing) {
        inventory.lockOrder(id.orderId());
        var cancelled = jdbc.queryForObject("""
                UPDATE inventory_order_guards SET cancellation_recorded=true, cancelled_at=clock_timestamp()
                WHERE order_id=? RETURNING cancelled_at
                """, java.sql.Timestamp.class, id.orderId());
        var response = JSON.objectNode().put("orderId", id.orderId()).put("idempotencyKey", id.key())
                .put("status", STATUS).put("cancelledAt", cancelled.toInstant().toString())
                .put("reservationStatus", status);
        if (!missing) response.put("reservationId", id.reservationId());
        operations.save(id, 1, null, null, STATUS, response);
    }

    private void save(InventoryJournalProofs writer, CommandIdentity id, String status) {
        writer.saveNormal(id, JSON.objectNode().put("reservationStatus", status), "trace-" + id.orderId());
    }

    private void absent(CommandIdentity id) {
        for (String table : new String[]{"inventory_operations", "inventory_order_guards"})
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE order_id=?",
                    Integer.class, id.orderId())).isZero();
        for (String table : new String[]{"inventory_journal_proof_history", "inventory_proof_versions"})
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE intent_id=?",
                    Integer.class, UUID.fromString(id.intentId()))).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_evidence_delivery WHERE correlation_id=?",
                Integer.class, "trace-" + id.orderId())).isZero();
    }

    @Test
    void nullOrdersCannotSwapEvenWithTheSameVersion() {
        var a = command("A", null);
        var b = command("B", null);
        var swapped = new CommandIdentity("CANCEL", b.orderId(), null, a.commandId(), a.intentId(),
                a.key(), a.hash(), a.hashVersion());
        assertThatThrownBy(() -> tx.executeWithoutResult(t -> {
            journal(a, "NOT_CREATED", false);
            journal(b, "NOT_CREATED", false);
            save(enqueue, b, "NOT_CREATED");
            save(enqueue, swapped, "NOT_CREATED");
        })).isInstanceOf(org.springframework.dao.EmptyResultDataAccessException.class);
        absent(a);
        absent(b);
        for (var id : new CommandIdentity[]{a, b}) {
            tx.executeWithoutResult(t -> {
                journal(id, "NOT_CREATED", false);
                save(enqueue, id, "NOT_CREATED");
            });
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM inventory_operations j
                    JOIN inventory_journal_proof_history p USING(operation_id)
                    JOIN inventory_proof_versions v USING(evidence_id)
                    JOIN inventory_evidence_delivery d USING(operation_id)
                    WHERE j.order_id=? AND p.cancel_order_id=j.order_id AND v.resource_id=j.order_id
                      AND p.reservation_id IS NULL AND j.response_payload->'reservationId'='null'::jsonb
                      AND v.intent_id=? AND v.command_id=? AND v.resource_version=1 AND p.resource_version=1
                      AND d.state='PENDING' AND d.next_action='POST' AND d.correlation_id=?
                    """, Integer.class, id.orderId(), UUID.fromString(id.intentId()),
                    UUID.fromString(id.commandId()), "trace-" + id.orderId())).isOne();
        }
    }

    @Test
    void exactCancelGetSeparatesNullReservationsAndRejectsWrongIdentity() {
        var a = command("GetCancelA", null);
        var b = command("GetCancelB", null);

        for (var id : new CommandIdentity[]{a, b}) {
            tx.executeWithoutResult(t -> {
                journal(id, "NOT_CREATED", false);
                save(enqueue, id, "NOT_CREATED");
            });
        }

        var ai = UUID.fromString(a.intentId());
        var ac = UUID.fromString(a.commandId());
        var bi = UUID.fromString(b.intentId());
        var bc = UUID.fromString(b.commandId());

        var first = proofs.findExact(ai, BigInteger.ONE, "CANCEL", ac).orElseThrow();
        var second = proofs.findExact(bi, BigInteger.ONE, "CANCEL", bc).orElseThrow();

        assertThat(first.required("resourceId").textValue()).isEqualTo(a.orderId());
        assertThat(second.required("resourceId").textValue()).isEqualTo(b.orderId());
        assertThat(first.required("evidenceId")).isNotEqualTo(second.required("evidenceId"));
        assertThat(first.required("evidenceHash")).isNotEqualTo(second.required("evidenceHash"));

        for (var proof : java.util.List.of(first, second)) {
            assertThat(proof.required("status").textValue()).isEqualTo(STATUS);
            assertThat(proof.required("resourceVersion").bigIntegerValue()).isEqualTo(BigInteger.ONE);
            assertThat(proof.required("result").size()).isEqualTo(1);
            assertThat(proof.required("result").has("reservationId")).isFalse();
            assertThat(proof.required("result").required("reservationStatus").textValue())
                    .isEqualTo("NOT_CREATED");
        }

        assertThat(proofs.findExact(ai, BigInteger.ONE, "CANCEL", bc)).isEmpty();
        assertThat(proofs.findExact(bi, BigInteger.ONE, "CANCEL", ac)).isEmpty();
        assertThat(proofs.findExact(ai, BigInteger.TWO, "CANCEL", ac)).isEmpty();
        assertThat(proofs.findExact(ai, BigInteger.ONE, "RELEASE", ac)).isEmpty();

        for (int i = 0; i < 10; i++) {
            assertThat(proofs.findExact(ai, BigInteger.ONE, "CANCEL", ac)).contains(first);
            assertThat(proofs.findExact(bi, BigInteger.ONE, "CANCEL", bc)).contains(second);
        }
    }

    private UUID enqueueCancel(CommandIdentity id, String status) {
        tx.executeWithoutResult(t -> {
            journal(id, status, false);
            save(enqueue, id, status);
        });

        return jdbc.queryForObject("""
                SELECT operation_id FROM inventory_operations
                WHERE idempotency_key=?
                """, UUID.class, id.key());
    }

    private Claim claimCancel(UUID operationId) {
        // Isolate the target row in this disposable test database.
        jdbc.update("""
                UPDATE inventory_evidence_delivery
                SET next_attempt_at=clock_timestamp()+interval '1 day'
                WHERE state='PENDING' AND operation_id<>?
                """, operationId);

        var claim = claims.claimNext(Queue.DUE).orElseThrow();
        assertThat(claim.operationId()).isEqualTo(operationId);
        assertThat(claim.action()).isEqualTo(Action.POST);
        assertThat(claim.attemptCount()).isEqualTo(1L);
        return claim;
    }

    private String deliverySnapshot(UUID operationId) {
        return jdbc.queryForObject("""
                SELECT to_jsonb(d)::text
                FROM inventory_evidence_delivery d
                WHERE operation_id=?
                """, String.class, operationId);
    }

    @Test
    void cancelDeliveryEnvelopeMatchesHistoricalProofForAllOutcomes() {
        for (String status : new String[]{"NOT_CREATED", "RELEASED", "REJECTED"}) {
            var id = command("Delivery" + status,
                    "NOT_CREATED".equals(status) ? null : "Reservation" + status);

            var operationId = enqueueCancel(id, status);
            var historical = proofs.findExact(UUID.fromString(id.intentId()),
                    BigInteger.ONE, "CANCEL", UUID.fromString(id.commandId())).orElseThrow();

            assertThat(historical.required("result").required("reservationStatus").textValue())
                    .isEqualTo(status);

            var claim = claimCancel(operationId);
            var envelope = proofs.findDeliveryEnvelope(claim).orElseThrow();

            assertThat(envelope.size()).isEqualTo(16);
            assertThat(envelope.required("resourceId").textValue()).isEqualTo(id.orderId());
            assertThat(envelope.required("orderId").textValue()).isEqualTo(id.orderId());
            assertThat(envelope.required("operation").textValue()).isEqualTo("CANCEL");
            assertThat(envelope.required("status").textValue()).isEqualTo(STATUS);

            for (String field : new String[]{"evidenceId", "evidenceHash", "resourceVersion",
                    "intentId", "commandId", "observedAt", "commandPayloadHash"}) {
                assertThat(envelope.required(field)).isEqualTo(historical.required(field));
            }

            assertThat(envelope.has("result")).isFalse();
            assertThat(envelope.has("closure")).isFalse();
            assertThat(envelope.has("tombstone")).isFalse();

            var before = history(id.orderId());
            assertThat(proofs.findDeliveryEnvelope(claim)).contains(envelope);

            // Simulated validated receipt: repository transition only.
            assertThat(claims.completePost(claim, PostDisposition.DUPLICATE, Instant.now())).isTrue();
            assertThat(proofs.findDeliveryEnvelope(claim)).isEmpty();
            assertThat(history(id.orderId())).isEqualTo(before);
        }
    }

    @Test
    void cancelDeliveryRejectsWrongTokenActionAndExpiredLeaseThenReclaimsExactEnvelope() {
        var id = command("CancelFence", null);
        var operationId = enqueueCancel(id, "NOT_CREATED");
        var original = claimCancel(operationId);

        var envelope = proofs.findDeliveryEnvelope(original).orElseThrow();
        var historical = history(id.orderId());
        var receivedAt = Instant.now();

        var wrongToken = new Claim(original.operationId(), UUID.randomUUID(),
                original.correlationId(), original.action(),
                original.attemptCount(), original.leaseUntil());

        var wrongAction = new Claim(original.operationId(), original.token(),
                original.correlationId(), Action.GET,
                original.attemptCount(), original.leaseUntil());

        var before = deliverySnapshot(operationId);

        assertThat(proofs.findDeliveryEnvelope(wrongToken)).isEmpty();
        assertThat(proofs.findDeliveryEnvelope(wrongAction)).isEmpty();

        assertThat(claims.completePost(wrongToken, PostDisposition.ACCEPTED, receivedAt)).isFalse();
        assertThat(claims.completeGet(wrongAction, receivedAt)).isFalse();
        assertThat(claims.retry(wrongToken, Action.GET, Failure.POST_UNCERTAIN)).isFalse();
        assertThat(claims.hold(wrongAction, Failure.LOCAL_PROOF_MISMATCH)).isFalse();

        assertThat(deliverySnapshot(operationId)).isEqualTo(before);

        // Deterministic expiry in the isolated queue fixture.
        assertThat(jdbc.update("""
                UPDATE inventory_evidence_delivery
                SET lease_until=clock_timestamp()-interval '1 second'
                WHERE operation_id=? AND claim_token=?
                """, operationId, original.token())).isOne();

        var expired = deliverySnapshot(operationId);

        assertThat(proofs.findDeliveryEnvelope(original)).isEmpty();
        assertThat(claims.completePost(original, PostDisposition.ACCEPTED, receivedAt)).isFalse();
        assertThat(claims.retry(original, Action.GET, Failure.POST_UNCERTAIN)).isFalse();
        assertThat(claims.hold(original, Failure.LOCAL_PROOF_MISMATCH)).isFalse();
        assertThat(deliverySnapshot(operationId)).isEqualTo(expired);

        var successor = claims.claimNext(Queue.EXPIRED).orElseThrow();

        assertThat(successor.operationId()).isEqualTo(operationId);
        assertThat(successor.token()).isNotEqualTo(original.token());
        assertThat(successor.attemptCount()).isEqualTo(2L);
        assertThat(successor.action()).isEqualTo(Action.POST);
        assertThat(successor.correlationId()).isEqualTo(original.correlationId());

        var reclaimed = deliverySnapshot(operationId);

        assertThat(proofs.findDeliveryEnvelope(original)).isEmpty();
        assertThat(claims.completePost(original, PostDisposition.ACCEPTED, receivedAt)).isFalse();
        assertThat(claims.retry(original, Action.GET, Failure.POST_UNCERTAIN)).isFalse();
        assertThat(claims.hold(original, Failure.LOCAL_PROOF_MISMATCH)).isFalse();
        assertThat(deliverySnapshot(operationId)).isEqualTo(reclaimed);

        assertThat(proofs.findDeliveryEnvelope(successor)).contains(envelope);
        assertThat(claims.retry(successor, Action.GET, Failure.POST_UNCERTAIN)).isTrue();

        assertThat(jdbc.update("""
                UPDATE inventory_evidence_delivery
                SET next_attempt_at=clock_timestamp()
                WHERE operation_id=? AND state='PENDING'
                """, operationId)).isOne();

        var get = claims.claimNext(Queue.DUE).orElseThrow();

        assertThat(get.operationId()).isEqualTo(operationId);
        assertThat(get.action()).isEqualTo(Action.GET);
        assertThat(get.attemptCount()).isEqualTo(3L);
        assertThat(get.token()).isNotEqualTo(successor.token());
        assertThat(proofs.findDeliveryEnvelope(successor)).isEmpty();
        assertThat(proofs.findDeliveryEnvelope(get)).contains(envelope);

        var beforeGet = deliverySnapshot(operationId);
        assertThat(claims.completePost(get, PostDisposition.ACCEPTED, receivedAt)).isFalse();
        assertThat(deliverySnapshot(operationId)).isEqualTo(beforeGet);

        assertThat(claims.completeGet(get, receivedAt)).isTrue();
        assertThat(claims.completeGet(get, receivedAt)).isFalse();
        assertThat(proofs.findDeliveryEnvelope(get)).isEmpty();

        assertThat(jdbc.queryForMap("""
                SELECT state, next_action, claim_token, lease_until,
                       attempt_count, confirmation_source, receipt_disposition
                FROM inventory_evidence_delivery WHERE operation_id=?
                """, operationId))
                .containsEntry("state", "DELIVERED")
                .containsEntry("attempt_count", 3L)
                .containsEntry("confirmation_source", "GET")
                .containsEntry("next_action", null)
                .containsEntry("claim_token", null)
                .containsEntry("lease_until", null)
                .containsEntry("receipt_disposition", null);

        assertThat(history(id.orderId())).isEqualTo(historical);
    }

    @Test
    void cancelGetAndSenderRejectCorruptedHashAndRegistryBinding() {
        var id = command("CancelCorruption", null);
        var operationId = enqueueCancel(id, "NOT_CREATED");
        var claim = claimCancel(operationId);

        var intent = UUID.fromString(id.intentId());
        var commandId = UUID.fromString(id.commandId());

        var original = proofs.findExact(intent, BigInteger.ONE,
                "CANCEL", commandId).orElseThrow();
        var envelope = proofs.findDeliveryEnvelope(claim).orElseThrow();

        var historical = history(id.orderId());
        var delivery = deliverySnapshot(operationId);

        // Deliberate corruption inside a rollback-only disposable DB transaction.
        tx.executeWithoutResult(t -> {
            t.setRollbackOnly();

            jdbc.execute("""
                    ALTER TABLE inventory_journal_proof_history
                    DISABLE TRIGGER USER
                    """);

            String invalidHash = original.required("evidenceHash").textValue()
                    .equals("0".repeat(64)) ? "1".repeat(64) : "0".repeat(64);

            assertThat(jdbc.update("""
                    UPDATE inventory_journal_proof_history
                    SET evidence_hash=?
                    WHERE operation_id=?
                    """, invalidHash, operationId)).isOne();

            assertThat(proofs.findExact(intent, BigInteger.ONE,
                    "CANCEL", commandId)).isEmpty();

            assertThat(proofs.findDeliveryEnvelope(claim)).isEmpty();
            assertThat(deliverySnapshot(operationId)).isEqualTo(delivery);
        });

        assertThat(history(id.orderId())).isEqualTo(historical);
        assertThat(proofs.findExact(intent, BigInteger.ONE,
                "CANCEL", commandId)).contains(original);
        assertThat(proofs.findDeliveryEnvelope(claim)).contains(envelope);

        tx.executeWithoutResult(t -> {
            t.setRollbackOnly();

            jdbc.execute("""
                    ALTER TABLE inventory_proof_versions
                    DISABLE TRIGGER inventory_proof_versions_immutable
                    """);

            assertThat(jdbc.update("""
                    UPDATE inventory_proof_versions
                    SET resource_id='WrongCancelOrder'
                    WHERE intent_id=? AND command_id=?
                      AND operation='CANCEL' AND resource_version=1
                    """, intent, commandId)).isOne();

            assertThat(proofs.findExact(intent, BigInteger.ONE,
                    "CANCEL", commandId)).isEmpty();

            assertThat(proofs.findDeliveryEnvelope(claim)).isEmpty();
            assertThat(deliverySnapshot(operationId)).isEqualTo(delivery);
        });

        assertThat(history(id.orderId())).isEqualTo(historical);
        assertThat(deliverySnapshot(operationId)).isEqualTo(delivery);

        assertThat(proofs.findExact(intent, BigInteger.ONE,
                "CANCEL", commandId)).contains(original);
        assertThat(proofs.findDeliveryEnvelope(claim)).contains(envelope);

        // The rollback must restore the original append-only protection.
        assertThatThrownBy(() -> tx.executeWithoutResult(t ->
                jdbc.update("""
                        UPDATE inventory_journal_proof_history
                        SET evidence_hash=evidence_hash
                        WHERE operation_id=?
                        """, operationId)))
                .isInstanceOf(DataAccessException.class);

        assertThatThrownBy(() -> tx.executeWithoutResult(t ->
                jdbc.update("""
                        UPDATE inventory_proof_versions
                        SET resource_id=resource_id
                        WHERE intent_id=? AND command_id=?
                        """, intent, commandId)))
                .isInstanceOf(DataAccessException.class);

        assertThat(history(id.orderId())).isEqualTo(historical);
    }

    private ResponseEntity<JsonNode> cancelProofGet(
            String path, String token, boolean idempotencyKey) {
        var headers = new HttpHeaders();
        headers.set("X-Correlation-Id", "trace-cancel-proof");
        if (token != null) headers.setBearerAuth(token);
        if (idempotencyKey) headers.set("Idempotency-Key", "unexpected-key");
        return http.exchange(java.net.URI.create(http.getRootUri() + path),
                HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
    }

    @Test
    void cancelHistoricalHttpGetRequiresAuthAndExactIdentity() {
        String token = "order_service_test_token_012345678901234567890";

        var a = command("HttpCancelA", null);
        var b = command("HttpCancelB", null);

        tx.executeWithoutResult(t -> {
            journal(a, "NOT_CREATED", false);
            save(proofs, a, "NOT_CREATED");
            journal(b, "NOT_CREATED", false);
            save(proofs, b, "NOT_CREATED");
        });

        String base = "/internal/v1/journal-proofs/" + a.intentId() + "/versions/";
        String path = base + "1?operation=CANCEL&commandId=" + a.commandId();

        String otherPath = "/internal/v1/journal-proofs/" + b.intentId()
                + "/versions/1?operation=CANCEL&commandId=" + b.commandId();

        var tables = java.util.List.of(
                "inventory", "inventory_order_guards", "reservations",
                "reservation_items", "inventory_operations",
                "inventory_journal_proof_history", "inventory_evidence_delivery",
                "inventory_proof_versions", "inventory_closure_bindings",
                "inventory_closure_journal", "inventory_closure_tombstones",
                "inventory_closure_proof_versions");

        var before = tables.stream().map(table -> jdbc.queryForList(
                "SELECT to_jsonb(t)::text FROM " + table
                        + " t ORDER BY to_jsonb(t)::text", String.class)).toList();

        // Authentication must precede validation and lookup.
        for (String unauthorizedPath : new String[]{
                path,
                base + "2?operation=CANCEL&commandId=" + a.commandId(),
                base + "invalid?operation=CANCEL&commandId=" + a.commandId()}) {
            assertThat(cancelProofGet(unauthorizedPath, null, false).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(cancelProofGet(unauthorizedPath, "x".repeat(45), false).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }

        var response = cancelProofGet(path, token, false);
        assertThat(response.getStatusCode())
                .as("CANCEL GET path=%s body=%s", path, response.getBody())
                .isEqualTo(HttpStatus.OK);
        var proof = response.getBody();
        assertThat(proof).isNotNull();

        var otherResponse = cancelProofGet(otherPath, token, false);
        assertThat(otherResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        var other = otherResponse.getBody();
        assertThat(other).isNotNull();

        assertThat(proof.size()).isEqualTo(20);
        assertThat(proof.required("operation").textValue()).isEqualTo("CANCEL");
        assertThat(proof.required("orderId").textValue()).isEqualTo(a.orderId());
        assertThat(proof.required("resourceId").textValue()).isEqualTo(a.orderId());
        assertThat(proof.required("intentId").textValue()).isEqualTo(a.intentId());
        assertThat(proof.required("commandId").textValue()).isEqualTo(a.commandId());
        assertThat(proof.required("commandKey").textValue()).isEqualTo(a.key());
        assertThat(proof.required("status").textValue()).isEqualTo(STATUS);
        assertThat(proof.required("resourceVersion").intValue()).isOne();
        assertThat(proof.required("result").size()).isOne();
        assertThat(proof.required("result").required("reservationStatus").textValue())
                .isEqualTo("NOT_CREATED");

        assertThat(other.required("resourceId").textValue()).isEqualTo(b.orderId());
        assertThat(other.required("resourceVersion").intValue()).isOne();
        assertThat(other.required("evidenceId")).isNotEqualTo(proof.required("evidenceId"));
        assertThat(other.required("evidenceHash")).isNotEqualTo(proof.required("evidenceHash"));

        var stored = proofs.findExact(UUID.fromString(a.intentId()), BigInteger.ONE,
                "CANCEL", UUID.fromString(a.commandId())).orElseThrow();

        assertThat(proof.required("evidenceHash")).isEqualTo(stored.required("evidenceHash"));
        assertThat(proof.required("evidenceId")).isEqualTo(stored.required("evidenceId"));
        assertThat(proof.required("result")).isEqualTo(stored.required("result"));

        for (String missing : new String[]{
                base + "1?operation=CANCEL&commandId=" + b.commandId(),
                base + "2?operation=CANCEL&commandId=" + a.commandId(),
                base + "1?operation=RELEASE&commandId=" + a.commandId()}) {
            assertThat(cancelProofGet(missing, token, false).getStatusCode())
                    .isEqualTo(HttpStatus.NOT_FOUND);
        }

        for (String invalid : new String[]{
                base + "invalid?operation=CANCEL&commandId=" + a.commandId(),
                base + "1?operation=UNKNOWN&commandId=" + a.commandId(),
                base + "1?operation=CANCEL&commandId=invalid",
                base + "1?operation=CANCEL",
                path + "&unexpected=true",
                path + "&operation=CANCEL",
                path + "&commandId=" + b.commandId()}) {
            assertThat(cancelProofGet(invalid, token, false).getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }

        assertThat(cancelProofGet(path, token, true).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        for (int replay = 0; replay < 10; replay++) {
            var again = cancelProofGet(path, token, false);
            assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(again.getBody()).isEqualTo(proof);

            var againOther = cancelProofGet(otherPath, token, false);
            assertThat(againOther.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(againOther.getBody()).isEqualTo(other);
        }

        assertThat(tables.stream().map(table -> jdbc.queryForList(
                "SELECT to_jsonb(t)::text FROM " + table
                        + " t ORDER BY to_jsonb(t)::text", String.class)).toList())
                .isEqualTo(before);
    }

    @Test
    void missingIdAndNullWithReleasedStatusFailClosed() {
        for (boolean missing : new boolean[]{true, false}) {
            var id = command("Invalid" + missing, null);
            String status = missing ? "NOT_CREATED" : "RELEASED";
            assertThatThrownBy(() -> tx.executeWithoutResult(t -> {
                journal(id, status, missing);
                save(enqueue, id, status);
            })).isInstanceOf(DataAccessException.class).hasRootCauseInstanceOf(java.sql.SQLException.class);
            absent(id);
        }
    }

    @Test
    void mandatoryTransactionAndQueueFailureRollBackAllWrites() {
        var id = command("Fault", null);
        assertThatThrownBy(() -> save(proofs, id, "NOT_CREATED")).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(t -> {
            journal(id, "NOT_CREATED", false);
            // Transaction-local DDL in this isolated database forces the last insert to fail.
            jdbc.execute("ALTER TABLE inventory_evidence_delivery ADD CONSTRAINT test_failure "
                    + "CHECK (correlation_id <> 'trace-Fault')");
            save(enqueue, id, "NOT_CREATED");
        })).isInstanceOf(DataAccessException.class).hasStackTraceContaining("test_failure");
        absent(id);
    }

    @Test
    void conflictingOlderVersionCannotHideBehindValidLatestRow() {
        var id = command("Conflict", null);
        assertThatThrownBy(() -> tx.executeWithoutResult(t -> {
            journal(id, "NOT_CREATED", false);
            // Deliberately inconsistent registry fixture, discarded with the failed transaction.
            jdbc.update("""
                    INSERT INTO inventory_proof_versions VALUES
                    (?,gen_random_uuid(),'CANCEL','Conflict',1,'conflict-v1'),
                    (?,?,'CANCEL','Conflict',2,'conflict-v2')
                    """, UUID.fromString(id.intentId()), UUID.fromString(id.intentId()), UUID.fromString(id.commandId()));
            save(enqueue, id, "NOT_CREATED");
        })).isInstanceOfSatisfying(InventoryException.class, e -> assertThat(e.status()).isEqualTo(409));
        absent(id);
    }

    @Test
    void releaseRetainsReservationStreamAndExactHistoricalHash() throws Exception {
        var id = new CommandIdentity("RELEASE", "OldOrder", "OldReservation", UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), "inventory:release:OldOrder:OldReservation:v1",
                "c".repeat(64), "canonical-v1");
        var result = JSON.objectNode().put("reservationId", id.reservationId()).put("orderId", id.orderId())
                .put("status", "RELEASED").put("releasedAt", Instant.now().toString());
        tx.executeWithoutResult(t -> {
            inventory.lockOrder(id.orderId());
            operations.save(id, 1, null, null, "RELEASED", result);
            proofs.saveNormal(id, result, "release-trace");
        });
        var intent = UUID.fromString(id.intentId());
        var commandId = UUID.fromString(id.commandId());
        var before = proofs.findExact(intent, BigInteger.ONE, "RELEASE", commandId).orElseThrow();
        assertThat(before.required("resourceId").textValue()).isEqualTo(id.reservationId());
        var expected = new InventoryClosureProjection(id, before.required("evidenceId").textValue(), BigInteger.ONE,
                Instant.parse(before.required("observedAt").textValue())).normal(result);
        assertThat(before.required("evidenceHash")).isEqualTo(expected.required("evidenceHash"));
        var cancel = command(id.reservationId(), null);
        tx.executeWithoutResult(t -> {
            journal(cancel, "NOT_CREATED", false);
            save(proofs, cancel, "NOT_CREATED");
        });
        assertThat(proofs.findExact(intent, BigInteger.ONE, "RELEASE", commandId)).contains(before);
        assertThat(jdbc.queryForList("""
                SELECT operation FROM inventory_proof_versions WHERE resource_id=? AND resource_version=1
                """, String.class, id.reservationId())).containsExactlyInAnyOrder("RELEASE", "CANCEL");
    }

    private String history(String order) {
        return jdbc.queryForObject("""
                SELECT to_jsonb(p)::text FROM inventory_journal_proof_history p WHERE cancel_order_id=?
                """, String.class, order);
    }

    private Binding closureFixture(CommandIdentity id) {
        var binding = new Binding("cl-" + id.orderId(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.fromString(id.intentId()), UUID.fromString(id.commandId()), id.orderId(), "CANCEL",
                id.orderId(), id.key(), "closure:inventory-service:CANCEL:" + id.commandId() + ":" + id.orderId() + ":v1",
                id.hash(), "b".repeat(64), id.hashVersion());
        new InventoryClosureBindings(jdbc).bindAccepted(binding);
        jdbc.update("""
                INSERT INTO inventory_closure_journal(closure_id,idempotency_key,order_id,operation,resource_id,
                    command_id,intent_id,command_payload_hash,closure_request_hash,generation,status,hash_schema_version,
                    effect_id,closed_at)
                SELECT ?,?,order_id,operation,order_id,command_id::uuid,intent_id::uuid,payload_hash,?,1,
                    'EFFECT_FOUND',hash_schema_version,operation_id::text,clock_timestamp()
                FROM inventory_operations WHERE idempotency_key=?
                """, binding.closureId(), binding.closureKey(), binding.closureHash(), id.key());
        return binding;
    }

    @Test
    void closureWaitsForNormalCommitAndAdvancesOrderStreamWithoutChangingHistory() throws Exception {
        var id = command("WithReservation", "OtherResource");
        var pool = Executors.newSingleThreadExecutor();
        var waiter = new CompletableFuture<Integer>();
        try {
            var blocked = new CompletableFuture<Void>();
            var successor = pool.submit(() -> {
                blocked.get(15, TimeUnit.SECONDS);
                return tx.execute(t -> {
                    waiter.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    inventory.lockOrder(id.orderId());
                    var binding = closureFixture(id);
                    return proofs.saveClosureProof(binding, new AcceptedDecision(UUID.randomUUID(), "target",
                            UUID.randomUUID(), Instant.now(), 1));
                });
            });
            String original = tx.execute(t -> {
                journal(id, "RELEASED", false);
                save(proofs, id, "RELEASED");
                blocked.complete(null);
                int pid = waiter.orTimeout(10, TimeUnit.SECONDS).join();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!jdbc.queryForObject("SELECT pg_backend_pid()=ANY(pg_blocking_pids(?))", Boolean.class, pid)) {
                    if (System.nanoTime() > deadline) fail("Successor did not block on the Order guard");
                }
                return history(id.orderId());
            });
            var closure = successor.get(15, TimeUnit.SECONDS);
            assertThat(closure.required("resourceVersion").intValue()).isEqualTo(2);
            assertThat(closure.required("resourceId").textValue()).isEqualTo(id.orderId());
            assertThat(history(id.orderId())).isEqualTo(original);
            assertThat(jdbc.queryForList("""
                    SELECT resource_version::int FROM inventory_proof_versions
                    WHERE operation='CANCEL' AND resource_id=? AND intent_id=? AND command_id=?
                    ORDER BY resource_version
                    """, Integer.class, id.orderId(), UUID.fromString(id.intentId()), UUID.fromString(id.commandId())))
                    .containsExactly(1, 2);
            var row = jdbc.queryForMap("""
                    SELECT evidence_id,evidence_hash,observed_at,reservation_id FROM inventory_journal_proof_history
                    WHERE cancel_order_id=? AND resource_version=1
                    """, id.orderId());
            assertThat(row.get("reservation_id")).isEqualTo(id.reservationId());
            var expected = new InventoryClosureProjection(id, (String) row.get("evidence_id"), BigInteger.ONE,
                    ((java.sql.Timestamp) row.get("observed_at")).toInstant())
                    .normal(JSON.objectNode().put("status", STATUS).put("reservationStatus", "RELEASED"));
            assertThat(row.get("evidence_hash")).isEqualTo(expected.required("evidenceHash").textValue());
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM inventory_evidence_delivery JOIN inventory_operations USING(operation_id)
                    WHERE order_id=?
                    """, Integer.class, id.orderId())).isZero();
        } finally {
            pool.shutdownNow();
        }
    }
}
