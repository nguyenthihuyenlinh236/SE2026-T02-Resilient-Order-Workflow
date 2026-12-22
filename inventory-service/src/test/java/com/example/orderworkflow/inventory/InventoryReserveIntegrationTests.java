package com.example.orderworkflow.inventory;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.example.orderworkflow.inventory.api.InventoryDtos.*;
import com.example.orderworkflow.inventory.api.InventoryContractResponses.ReserveResponse;
import com.example.orderworkflow.inventory.repository.InventoryOperations;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.example.orderworkflow.inventory.service.InventoryForwardService;
import com.example.orderworkflow.inventory.service.InventoryLifecycleService;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope;
import com.example.orderworkflow.inventory.service.OrderGateClient;
import com.example.orderworkflow.inventory.service.InventoryService;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verifyNoInteractions;

@Import(LegacyReserveFixture.class)
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true", "spring.sql.init.mode=never", "management.health.rabbit.enabled=false",
        "INVENTORY_INTERNAL_ORDER_TOKEN=order_service_test_token_012345678901234567890"})
class InventoryReserveIntegrationTests {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired InventoryService service;
    @Autowired InventoryOperations operations;
    @Autowired InventoryForwardService forward;
    @Autowired InventoryLifecycleService lifecycle;
    @MockitoSpyBean OrderGateClient gate;

    @BeforeEach
    void seedIsolatedDatabase() {
        // Only this throwaway container is connected; never truncate the demo DB.
        InventoryProofFixtureReset.clear(jdbc);
        jdbc.execute("TRUNCATE inventory_closure_tombstones, inventory_closure_journal,"
                + " inventory_evidence_delivery, inventory_journal_proof_history, inventory_operations,"
                + " reservation_items, reservations, inventory");
        jdbc.update("DELETE FROM inventory_order_guards");
        stock("STORE-A", "ITEM", 8);
        stock("STORE-A", "EMPTY", 0);
        stock("STORE-B", "ITEM", 20);
    }

    @Test
    void compensationRoutesRequireOrderAuthAndCannotWriteWithoutGate() {
        var request = request("STORE-A", "ITEM", 2);
        var identity = new CommandIdentity("RESERVE", request.orderId(), request.reservationId(),
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), key(request),
                "a".repeat(64), "canonical-v1");
        var fence = new ForwardInventoryEnvelope.Fence("trace-1", UUID.randomUUID(), 1);
        doAnswer(call -> null).when(gate).requireAccepted(any(), eq("trace-1"));
        assertThat(forward.reserve(new ForwardInventoryEnvelope.Reserve(identity, "b".repeat(64), request, fence))
                .path("status").asText()).isEqualTo("RESERVED");
        var before = compensationState();
        String release = "inventory:release:" + request.orderId() + ":" + request.reservationId() + ":v1";
        for (String prefix : List.of("/internal/v1", "/api/v1/inventory")) {
            Object body = prefix.equals("/internal/v1")
                    ? new InternalReleaseRequest("cmd", request.orderId(), "trace-1")
                    : new ReleaseRequest(request.orderId(), request.reservationId(), "FAILED");
            assertCompensationBlocked(prefix + "/reservations/" + request.reservationId() + "/release",
                    body, release);
            assertCompensationBlocked(prefix + "/orders/" + request.orderId() + "/cancel",
                    new CancelRequest(request.orderId(), "FAILED"), "inventory:cancel:" + request.orderId() + ":v1");
            assertCompensationBlocked(prefix + "/orders/ORDER-BEFORE-RESERVE/cancel",
                    new CancelRequest("ORDER-BEFORE-RESERVE", "FAILED"), "inventory:cancel:ORDER-BEFORE-RESERVE:v1");
        }
        assertThat(compensationState()).isEqualTo(before);
    }

    private void assertCompensationBlocked(String path, Object body, String key) {
        assertThat(compensationPost(path, body, key, null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(compensationPost(path, body, key, "x".repeat(45), String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(compensationPost(path, body, key, "order_service_test_token_012345678901234567890", String.class)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void authenticatedCompensationReplaysOnlyMatchingHistoricalSnapshots() {
        var request = request("STORE-A", "ITEM", 2);
        service.reserve(request, key(request));
        var release = new ReleaseRequest(request.orderId(), request.reservationId(), "FAILED");
        String releaseKey = "inventory:release:" + request.orderId() + ":" + request.reservationId() + ":v1";
        var savedRelease = lifecycle.release(request.reservationId(), release, releaseKey);
        var internalRequest = request("STORE-A", "ITEM", 2);
        service.reserve(internalRequest, key(internalRequest));
        var internalRelease = new InternalReleaseRequest("cmd-internal", internalRequest.orderId(), "trace-1");
        String internalKey = "inventory:release:" + internalRequest.orderId() + ":"
                + internalRequest.reservationId() + ":v1";
        var savedInternal = lifecycle.releaseInternal(internalRequest.reservationId(), internalRelease, internalKey);
        var cancel = new CancelRequest("ORDER-HISTORY", "FAILED");
        String cancelKey = "inventory:cancel:ORDER-HISTORY:v1";
        var savedCancel = lifecycle.cancel("ORDER-HISTORY", cancel, cancelKey);
        String token = "order_service_test_token_012345678901234567890";
        var before = compensationState();
        String releasePath = "/api/v1/inventory/reservations/" + request.reservationId() + "/release";
        assertThat(compensationPost(releasePath, release, releaseKey, token, ReleaseResult.class).getBody())
                .isEqualTo(savedRelease);
        var replayedInternal = compensationPost("/internal/v1/reservations/" + internalRequest.reservationId() + "/release",
                internalRelease, internalKey, token,
                com.example.orderworkflow.inventory.api.InventoryContractResponses.ReleaseResponse.class);
        assertThat(replayedInternal.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replayedInternal.getBody().releasedAt()).isEqualTo(savedInternal.releasedAt());
        for (int replayNumber = 2; replayNumber <= 10; replayNumber++) {
            var replay = compensationPost("/internal/v1/reservations/" + internalRequest.reservationId() + "/release",
                    internalRelease, internalKey, token,
                    com.example.orderworkflow.inventory.api.InventoryContractResponses.ReleaseResponse.class);
            assertThat(replay.getStatusCode()).as("Internal Release replay %d status", replayNumber)
                    .isEqualTo(HttpStatus.OK);
            assertThat(replay.getBody()).as("Internal Release replay %d body", replayNumber)
                    .isEqualTo(replayedInternal.getBody());
        }
        assertThat(compensationState()).isEqualTo(before);
        var changedInternal = new InternalReleaseRequest("cmd-internal-changed", internalRequest.orderId(), "trace-1");
        var internalConflict = compensationPost(
                "/internal/v1/reservations/" + internalRequest.reservationId() + "/release",
                changedInternal, internalKey, token, com.fasterxml.jackson.databind.JsonNode.class);
        assertThat(internalConflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(internalConflict.getBody().path("error").path("code").asText()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(compensationState()).isEqualTo(before);
        var conflict = compensationPost(releasePath,
                new ReleaseRequest(request.orderId(), request.reservationId(), "EXPIRED"), releaseKey, token, ApiError.class);
        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.getBody().code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        var beforeCancelReplay = compensationState();
        for (String prefix : List.of("/internal/v1", "/api/v1/inventory")) {
            String cancelPath = prefix + "/orders/ORDER-HISTORY/cancel";
            for (int replayNumber = 1; replayNumber <= 10; replayNumber++) {
                var replay = compensationPost(cancelPath, cancel, cancelKey, token, CancelResult.class);
                assertThat(replay.getStatusCode()).as("%s Cancel replay %d status", prefix, replayNumber)
                        .isEqualTo(HttpStatus.OK);
                assertThat(replay.getBody()).as("%s Cancel replay %d body", prefix, replayNumber)
                        .isEqualTo(savedCancel);
            }
            assertThat(compensationState()).isEqualTo(beforeCancelReplay);

            var changedCancel = new CancelRequest(cancel.orderId(), "EXPIRED");
            var cancelConflict = compensationPost(cancelPath, changedCancel, cancelKey, token,
                    com.fasterxml.jackson.databind.JsonNode.class);
            assertThat(cancelConflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            var error = cancelConflict.getBody();
            if (prefix.equals("/internal/v1")) {
                error = error.path("error");
            }
            assertThat(error.path("code").asText()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
            assertThat(compensationState()).isEqualTo(beforeCancelReplay);
        }
        var released = query("/internal/v1/reservations/by-order/" + request.orderId(), token).getBody();
        assertThat(released.path("status").asText()).isEqualTo("RELEASED");
        assertThat(released.path("reservedAt").asText()).endsWith("Z");
        assertThat(released.path("committedAt").isNull()).isTrue();
        assertThat(java.time.Instant.parse(released.path("releasedAt").asText())).isEqualTo(savedRelease.releasedAt());
        assertThat(query("/internal/v1/inventory/operations/by-idempotency-key/" + key(request).replace(":", "%3A"), token)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(compensationState()).isEqualTo(before);
    }

    private <T> ResponseEntity<T> compensationPost(String path, Object body, String key, String token, Class<T> type) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);
        headers.set("X-Correlation-Id", "trace-1");
        if (token != null) headers.setBearerAuth(token);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), type);
    }

    private List<List<String>> compensationState() {
        return List.of("inventory", "inventory_order_guards", "reservations", "reservation_items",
                        "inventory_operations", "inventory_journal_proof_history")
                .stream().map(table -> jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + table
                        + " t ORDER BY to_jsonb(t)::text", String.class)).toList();
    }

    private List<List<String>> rejectedReserveReplayState() {
        return List.of("inventory", "inventory_order_guards", "reservations",
                        "reservation_items", "inventory_operations",
                        "inventory_journal_proof_history", "inventory_evidence_delivery",
                        "inventory_closure_bindings", "inventory_closure_journal",
                        "inventory_closure_tombstones", "inventory_closure_proof_versions",
                        "inventory_proof_versions")
                .stream().map(table -> jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + table
                        + " t ORDER BY to_jsonb(t)::text", String.class)).toList();
    }

    @Test
    void rejectedForwardReserveKeepsHistoricalProofAndDoesNotAllocateStock() throws Exception {
        var request = request("STORE-A", "ITEM", 9);
        var identity = new CommandIdentity("RESERVE", request.orderId(), request.reservationId(),
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), key(request),
                "a".repeat(64), "canonical-v1");
        var fence = new ForwardInventoryEnvelope.Fence("trace-1", UUID.randomUUID(), 1);
        var reserve = new ForwardInventoryEnvelope.Reserve(identity, "b".repeat(64), request, fence);
        doAnswer(call -> null).when(gate).requireAccepted(any(), eq("trace-1"));
        var stockBefore = jdbc.queryForList("SELECT to_jsonb(i)::text FROM inventory i ORDER BY store_id, sku", String.class);

        var rejected = forward.reserve(reserve);
        assertThat(rejected.path("status").asText()).isEqualTo("REJECTED");
        String token = "order_service_test_token_012345678901234567890";
        String path = "/internal/v1/journal-proofs/" + identity.intentId()
                + "/versions/1?operation=RESERVE&commandId=" + identity.commandId();
        var response = query(path, token);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var proof = response.getBody();
        var fields = new ArrayList<String>();
        proof.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("evidenceId", "sourceService", "orderId", "intentId",
                "operation", "commandId", "attemptId", "resourceId", "status", "reasonCode", "amount",
                "currency", "resourceVersion", "observedAt", "commandPayloadHash", "evidenceHash",
                "commandKey", "result", "closure", "tombstone");
        assertThat(proof.path("resourceId").asText()).isEqualTo(identity.reservationId());
        assertThat(proof.path("status").asText()).isEqualTo("REJECTED");
        assertThat(proof.path("reasonCode").asText()).isEqualTo("INVENTORY_NOT_AVAILABLE");
        var result = proof.path("result");
        assertThat(result).isEqualTo(rejected);
        assertThat(result.path("reservationId").isNull()).isTrue();
        assertThat(result.path("reservedAt").isNull()).isTrue();
        assertThat(result.path("reasonCode")).isEqualTo(proof.path("reasonCode"));

        var preimage = new java.util.TreeMap<String, com.fasterxml.jackson.databind.JsonNode>();
        proof.fields().forEachRemaining(field -> preimage.put(field.getKey(), field.getValue()));
        for (String name : List.of("result", "commandKey", "closure", "tombstone", "evidenceHash")) {
            preimage.remove(name);
        }
        var bytes = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(preimage);
        assertThat(proof.path("evidenceHash").asText()).isEqualTo(java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
        assertThat(jdbc.queryForList("SELECT to_jsonb(i)::text FROM inventory i ORDER BY store_id, sku", String.class))
                .isEqualTo(stockBefore);
        // Replay must preserve the rejected outcome after replenishment.
        assertThat(jdbc.update("""
                UPDATE inventory
                SET on_hand_quantity = 20
                WHERE store_id = 'STORE-A' AND sku = 'ITEM'
                """)).isOne();
        assertThat(service.stock("STORE-A", "ITEM").availableQuantity())
                .isEqualTo(20);

        var after = rejectedReserveReplayState();
        for (int replayNumber = 1; replayNumber <= 10; replayNumber++) {
            assertThat(forward.reserve(reserve))
                    .as("Rejected Reserve replay %d", replayNumber)
                    .isEqualTo(rejected);
            var replayProof = query(path, token);
            assertThat(replayProof.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(replayProof.getBody()).isEqualTo(proof);
            assertThat(rejectedReserveReplayState())
                    .as("State after replay %d", replayNumber)
                    .isEqualTo(after);
        }

        var changedRequest = new ReserveRequest(request.orderId(), request.reservationId(), request.storeId(),
                List.of(new Item("ITEM", 1)));
        var changedIdentity = new CommandIdentity("RESERVE", identity.orderId(), identity.reservationId(),
                identity.commandId(), identity.intentId(), identity.key(), "c".repeat(64), identity.hashVersion());
        var changed = new ForwardInventoryEnvelope.Reserve(changedIdentity, "d".repeat(64), changedRequest, fence);
        assertThatThrownBy(() -> forward.reserve(changed))
                .isInstanceOfSatisfying(InventoryException.class, error -> {
                    assertThat(error.status()).isEqualTo(409);
                    assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
                });
        assertThat(rejectedReserveReplayState()).isEqualTo(after);
        assertThat(query(path, token).getBody()).isEqualTo(proof);
        org.mockito.Mockito.verify(gate).requireAccepted(any(), any());
    }

    @Test
    void forwardReserveRollsBackWhenProofInsertFails() {
        var request = request("STORE-A", "ITEM", 2);
        var identity = new CommandIdentity("RESERVE", request.orderId(), request.reservationId(),
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), key(request),
                "a".repeat(64), "canonical-v1");
        var fence = new ForwardInventoryEnvelope.Fence("trace-1", UUID.randomUUID(), 1);
        var reserve = new ForwardInventoryEnvelope.Reserve(identity, "b".repeat(64), request, fence);
        doAnswer(call -> null).when(gate).requireAccepted(any(), eq("trace-1"));
        var before = compensationState();

        jdbc.execute("ALTER TABLE inventory_journal_proof_history ADD CONSTRAINT reject_test_proof CHECK (false)");
        try {
            assertThatThrownBy(() -> forward.reserve(reserve))
                    .hasRootCauseInstanceOf(java.sql.SQLException.class)
                    .rootCause().satisfies(error ->
                            assertThat(((java.sql.SQLException) error).getSQLState()).isEqualTo("23514"));
            assertThat(compensationState()).isEqualTo(before);
        } finally {
            jdbc.execute("ALTER TABLE inventory_journal_proof_history DROP CONSTRAINT reject_test_proof");
        }
        assertThat(forward.reserve(reserve).path("status").asText()).isEqualTo("RESERVED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_journal_proof_history", Integer.class)).isOne();
    }

    @Test
    void forwardCommitRollsBackBeforeCommitAndRecoversAfterResponseLoss() {
        var request = request("STORE-A", "ITEM", 2);
        var reserveIdentity = new CommandIdentity("RESERVE", request.orderId(), request.reservationId(),
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), key(request),
                "a".repeat(64), "canonical-v1");
        var fence = new ForwardInventoryEnvelope.Fence("trace-1", UUID.randomUUID(), 1);
        var reserve = new ForwardInventoryEnvelope.Reserve(reserveIdentity, "b".repeat(64), request, fence);
        var commitIdentity = new CommandIdentity("COMMIT", request.orderId(), request.reservationId(),
                UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                "inventory:commit:" + request.orderId() + ":" + request.reservationId() + ":v1",
                "c".repeat(64), "canonical-v1");
        var commit = new ForwardInventoryEnvelope.Commit(commitIdentity, "COMMIT-001", fence);
        var calls = new ArrayList<OrderGateClient.Invocation>();
        doAnswer(call -> {
            calls.add(call.getArgument(0));
            if (calls.size() == 3) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        throw new IllegalStateException("Fixture lost Commit response after durable commit");
                    }
                });
            }
            return null;
        }).when(gate).requireAccepted(any(), eq("trace-1"));
        assertThat(forward.reserve(reserve).path("status").asText()).isEqualTo("RESERVED");
        var before = compensationState();

        jdbc.execute("""
                ALTER TABLE inventory_journal_proof_history
                ADD CONSTRAINT reject_test_commit_proof CHECK (operation <> 'COMMIT')
                """);
        try {
            assertThatThrownBy(() -> forward.commit(commit))
                    .hasRootCauseInstanceOf(SQLException.class)
                    .rootCause().satisfies(error -> assertThat(((SQLException) error).getSQLState()).isEqualTo("23514"));
            assertThat(service.reservation(request.reservationId()).status()).isEqualTo("RESERVED");
            assertThat(compensationState()).isEqualTo(before);
        } finally {
            jdbc.execute("ALTER TABLE inventory_journal_proof_history DROP CONSTRAINT reject_test_commit_proof");
        }

        assertThatThrownBy(() -> forward.commit(commit))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Fixture lost Commit response after durable commit");

        String byKey = "/internal/v1/inventory/operations/by-idempotency-key/"
                + commitIdentity.key().replace(":", "%3A");
        var lookup = query(byKey, "order_service_test_token_012345678901234567890");
        assertThat(lookup.getStatusCode()).isEqualTo(HttpStatus.OK);
        var saved = lookup.getBody().path("responsePayload");
        assertThat(saved.path("status").asText()).isEqualTo("COMMITTED");
        assertThat(saved.path("commitId").asText()).isEqualTo("COMMIT-001");
        var after = compensationState();
        var replay = forward.commit(commit);
        assertThat(replay.status()).isEqualTo(saved.path("status").asText());
        assertThat(replay.commitId()).isEqualTo(saved.path("commitId").asText());
        assertThat(replay.committedAt()).isEqualTo(java.time.Instant.parse(saved.path("committedAt").asText()));
        assertThat(compensationState()).isEqualTo(after);
        assertThat(jdbc.queryForObject("""
                SELECT sold_quantity FROM inventory WHERE store_id = 'STORE-A' AND sku = 'ITEM'
                """, Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_operations WHERE operation = 'COMMIT'",
                Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_journal_proof_history WHERE operation = 'COMMIT'",
                Integer.class)).isOne();
        assertThat(calls).extracting(OrderGateClient.Invocation::operation).containsExactly(
                OrderGateClient.Operation.RESERVE, OrderGateClient.Operation.COMMIT, OrderGateClient.Operation.COMMIT);
        assertThat(calls).extracting(OrderGateClient.Invocation::invocationId).doesNotHaveDuplicates();
        assertThat(calls).extracting(OrderGateClient.Invocation::targetTransactionId).doesNotHaveDuplicates();
    }

    @Test
    void forwardReserveAndCommitRequireFreshGateUnderLockBeforeWritingAndReplayWithoutGate() {
        var request = request("STORE-A", "ITEM", 2);
        var reserveIdentity = new CommandIdentity("RESERVE", request.orderId(), request.reservationId(),
                "00000002-0000-4000-8000-000000000007", "00000001-0000-4000-8000-000000000007",
                key(request), "a".repeat(64), "canonical-v1");
        var fence = new ForwardInventoryEnvelope.Fence("trace-1", UUID.randomUUID(), 1);
        var reserve = new ForwardInventoryEnvelope.Reserve(reserveIdentity, "b".repeat(64), request, fence);
        var commitIdentity = new CommandIdentity("COMMIT", request.orderId(), request.reservationId(),
                "00000002-0000-4000-8000-000000000008", "00000001-0000-4000-8000-000000000008",
                "inventory:commit:" + request.orderId() + ":" + request.reservationId() + ":v1",
                "c".repeat(64), "canonical-v1");
        var commit = new ForwardInventoryEnvelope.Commit(commitIdentity, "COMMIT-001", fence);
        var calls = new ArrayList<OrderGateClient.Invocation>();
        doAnswer(call -> {
            var invocation = call.<OrderGateClient.Invocation>getArgument(0);
            calls.add(invocation);
            boolean reserving = invocation.operation() == OrderGateClient.Operation.RESERVE;
            assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_operations", Integer.class))
                    .isEqualTo(reserving ? 0 : 1);
            assertThat(service.stock("STORE-A", "ITEM").availableQuantity()).isEqualTo(reserving ? 8 : 6);
            assertThat(jdbc.queryForObject(
                    "SELECT sold_quantity FROM inventory WHERE store_id = 'STORE-A' AND sku = 'ITEM'", Integer.class))
                    .isZero();
            try (var observer = jdbc.getDataSource().getConnection(); var statement = observer.createStatement()) {
                assertThatThrownBy(() -> statement.executeQuery("""
                        SELECT product_id FROM inventory WHERE store_id = 'STORE-A' AND sku = 'ITEM' FOR UPDATE NOWAIT
                        """)).isInstanceOfSatisfying(java.sql.SQLException.class,
                        error -> assertThat(error.getSQLState()).isEqualTo("55P03"));
            }
            if (calls.size() % 2 == 1) {
                throw new InventoryException(409, "GATE_DENIED", "Fixture denial");
            }
            return null;
        }).when(gate).requireAccepted(any(), eq("trace-1"));

        assertThatThrownBy(() -> forward.reserve(reserve)).isInstanceOf(InventoryException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_order_guards", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_journal_proof_history", Integer.class)).isZero();
        assertThat(service.stock("STORE-A", "ITEM").availableQuantity()).isEqualTo(8);
        var reserved = forward.reserve(reserve);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_evidence_delivery", Integer.class)).isZero();
        var reserveProof = jdbc.queryForMap("""
                SELECT evidence_id, evidence_hash, resource_version, observed_at, result::text
                FROM inventory_journal_proof_history WHERE operation = 'RESERVE'
                """);
        var stateAfterReserve = compensationState();
        for (int replayNumber = 1; replayNumber <= 10; replayNumber++) {
            assertThat(forward.reserve(reserve)).as("Reserve replay %d", replayNumber).isEqualTo(reserved);
        }
        assertThat(compensationState()).isEqualTo(stateAfterReserve);
        String query = "/internal/v1/inventory/operations";
        String resource = "/internal/v1/reservations/by-order/" + request.orderId();
        String byKey = query + "/by-idempotency-key/" + reserveIdentity.key().replace(":", "%3A");
        assertThat(query(resource, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(query(byKey, "x".repeat(45)).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        String token = "order_service_test_token_012345678901234567890";
        String proofPath = "/internal/v1/journal-proofs/" + reserveIdentity.intentId() + "/versions/";
        String proofCommand = "&commandId=" + reserveIdentity.commandId();
        String proofQuery = proofPath + "1?operation=RESERVE" + proofCommand;
        assertThat(query(proofQuery, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(query(proofQuery, "x".repeat(45)).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(query(proofQuery + "&operation=RESERVE", token).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(query(proofPath + "1?operation=RESERVE", token).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(query(proofPath + "-1?operation=RESERVE" + proofCommand, token).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(query(proofPath + "2?operation=RESERVE" + proofCommand, token).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(query(proofPath + "1?operation=COMMIT" + proofCommand, token).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(query(proofPath + "1?operation=RESERVE&commandId=" + UUID.randomUUID(), token).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        var reserveProofResponse = query(proofQuery, token);
        assertThat(reserveProofResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        var historicalReserve = reserveProofResponse.getBody();
        assertThat(historicalReserve.size()).isEqualTo(20);
        assertThat(historicalReserve.path("result")).isEqualTo(reserved);
        assertThat(historicalReserve.path("commandKey").asText()).isEqualTo(reserveIdentity.key());
        assertThat(historicalReserve.path("resourceVersion").isIntegralNumber()).isTrue();
        for (String name : List.of("attemptId", "reasonCode", "amount", "currency", "closure", "tombstone")) {
            assertThat(historicalReserve.path(name).isNull()).as(name).isTrue();
        }
        var saved = query(byKey, token).getBody();
        assertThat(saved.size()).isEqualTo(10);
        assertThat(saved.path("responsePayload")).isEqualTo(reserved);
        assertThat(saved.path("intentId").asText()).isEqualTo(reserveIdentity.intentId());
        assertThat(saved.path("completedAt").asText()).endsWith("Z");
        assertThat(query(query + "/" + saved.path("operationId").asText(), token).getBody()).isEqualTo(saved);
        var current = query(resource, token).getBody();
        assertThat(current.size()).isEqualTo(8);
        assertThat(current.path("status").asText()).isEqualTo("RESERVED");
        assertThat(current.path("reservedAt")).isEqualTo(reserved.path("reservedAt"));
        assertThat(current.path("committedAt").isNull()).isTrue();
        assertThat(current.path("releasedAt").isNull()).isTrue();
        assertThatThrownBy(() -> forward.commit(commit)).isInstanceOf(InventoryException.class);
        assertThat(service.reservation(request.reservationId()).status()).isEqualTo("RESERVED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_operations", Integer.class)).isOne();
        var committed = forward.commit(commit);
        var stateAfterCommit = compensationState();
        for (int replayNumber = 1; replayNumber <= 10; replayNumber++) {
            assertThat(forward.commit(commit)).as("Commit replay %d", replayNumber).isEqualTo(committed);
        }
        assertThat(compensationState()).isEqualTo(stateAfterCommit);

        var changedIdentity = new CommandIdentity("COMMIT", commitIdentity.orderId(), commitIdentity.reservationId(),
                commitIdentity.commandId(), commitIdentity.intentId(), commitIdentity.key(),
                "d".repeat(64), commitIdentity.hashVersion());
        var changedCommit = new ForwardInventoryEnvelope.Commit(changedIdentity, "COMMIT-002", fence);
        assertThatThrownBy(() -> forward.commit(changedCommit))
                .isInstanceOfSatisfying(InventoryException.class, error -> {
                    assertThat(error.status()).isEqualTo(409);
                    assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
                });
        assertThat(compensationState()).isEqualTo(stateAfterCommit);
        assertThat(jdbc.queryForMap("""
                SELECT evidence_id, evidence_hash, resource_version, observed_at, result::text
                FROM inventory_journal_proof_history WHERE operation = 'RESERVE'
                """)).isEqualTo(reserveProof);
        assertThat(jdbc.queryForObject("""
                SELECT result ->> 'commitId' FROM inventory_journal_proof_history WHERE operation = 'COMMIT'
                """, String.class)).isEqualTo(committed.commitId());
        assertThat(query(proofQuery, token).getBody()).isEqualTo(historicalReserve);
        var historicalCommit = query("/internal/v1/journal-proofs/" + commitIdentity.intentId()
                + "/versions/1?operation=COMMIT&commandId=" + commitIdentity.commandId(), token).getBody();
        assertThat(historicalCommit.size()).isEqualTo(20);
        assertThat(historicalCommit.path("result").size()).isOne();
        assertThat(historicalCommit.path("result").path("commitId").asText()).isEqualTo(committed.commitId());
        assertThat(committed.status()).isEqualTo("COMMITTED");
        var currentCommitted = query(resource, token).getBody();
        assertThat(currentCommitted.path("status").asText()).isEqualTo("COMMITTED");
        assertThat(currentCommitted.path("reservedAt")).isEqualTo(current.path("reservedAt"));
        assertThat(java.time.Instant.parse(currentCommitted.path("committedAt").asText()))
                .isEqualTo(committed.committedAt());
        assertThat(query(byKey, token).getBody()).isEqualTo(saved);
        var commitJournal = query(query + "/by-idempotency-key/" + commitIdentity.key().replace(":", "%3A"), token)
                .getBody();
        assertThat(commitJournal.path("status").asText()).isEqualTo("COMMITTED");
        assertThat(query(query + "/" + UUID.randomUUID(), token).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(query(query + "/by-idempotency-key/invalid%20key", token).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(query(query + "/by-idempotency-key/" + reserveIdentity.key().replace(":", "%253A"), token)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(service.stock("STORE-A", "ITEM").availableQuantity()).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_operations", Integer.class)).isEqualTo(2);
        assertThat(calls).extracting(OrderGateClient.Invocation::operation).containsExactly(
                OrderGateClient.Operation.RESERVE, OrderGateClient.Operation.RESERVE,
                OrderGateClient.Operation.COMMIT, OrderGateClient.Operation.COMMIT);
        assertThat(calls).extracting(OrderGateClient.Invocation::invocationId).doesNotHaveDuplicates();
        assertThat(calls).extracting(OrderGateClient.Invocation::targetTransactionId).doesNotHaveDuplicates();
        assertThat(calls).extracting(OrderGateClient.Invocation::payloadHash)
                .containsExactly(reserveIdentity.hash(), reserveIdentity.hash(), commitIdentity.hash(), commitIdentity.hash());
    }

    @Test
    void forwardReserveStockLockTimeoutLeavesInventoryStateUnchanged() throws SQLException {
        var request = request("STORE-A", "ITEM", 2);
        var identity = new CommandIdentity("RESERVE", request.orderId(), request.reservationId(),
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), key(request),
                "a".repeat(64), "canonical-v1");
        var fence = new ForwardInventoryEnvelope.Fence("trace-1", UUID.randomUUID(), 1);
        var reserve = new ForwardInventoryEnvelope.Reserve(identity, "b".repeat(64), request, fence);
        var before = compensationState();

        try (var holder = jdbc.getDataSource().getConnection()) {
            holder.setAutoCommit(false);
            try (var lock = holder.prepareStatement("""
                    SELECT product_id FROM inventory WHERE store_id = ? AND sku = ? FOR UPDATE
                    """)) {
                lock.setString(1, "STORE-A");
                lock.setString(2, "ITEM");
                try (var stock = lock.executeQuery()) {
                    assertThat(stock.next()).isTrue();
                }
                assertThatThrownBy(() -> forward.reserve(reserve))
                        .hasRootCauseInstanceOf(SQLException.class)
                        .rootCause().satisfies(error ->
                                assertThat(((SQLException) error).getSQLState()).isEqualTo("55P03"));
            } finally {
                holder.rollback();
            }
        }

        verifyNoInteractions(gate);
        assertThat(compensationState()).isEqualTo(before);
    }

    private ResponseEntity<com.fasterxml.jackson.databind.JsonNode> query(String path, String token) {
        var headers = new HttpHeaders();
        headers.set("X-Correlation-Id", "trace-1");
        if (token != null) headers.setBearerAuth(token);
        return http.exchange(java.net.URI.create(http.getRootUri() + path), HttpMethod.GET,
                new HttpEntity<>(headers), com.fasterxml.jackson.databind.JsonNode.class);
    }

    @Test
    void runtimeReserveRoutesCannotCreateStockEffectsBeforeGateWiring() throws Exception {
        var request = request("STORE-A", "ITEM", 2);
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key(request));
        var stock = jdbc.queryForList("SELECT to_jsonb(i)::text FROM inventory i ORDER BY product_id", String.class);
        for (String path : List.of("/api/v1/inventory/reservations", "/internal/v1/reservations")) {
            var response = http.exchange(path, HttpMethod.POST, new HttpEntity<>(request, headers), String.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        headers.setBearerAuth("order_service_test_token_012345678901234567890");
        var legacy = http.exchange("/api/v1/inventory/reservations", HttpMethod.POST,
                new HttpEntity<>(request, headers), ApiError.class);
        assertThat(legacy.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(legacy.getBody().code()).isEqualTo("SERVICE_UNAVAILABLE");
        String intent = "00000001-0000-4000-8000-000000000007";
        String command = "00000002-0000-4000-8000-000000000007";
        String preimage = """
                {"intentId":"%s","items":[{"quantity":2,"sku":"ITEM"}],"operation":"RESERVE","orderId":"%s","reservationId":"%s","storeId":"STORE-A"}"""
                .formatted(intent, request.orderId(), request.reservationId());
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(preimage.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String canonicalBody = """
                {"orderId":"%s","reservationId":"%s","storeId":"STORE-A","items":[{"sku":"ITEM","quantity":2}],
                 "commandId":"%s","correlationId":"trace-1","intentId":"%s",
                 "claimToken":"00000003-0000-4000-8000-000000000007","generation":1,"payloadHash":"%s"}
                """.formatted(request.orderId(), request.reservationId(), command, intent, hash);
        headers.set("X-Command-Id", command);
        headers.set("X-Correlation-Id", "trace-1");
        var canonical = http.exchange("/internal/v1/reservations", HttpMethod.POST,
                new HttpEntity<>(canonicalBody, headers), ContractErrorResponse.class);
        assertThat(canonical.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(canonical.getBody().error().code()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(jdbc.queryForList("SELECT to_jsonb(i)::text FROM inventory i ORDER BY product_id", String.class))
                .isEqualTo(stock);
        for (String table : List.of("inventory_order_guards", "reservations", "reservation_items", "inventory_operations")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).isZero();
        }
    }

    @Test
    void forwardReplayUsesTheStoredVersionWithoutChangingStockOrJournal() {
        var request = request("STORE-A", "ITEM", 2);
        String reserveKey = key(request);
        var legacy = service.reserve(request, reserveKey);
        var legacyHash = jdbc.queryForObject("SELECT payload_hash FROM inventory_operations WHERE idempotency_key = ?",
                String.class, reserveKey);
        var reservation = request.reservationId();
        var canonical = new CommandIdentity("RESERVE", request.orderId(), reservation,
                "00000002-0000-4000-8000-000000000007", "00000001-0000-4000-8000-000000000007",
                reserveKey, "a".repeat(64), "canonical-v1");
        assertThatThrownBy(() -> operations.replayForwardReserve(canonical, legacyHash))
                .isInstanceOfSatisfying(InventoryException.class,
                        failure -> assertThat(failure.code()).isEqualTo("RESERVE_HISTORY_UNAVAILABLE"));
        assertThat(jdbc.queryForObject("SELECT hash_schema_version FROM inventory_operations WHERE idempotency_key = ?",
                String.class, reserveKey)).isNull();

        jdbc.update("UPDATE inventory_operations SET hash_schema_version = 'legacy-reserve-v1' WHERE idempotency_key = ?",
                reserveKey);
        var stock = jdbc.queryForList("SELECT to_jsonb(i)::text FROM inventory i ORDER BY product_id", String.class);
        var journal = jdbc.queryForList("SELECT to_jsonb(o)::text FROM inventory_operations o", String.class);
        var replay = operations.replayForwardReserve(canonical, legacyHash).orElseThrow();
        assertThat(replay.path("reservationId").asText()).isEqualTo(reservation);
        assertThat(replay.path("status").asText()).isEqualTo(legacy.status());
        assertThatThrownBy(() -> operations.replayForwardReserve(canonical, "b".repeat(64)))
                .isInstanceOfSatisfying(InventoryException.class,
                        failure -> assertThat(failure.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        assertThat(jdbc.queryForList("SELECT to_jsonb(o)::text FROM inventory_operations o", String.class))
                .isEqualTo(journal);

        jdbc.update("DELETE FROM inventory_operations WHERE idempotency_key = ?", reserveKey);
        operations.save(canonical, 1, null, null, legacy.status(),
                new ReserveResponse(reservation, request.orderId(), legacy.status(), legacy.createdAt(), null));
        var canonicalJournal = jdbc.queryForList("SELECT to_jsonb(o)::text FROM inventory_operations o", String.class);
        assertThat(operations.replayForwardReserve(canonical, legacyHash).orElseThrow()).isEqualTo(replay);
        var other = new CommandIdentity(canonical.operation(), canonical.orderId(), canonical.reservationId(),
                "00000002-0000-4000-8000-000000000008", canonical.intentId(), reserveKey, canonical.hash(),
                canonical.hashVersion());
        assertThatThrownBy(() -> operations.replayForwardReserve(other, legacyHash))
                .isInstanceOfSatisfying(InventoryException.class,
                        failure -> assertThat(failure.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        assertThat(jdbc.queryForList("SELECT to_jsonb(o)::text FROM inventory_operations o", String.class))
                .isEqualTo(canonicalJournal);
        assertThat(jdbc.queryForList("SELECT to_jsonb(i)::text FROM inventory i ORDER BY product_id", String.class))
                .isEqualTo(stock);
    }

    @Test
    void reservesCallerIdAndQueriesByIdOrderAndKey() {
        var request = request("STORE-A", "ITEM", 2);
        var response = post(request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var reservation = response.getBody();
        assertThat(reservation).isNotNull();
        assertThat(reservation.reservationId()).isEqualTo(request.reservationId());
        assertThat(reservation.orderId()).isEqualTo(request.orderId());
        assertThat(reservation.storeId()).isEqualTo("STORE-A");
        assertThat(reservation.status()).isEqualTo("RESERVED");
        assertThat(reservation.items()).containsExactly(new Item("ITEM", 2));
        assertThat(reservation.createdAt()).isNotNull();
        for (String selector : List.of("/" + reservation.reservationId(), "?orderId=" + request.orderId(),
                "?reserveKey=" + key(request), "?idempotencyKey=" + key(request))) {
            var found = http.getForEntity("/api/v1/inventory/reservations" + selector, Reservation.class);
            assertThat(found.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(found.getBody()).isEqualTo(reservation);
        }
        assertThat(service.stock("STORE-A", "ITEM").availableQuantity()).isEqualTo(6);
        assertThat(service.stock("STORE-B", "ITEM").availableQuantity()).isEqualTo(20);
    }

    @Test
    void insufficientStockAndUnknownSkuPersistRejectionWithoutAllocation() {
        for (String sku : List.of("EMPTY", "UNKNOWN")) {
            var request = request("STORE-A", sku, 1);
            var response = post(request);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().status()).isEqualTo("REJECTED");
            assertThat(response.getBody().rejectionReason()).isEqualTo(
                    sku.equals("EMPTY") ? "INSUFFICIENT_STOCK" : "PRODUCT_NOT_FOUND");
            assertThat(service.lookup(null, key(request))).isEqualTo(response.getBody());
            assertThat(post(request).getBody()).isEqualTo(response.getBody());
        }
        assertThat(service.stock("STORE-A", "ITEM").reservedQuantity()).isZero();
    }

    @Test
    void soldStockIsExcludedFromAvailableAndCannotBeReserved() {
        jdbc.update("UPDATE inventory SET sold_quantity = 3, other_commitments = 1 WHERE store_id = ? AND sku = ?",
                "STORE-A", "ITEM");

        assertThat(service.stock("STORE-A", "ITEM").availableQuantity()).isEqualTo(4);
        var rejected = post(request("STORE-A", "ITEM", 5));
        assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rejected.getBody().rejectionReason()).isEqualTo("INSUFFICIENT_STOCK");

        var reserved = post(request("STORE-A", "ITEM", 4));
        assertThat(reserved.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reserved.getBody().status()).isEqualTo("RESERVED");
        assertThat(service.stock("STORE-A", "ITEM").availableQuantity()).isZero();
    }

    @Test
    void multiItemRejectionDoesNotAllocatePartialStock() {
        var request = new ReserveRequest(UUID.randomUUID().toString(), UUID.randomUUID().toString(), "STORE-A",
                List.of(new Item("ITEM", 2), new Item("EMPTY", 1)));
        assertThat(post(request).getBody().status()).isEqualTo("REJECTED");
        assertThat(service.stock("STORE-A", "ITEM").reservedQuantity()).isZero();
    }

    @Test
    void duplicateItemsAreCombinedAndEquivalentReorderedPayloadReplays() {
        var request = new ReserveRequest(UUID.randomUUID().toString(), UUID.randomUUID().toString(), "STORE-A",
                List.of(new Item("ITEM", 1), new Item("ITEM", 2)));
        var first = post(request).getBody();
        var combined = new ReserveRequest(request.orderId(), request.reservationId(), request.storeId(),
                List.of(new Item("ITEM", 3)));
        assertThat(post(combined).getBody()).isEqualTo(first);
        assertThat(service.stock("STORE-A", "ITEM").reservedQuantity()).isEqualTo(3);
    }

    @Test
    void replayDoesNotAllocateAndChangedPayloadIsConflict() {
        var request = request("STORE-A", "ITEM", 2);
        var first = post(request).getBody();
        for (int i = 0; i < 10; i++) { assertThat(post(request).getBody()).isEqualTo(first); }
        for (var changed : List.of(
                new ReserveRequest(request.orderId(), request.reservationId(), "STORE-A", List.of(new Item("ITEM", 3))),
                new ReserveRequest(request.orderId(), UUID.randomUUID().toString(), "STORE-A", request.items()),
                new ReserveRequest(request.orderId(), request.reservationId(), "STORE-B", request.items()))) {
            var response = http.exchange(LegacyReserveFixture.LEGACY, HttpMethod.POST,
                    entity(changed, key(request)), ApiError.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(response.getBody().code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        }
        assertThat(service.stock("STORE-A", "ITEM").reservedQuantity()).isEqualTo(2);
        assertThat(service.stock("STORE-B", "ITEM").reservedQuantity()).isZero();
    }

    @Test
    void reservationIdCannotBeReusedForAnotherOrderAndStockRollsBack() {
        var first = request("STORE-A", "ITEM", 2);
        post(first);
        var second = new ReserveRequest(UUID.randomUUID().toString(), first.reservationId(), "STORE-A", first.items());
        var response = http.exchange(LegacyReserveFixture.LEGACY, HttpMethod.POST,
                entity(second, key(second)), ApiError.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().code()).isEqualTo("RESERVATION_ID_CONFLICT");
        assertThat(service.stock("STORE-A", "ITEM").reservedQuantity()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reservations", Integer.class)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"sku\":\"ITEM\",\"quantity\":0}", "{\"sku\":\"ITEM\",\"quantity\":-1}",
            "{\"sku\":\"ITEM\",\"quantity\":1.5}", "{\"sku\":\"ITEM\"}",
            "{\"sku\":\" \",\"quantity\":1}", "{\"productId\":\"00000000-0000-4000-8000-000000000001\",\"quantity\":1}",
            "null"})
    void invalidItemReturns400WithoutWrites(String item) {
        var request = request("STORE-A", "ITEM", 1);
        String json = "{\"orderId\":\"" + request.orderId() + "\",\"reservationId\":\"" + request.reservationId()
                + "\",\"storeId\":\"STORE-A\",\"items\":[" + item + "]}";
        assertBadRequest(json, key(request));
    }

    @Test
    void missingCommandFieldsHeaderAndWrongKeyAre400() {
        String id = UUID.randomUUID().toString();
        for (String json : List.of("{}",
                "{\"orderId\":\"bad-uuid\",\"items\":[]}",
                "{\"orderId\":\"" + id + "\",\"storeId\":\"STORE-A\",\"items\":[{\"sku\":\"ITEM\",\"quantity\":1}]}")) {
            assertBadRequest(json, "reserve:" + id + ":v1");
        }
        var request = request("STORE-A", "ITEM", 1);
        for (String key : new String[]{null, "wrong-key"}) {
            assertBadRequest(request, key);
        }
    }

    @Test
    void lookupNotFoundAndInvalidSelectorsHaveCorrectStatus() {
        assertThat(http.getForEntity("/api/v1/inventory/reservations/" + UUID.randomUUID().toString(), ApiError.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(http.getForEntity("/api/v1/inventory/reservations", ApiError.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(http.getForEntity("/api/v1/inventory/reservations?orderId=" + UUID.randomUUID().toString()
                        + "&reserveKey=key", ApiError.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(http.getForEntity("/api/v1/inventory/stock?storeId=STORE-A&sku=ITEM", Stock.class)
                .getBody().availableQuantity()).isEqualTo(8);
    }

    @Test
    void upgradesV001DataWithoutResettingStockReservationsOrJournal() throws Exception {
        String schema = "legacy_upgrade";
        var flyway = org.flywaydb.core.Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).defaultSchema(schema);
        flyway.target("1").load().migrate();
        var legacy = new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword()));
        UUID productId = UUID.fromString("00000000-0000-4000-8000-000000000001");
        UUID orderId = UUID.randomUUID();
        UUID reservationId = UUID.randomUUID();
        String reserveKey = "reserve:" + orderId + ":v1";
        String v001Preimage = "RESERVE:" + orderId + "|" + productId + ":2";
        String v001Hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(v001Preimage.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        legacy.update("INSERT INTO inventory(product_id, product_name, on_hand_quantity, reserved_quantity) VALUES (?, 'Legacy', 10, 2)", productId);
        legacy.update("INSERT INTO inventory_order_guards(order_id) VALUES (?)", orderId);
        legacy.update("INSERT INTO reservations(reservation_id, order_id, reserve_key, payload_hash, status) VALUES (?, ?, ?, ?, 'RESERVED')",
                reservationId, orderId, reserveKey, v001Hash);
        legacy.update("INSERT INTO reservation_items(reservation_id, product_id, quantity) VALUES (?, ?, 2)", reservationId, productId);
        var createdAt = legacy.queryForObject("SELECT created_at FROM reservations", java.sql.Timestamp.class);
        flyway.target("7").load().migrate();
        String journalSql = """
                SELECT idempotency_key, payload_hash, response_payload::text, completed_at
                FROM inventory_operations WHERE idempotency_key = ?
                """;
        String versionSql = "SELECT hash_schema_version FROM inventory_operations WHERE idempotency_key = ?";
        var originalJournal = legacy.queryForMap(journalSql, reserveKey);
        assertThat(originalJournal).containsEntry("payload_hash", v001Hash).containsEntry("completed_at", createdAt);
        assertThat(legacy.queryForObject(versionSql, String.class, reserveKey)).isEqualTo("legacy-reserve-v1");

        flyway.target("8").load().migrate();

        assertThat(legacy.queryForMap(journalSql, reserveKey)).isEqualTo(originalJournal);
        assertThat(legacy.queryForObject(versionSql, String.class, reserveKey)).isNull();
        assertThat(legacy.queryForObject("SELECT payload_hash FROM reservations", String.class)).isEqualTo(v001Hash);
        assertThat(legacy.queryForObject("SELECT sku FROM inventory", String.class)).isEqualTo("DEMO-ITEM");
        assertThat(legacy.queryForObject("SELECT reserved_quantity FROM inventory", Integer.class)).isEqualTo(2);
        assertThat(legacy.queryForObject("SELECT store_id FROM reservations", String.class)).isEqualTo("DEMO-STORE");
        assertThat(legacy.queryForObject("SELECT sku FROM reservation_items", String.class)).isEqualTo("DEMO-ITEM");
        assertThat(legacy.queryForObject("SELECT reservation_id FROM reservations", String.class)).isEqualTo(reservationId.toString());

        var journalAtV008 = legacy.queryForMap("SELECT * FROM inventory_operations WHERE idempotency_key = ?", reserveKey);
        flyway.target("9").load().migrate();

        assertThat(legacy.queryForMap("SELECT * FROM inventory_operations WHERE idempotency_key = ?", reserveKey))
                .isEqualTo(journalAtV008);
        assertThat(legacy.queryForObject("SELECT count(*) FROM inventory_journal_proof_history", Integer.class))
                .isZero();
    }

    @Test
    void concurrentOrdersDoNotOversell() throws Exception {
        var tasks = new ArrayList<Callable<Reservation>>();
        for (int i = 0; i < 12; i++) {
            var request = request("STORE-A", "ITEM", 2);
            tasks.add(() -> service.reserve(request, key(request)));
        }
        var results = concurrently(tasks);
        assertThat(results.stream().filter(r -> r.status().equals("RESERVED")).count()).isEqualTo(4);
        assertThat(results.stream().filter(r -> r.status().equals("REJECTED")).count()).isEqualTo(8);
        assertThat(service.stock("STORE-A", "ITEM").availableQuantity()).isZero();
        assertThat(service.stock("STORE-A", "ITEM").reservedQuantity()).isEqualTo(8);
    }

    @Test
    void concurrentDuplicatesHaveOneReservationAndOneStockEffect() throws Exception {
        var request = request("STORE-A", "ITEM", 2);
        var tasks = new ArrayList<Callable<Reservation>>();
        for (int i = 0; i < 12; i++) { tasks.add(() -> service.reserve(request, key(request))); }
        assertThat(concurrently(tasks)).extracting(Reservation::reservationId).containsOnly(request.reservationId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reservations", Integer.class)).isEqualTo(1);
        assertThat(service.stock("STORE-A", "ITEM").reservedQuantity()).isEqualTo(2);
    }

    private List<Reservation> concurrently(List<Callable<Reservation>> tasks) throws Exception {
        var pool = Executors.newFixedThreadPool(tasks.size());
        var ready = new CountDownLatch(tasks.size());
        var start = new CountDownLatch(1);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<Reservation>>();
            for (var task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(15, TimeUnit.SECONDS)) { throw new IllegalStateException("Start timed out"); }
                    return task.call();
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var results = new ArrayList<Reservation>();
            for (var future : futures) { results.add(future.get(30, TimeUnit.SECONDS)); }
            return results;
        } finally {
            start.countDown();
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    private void assertBadRequest(Object body, String key) {
        var response = http.exchange(LegacyReserveFixture.LEGACY, HttpMethod.POST, entity(body, key), ApiError.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().code()).isEqualTo("INVALID_REQUEST");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reservations", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_order_guards", Integer.class)).isZero();
        assertThat(service.stock("STORE-A", "ITEM").reservedQuantity()).isZero();
    }

    private ResponseEntity<Reservation> post(ReserveRequest request) {
        return http.exchange(LegacyReserveFixture.LEGACY, HttpMethod.POST, entity(request, key(request)), Reservation.class);
    }

    private HttpEntity<?> entity(Object body, String key) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) { headers.set("Idempotency-Key", key); }
        return new HttpEntity<>(body, headers);
    }

    private ReserveRequest request(String store, String sku, int quantity) {
        return new ReserveRequest(UUID.randomUUID().toString(), UUID.randomUUID().toString(), store, List.of(new Item(sku, quantity)));
    }

    private String key(ReserveRequest request) { return "reserve:" + request.orderId() + ":v1"; }

    private void stock(String store, String sku, int quantity) {
        jdbc.update("INSERT INTO inventory(product_id, sku, store_id, product_name, on_hand_quantity) VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID(), sku, store, sku, quantity);
    }
}
