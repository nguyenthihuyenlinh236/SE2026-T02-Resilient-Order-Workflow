package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.example.orderworkflow.inventory.api.InventoryDtos.Item;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.Claim;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.PostDisposition;
import com.example.orderworkflow.inventory.repository.InventoryEvidenceDeliveryClaims.Queue;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Commit;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Fence;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Reserve;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.example.orderworkflow.inventory.service.InventoryEvidenceDeliveryResume;
import com.example.orderworkflow.inventory.service.InventoryEvidenceDeliveryResume.Approval;
import com.example.orderworkflow.inventory.service.InventoryEvidenceSender;
import com.example.orderworkflow.inventory.service.InventoryForwardService;
import com.example.orderworkflow.inventory.service.OrderGateClient;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;

@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(properties = {"inventory.evidence-delivery.fixture-enqueue-enabled=true",
        "inventory.evidence-delivery.fixture-sender-enabled=true",
        "spring.sql.init.mode=never", "management.health.rabbit.enabled=false"})
class InventoryEvidenceEnqueueIntegrationTests {
    private static final String CORRELATION = "original-trace";
    private static final String SERVICE_TOKEN = "inventory_sender_test_credential_012345678901234";
    private static final String RECEIVED_AT = "2026-12-16T00:00:00Z";
    private static PostgreSQLContainer<?> postgres;
    private static EvidenceHttpsFixture https;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) throws Exception {
        https = new EvidenceHttpsFixture();
        properties.add("inventory.evidence-delivery.order-origin", https::origin);
        properties.add("inventory.evidence-delivery.ssl-bundle", () -> "evidence-fixture");
        properties.add("ORDER_INTERNAL_INVENTORY_TOKEN", () -> SERVICE_TOKEN);
        properties.add("spring.ssl.bundle.jks.evidence-fixture.truststore.location", () -> https.keyStore.toUri().toString());
        properties.add("spring.ssl.bundle.jks.evidence-fixture.truststore.password", () -> EvidenceHttpsFixture.STORE_PASSWORD);
        properties.add("spring.ssl.bundle.jks.evidence-fixture.truststore.type", () -> "PKCS12");
        String url = System.getenv("INVENTORY_FIXTURE_JDBC");
        if (url == null) {
            postgres = new PostgreSQLContainer<>("postgres:16");
            postgres.start();
            properties.add("spring.datasource.url", postgres::getJdbcUrl);
            properties.add("spring.datasource.username", postgres::getUsername);
            properties.add("spring.datasource.password", postgres::getPassword);
        } else {
            String schema = "enqueue_" + UUID.randomUUID().toString().replace("-", "");
            properties.add("spring.flyway.default-schema", () -> schema);
            properties.add("spring.datasource.url", () -> url + (url.contains("?") ? "&" : "?")
                    + "currentSchema=" + schema);
            properties.add("spring.datasource.username", () -> System.getenv("INVENTORY_FIXTURE_USER"));
            properties.add("spring.datasource.password", () -> System.getenv().getOrDefault("PGPASSWORD", ""));
        }
    }

    @AfterAll
    static void stopDatabase() throws java.io.IOException {
        try {
            if (https != null) https.close();
        } finally {
            if (postgres != null) postgres.stop();
        }
    }

    @Autowired InventoryForwardService forward;
    @Autowired JdbcTemplate jdbc;
    @Autowired InventoryEvidenceDeliveryClaims claims;
    @Autowired InventoryEvidenceSender sender;
    @Autowired InventoryEvidenceDeliveryResume resume;
    @MockitoBean OrderGateClient gate;
    @MockitoBean InventoryEvidenceDeliveryResume.Authority resumeAuthority;

    @BeforeEach
    void seed() {
        https.requests.clear();
        https.replies.clear();
        InventoryProofFixtureReset.clear(jdbc);
        jdbc.execute("TRUNCATE inventory_closure_tombstones, inventory_closure_journal,"
                + " inventory_evidence_delivery, inventory_journal_proof_history, inventory_operations,"
                + " reservation_items, reservations, inventory");
        jdbc.update("DELETE FROM inventory_order_guards");
        jdbc.update("""
                INSERT INTO inventory(product_id, sku, store_id, product_name, on_hand_quantity)
                VALUES (?, 'SKU', 'STORE', 'Item', 10)
                """, UUID.randomUUID());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESERVED", "REJECTED", "COMMITTED"})
    void deliveryInsertFailureRollsBackAndRetryCreatesExactlyOneDelivery(String status) {
        var reserve = reserve("REJECTED".equals(status) ? 11 : 3, CORRELATION);
        Supplier<?> effect;
        if ("COMMITTED".equals(status)) {
            forward.reserve(reserve);
            var commit = commit(reserve.fence());
            effect = () -> forward.commit(commit);
        } else {
            effect = () -> forward.reserve(reserve);
        }
        var before = snapshot();
        jdbc.execute("""
                CREATE FUNCTION reject_test_delivery() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM inventory_journal_proof_history p
                            JOIN inventory_operations o USING (operation_id) WHERE p.operation_id = NEW.operation_id) THEN
                        RAISE EXCEPTION 'Fixture expected journal and proof before enqueue';
                    END IF;
                    RAISE EXCEPTION 'Fixture rejected delivery insert' USING ERRCODE = '23514';
                END $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER reject_test_delivery BEFORE INSERT ON inventory_evidence_delivery
                    FOR EACH ROW EXECUTE FUNCTION reject_test_delivery()
                    """);
            assertThatThrownBy(effect::get).rootCause().hasMessageContaining("Fixture rejected delivery insert");
            assertThat(snapshot()).isEqualTo(before);
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS reject_test_delivery ON inventory_evidence_delivery");
            jdbc.execute("DROP FUNCTION reject_test_delivery()");
        }

        var result = effect.get();
        assertThat(jdbc.queryForMap("""
                SELECT d.state, d.next_action, d.correlation_id, d.attempt_count
                FROM inventory_evidence_delivery d JOIN inventory_operations o USING (operation_id)
                JOIN inventory_journal_proof_history p USING (operation_id) WHERE o.status = ?
                """, status)).containsEntry("state", "PENDING").containsEntry("next_action", "POST")
                .containsEntry("correlation_id", CORRELATION).containsEntry("attempt_count", 0L);
        var committed = snapshot();
        assertThat(effect.get()).isEqualTo(result);
        assertThat(snapshot()).isEqualTo(committed);
    }

    @Test
    void gateDenialAndUnsupportedFixtureCorrelationLeaveNoWrites() {
        var before = snapshot();
        assertThatThrownBy(() -> forward.reserve(reserve(3, "trace with space")))
                .isInstanceOfSatisfying(InventoryException.class, error -> assertThat(error.code()).isEqualTo("VALIDATION_ERROR"));
        verifyNoInteractions(gate);
        doThrow(new InventoryException(409, "GATE_DENIED", "Fixture rejected Gate"))
                .when(gate).requireAccepted(any(), anyString());
        assertThatThrownBy(() -> forward.reserve(reserve(3, CORRELATION)))
                .isInstanceOfSatisfying(InventoryException.class, error -> assertThat(error.code()).isEqualTo("GATE_DENIED"));
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HELD", "DELIVERED"})
    void exactAndConflictingReplaysPreserveExistingDelivery(String state) {
        var command = reserve(3, CORRELATION);
        var saved = forward.reserve(command);
        if (state.equals("HELD")) {
            jdbc.update("""
                    UPDATE inventory_evidence_delivery SET state = 'HELD', next_attempt_at = NULL,
                        attempt_count = 1, last_attempt_at = clock_timestamp(), last_failure_code = 'POST_CONFLICT'
                    """);
        } else {
            jdbc.update("""
                    UPDATE inventory_evidence_delivery SET state = 'DELIVERED', next_attempt_at = NULL, next_action = NULL,
                        attempt_count = 1, last_attempt_at = clock_timestamp(), completed_at = clock_timestamp(),
                        confirmation_source = 'POST', receipt_disposition = 'ACCEPTED', receipt_received_at = clock_timestamp()
                    """);
        }
        var before = snapshot();
        var tracing = new Fence("replay-trace", UUID.randomUUID(), 2);
        assertThat(forward.reserve(new Reserve(command.identity(), command.legacyHash(), command.request(), tracing)))
                .isEqualTo(saved);
        var id = command.identity();
        var conflicting = new CommandIdentity(id.operation(), id.orderId(), id.reservationId(), id.commandId(),
                id.intentId(), id.key(), "c".repeat(64), id.hashVersion());
        assertThatThrownBy(() -> forward.reserve(new Reserve(conflicting, command.legacyHash(), command.request(), tracing)))
                .isInstanceOfSatisfying(InventoryException.class,
                        error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        assertThat(snapshot()).isEqualTo(before);
        verify(gate).requireAccepted(any(), eq(CORRELATION));
        verifyNoMoreInteractions(gate);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyOneOfTwoWorkersClaimsTheSameDueOrExpiredDelivery(boolean expired) throws Exception {
        forward.reserve(reserve(3, CORRELATION));
        Claim prior = null;
        if (expired) {
            prior = claims.claimNext(Queue.DUE).orElseThrow();
            expireLease();
        }
        var queue = expired ? Queue.EXPIRED : Queue.DUE;
        var workers = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        try {
            var first = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return claims.claimNext(queue);
            });
            var second = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return claims.claimNext(queue);
            });
            var winners = List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS)).stream()
                    .flatMap(Optional::stream).toList();
            assertThat(winners).hasSize(1);
            var winner = winners.get(0);
            if (expired) {
                assertThat(winner.operationId()).isEqualTo(prior.operationId());
                assertThat(winner.token()).isNotEqualTo(prior.token());
            }
            assertThat(winner.correlationId()).isEqualTo(CORRELATION);
            assertThat(winner.attemptCount()).isEqualTo(expired ? 2 : 1);
            assertThat(jdbc.queryForMap("""
                    SELECT state, claim_token, attempt_count, lease_until - last_attempt_at = interval '15 seconds' AS lease
                    FROM inventory_evidence_delivery
                    """)).containsEntry("state", "IN_FLIGHT").containsEntry("claim_token", winner.token())
                    .containsEntry("attempt_count", winner.attemptCount()).containsEntry("lease", true);
        } finally {
            workers.shutdownNow();
            assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void expiredTokenCannotCompleteBeforeOrAfterReclaimAndCurrentGetCanComplete() {
        forward.reserve(reserve(3, CORRELATION));
        jdbc.update("UPDATE inventory_evidence_delivery SET next_action = 'GET'");
        var original = claims.claimNext(Queue.DUE).orElseThrow();
        var receivedAt = Instant.parse("2026-12-16T00:00:00Z");
        expireLease();
        var expired = snapshot();
        assertThat(claims.completeGet(original, receivedAt)).isFalse();
        assertThat(snapshot()).isEqualTo(expired);

        var successor = claims.claimNext(Queue.EXPIRED).orElseThrow();
        assertThat(successor.token()).isNotEqualTo(original.token());
        assertThat(successor.action()).isEqualTo(original.action());
        var reclaimed = snapshot();
        assertThat(claims.completeGet(original, receivedAt)).isFalse();
        assertThat(claims.completePost(successor, PostDisposition.ACCEPTED, receivedAt)).isFalse();
        assertThat(snapshot()).isEqualTo(reclaimed);
        assertThat(claims.completeGet(successor, receivedAt)).isTrue();
        assertThat(claims.completeGet(successor, receivedAt)).isFalse();
        assertThat(jdbc.queryForMap("""
                SELECT state, next_action, confirmation_source, receipt_disposition, receipt_received_at,
                    claim_token, lease_until, attempt_count FROM inventory_evidence_delivery
                """)).containsEntry("state", "DELIVERED").containsEntry("confirmation_source", "GET")
                .containsEntry("receipt_disposition", null).containsEntry("receipt_received_at", Timestamp.from(receivedAt))
                .containsEntry("claim_token", null).containsEntry("lease_until", null)
                .containsEntry("next_action", null).containsEntry("attempt_count", 2L);
    }

    @Test
    void skipsFutureDeliveryAndPersistsPostDispositionOnlyOnValidCompletion() {
        forward.reserve(reserve(3, CORRELATION));
        jdbc.update("UPDATE inventory_evidence_delivery SET next_attempt_at = clock_timestamp() + interval '1 hour'");
        assertThat(claims.claimNext(Queue.DUE)).isEmpty();
        jdbc.update("UPDATE inventory_evidence_delivery SET next_attempt_at = clock_timestamp()");
        var claim = claims.claimNext(Queue.EXPIRED).orElseThrow();
        var receivedAt = Instant.parse("2026-12-16T00:00:00Z");
        assertThat(claims.completePost(claim, PostDisposition.DUPLICATE, receivedAt)).isTrue();
        assertThat(jdbc.queryForMap("""
                SELECT confirmation_source, receipt_disposition, receipt_received_at FROM inventory_evidence_delivery
                """)).containsEntry("confirmation_source", "POST").containsEntry("receipt_disposition", "DUPLICATE")
                .containsEntry("receipt_received_at", Timestamp.from(receivedAt));
        assertThat(claims.claimNext(Queue.DUE)).isEmpty();
    }

    private void expireLease() {
        jdbc.update("UPDATE inventory_evidence_delivery SET lease_until = clock_timestamp() - interval '1 second'");
    }

    @Test
    void lostPostReceiptThenGet404RetriesExactPostWithoutImplicitRequests() {
        var reserve = reserve(11, CORRELATION);
        forward.reserve(reserve);
        https.replies.add(request -> null);

        assertThat(sender.runOnce()).isTrue();
        assertThat(https.requests).hasSize(1);
        var first = https.requests.remove();
        assertThat(first.method()).isEqualTo("POST");
        assertThat(first.body().size()).isEqualTo(16);
        assertThat(first.body().path("resourceId").asText()).isEqualTo("RES-1");
        assertThat(first.body().path("status").asText()).isEqualTo("REJECTED");
        assertThat(first.headers().getFirst("X-Command-Id")).isEqualTo(reserve.identity().commandId());
        assertThat(first.headers().getFirst("Authorization").equals("Bearer " + SERVICE_TOKEN)).isTrue();
        assertThat(first.headers().getFirst("X-Correlation-Id")).isEqualTo(CORRELATION);
        assertThat(delivery()).containsEntry("state", "PENDING").containsEntry("next_action", "GET")
                .containsEntry("last_failure_code", "POST_UNCERTAIN").containsEntry("attempt_count", 1L);
        assertThat(sender.runOnce()).isFalse();

        makeDue();
        https.replies.add(request -> new EvidenceHttpsFixture.Reply(404, "{}"));
        assertThat(sender.runOnce()).isTrue();
        assertThat(https.requests).hasSize(1);
        var get = https.requests.remove();
        assertThat(get.method()).isEqualTo("GET");
        assertThat(get.path()).endsWith("/" + first.body().path("evidenceId").asText());
        assertThat(get.headers().getFirst("Idempotency-Key")).isNull();
        assertThat(get.headers().getFirst("X-Command-Id")).isNull();
        assertThat(delivery()).containsEntry("state", "PENDING").containsEntry("next_action", "POST")
                .containsEntry("last_failure_code", "GET_UNCONFIRMED").containsEntry("attempt_count", 2L);

        makeDue();
        https.replies.add(request -> postReceipt(request, "DUPLICATE"));
        assertThat(sender.runOnce()).isTrue();
        assertThat(https.requests).hasSize(1);
        var replay = https.requests.remove();
        assertThat(replay.body()).isEqualTo(first.body());
        assertThat(replay.headers().getFirst("Idempotency-Key")).isEqualTo(first.headers().getFirst("Idempotency-Key"));
        assertThat(replay.headers().getFirst("X-Correlation-Id")).isEqualTo(CORRELATION);
        assertThat(delivery()).containsEntry("state", "DELIVERED").containsEntry("confirmation_source", "POST")
                .containsEntry("receipt_disposition", "DUPLICATE").containsEntry("attempt_count", 3L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXACT", "MISMATCH", "OVERSIZE"})
    void getConfirmsOnlyExactBoundedEvidence(String response) {
        forward.reserve(reserve(3, CORRELATION));
        https.replies.add(request -> new EvidenceHttpsFixture.Reply(202, "{}"));
        assertThat(sender.runOnce()).isTrue();
        var submitted = https.requests.remove().body();
        var envelope = submitted.<ObjectNode>deepCopy();
        if (response.equals("MISMATCH")) envelope.put("evidenceHash", "c".repeat(64));
        String body = response.equals("OVERSIZE") ? "x".repeat(16 * 1024 + 1)
                : "{\"evidence\":" + envelope + ",\"receivedAt\":\"" + RECEIVED_AT + "\"}";
        makeDue();
        https.replies.add(request -> new EvidenceHttpsFixture.Reply(200, body));
        assertThat(sender.runOnce()).isTrue();
        assertThat(https.requests).hasSize(1);
        if (response.equals("EXACT")) {
            assertThat(delivery()).containsEntry("state", "DELIVERED").containsEntry("confirmation_source", "GET")
                    .containsEntry("receipt_disposition", null);
        } else {
            assertThat(delivery()).containsEntry("state", "HELD").containsEntry("last_failure_code", "GET_INVALID_PROOF");
        }
    }

    @ParameterizedTest
    @CsvSource({"400, POST_INVALID_REQUEST", "401, POST_UNAUTHENTICATED", "403, POST_FORBIDDEN",
            "404, POST_BINDING_NOT_FOUND", "409, POST_CONFLICT"})
    void definitivePostRejectionHoldsDelivery(int status, String failure) {
        forward.reserve(reserve(3, CORRELATION));
        https.replies.add(request -> new EvidenceHttpsFixture.Reply(status, "{}"));
        assertThat(sender.runOnce()).isTrue();
        assertThat(https.requests).hasSize(1);
        assertThat(delivery()).containsEntry("state", "HELD").containsEntry("last_failure_code", failure);
        assertThat(sender.runOnce()).isFalse();
    }

    @Test
    void staleReceiptIsTerminalForDeliveryOnly() {
        forward.reserve(reserve(3, CORRELATION));
        https.replies.add(request -> postReceipt(request, "STALE"));
        assertThat(sender.runOnce()).isTrue();
        assertThat(https.requests).hasSize(1);
        assertThat(delivery()).containsEntry("state", "DELIVERED").containsEntry("receipt_disposition", "STALE");
        assertThat(jdbc.queryForObject("SELECT status FROM reservations", String.class)).isEqualTo("RESERVED");
    }

    @ParameterizedTest
    @CsvSource({"503, PENDING, GET", "409, HELD, POST", "202, DELIVERED,"})
    void commitReplayAndConflictPreserveEvidenceAndDelivery(int postStatus, String state, String nextAction) {
        var reserve = reserve(3, CORRELATION);
        forward.reserve(reserve);
        var commit = commit(reserve.fence());
        var saved = forward.commit(commit);
        assertThat(saved.status()).isEqualTo("COMMITTED");
        https.replies.add(request -> postReceipt(request, "ACCEPTED"));
        https.replies.add(request -> postStatus == 202
                ? postReceipt(request, "ACCEPTED") : new EvidenceHttpsFixture.Reply(postStatus, "{}"));
        assertThat(sender.runOnce()).isTrue();
        assertThat(sender.runOnce()).isTrue();
        assertThat(https.requests).hasSize(2);
        var reservePost = https.requests.remove();
        var commitPost = https.requests.remove();
        assertThat(reservePost.body().path("operation").asText()).isEqualTo("RESERVE");
        assertThat(commitPost.body().path("operation").asText()).isEqualTo("COMMIT");
        assertThat(commitPost.body().path("evidenceId")).isNotEqualTo(reservePost.body().path("evidenceId"));
        assertThat(commitPost.headers().getFirst("X-Command-Id")).isEqualTo(commit.identity().commandId());
        assertThat(jdbc.queryForMap("""
                SELECT on_hand_quantity - reserved_quantity - sold_quantity - other_commitments AS available,
                       reserved_quantity, sold_quantity FROM inventory WHERE sku = 'SKU'
                """)).containsEntry("available", 7).containsEntry("reserved_quantity", 0).containsEntry("sold_quantity", 3);
        assertThat(jdbc.queryForMap("""
                SELECT d.state, d.next_action, d.attempt_count, d.correlation_id FROM inventory_evidence_delivery d
                JOIN inventory_operations o USING (operation_id) WHERE o.operation = 'COMMIT'
                """)).containsEntry("state", state).containsEntry("next_action", nextAction)
                .containsEntry("attempt_count", 1L).containsEntry("correlation_id", CORRELATION);

        var before = snapshot();
        var id = commit.identity();
        var retry = new Fence("retry-trace", UUID.randomUUID(), 2);
        var replay = new Commit(id, commit.commitId(), retry);
        for (int i = 1; i <= 10; i++) {
            assertThat(forward.commit(replay)).as("Commit replay %d", i).isEqualTo(saved);
            assertThat(snapshot()).as("Database after replay %d", i).isEqualTo(before);
        }

        var differentCommand = new CommandIdentity(id.operation(), id.orderId(), id.reservationId(),
                UUID.randomUUID().toString(), id.intentId(), id.key(), id.hash(), id.hashVersion());
        assertThatThrownBy(() -> forward.commit(new Commit(differentCommand, commit.commitId(), retry)))
                .isInstanceOfSatisfying(InventoryException.class, error -> {
                    assertThat(error.status()).isEqualTo(409);
                    assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
                });
        assertThat(snapshot()).isEqualTo(before);
        verify(gate, times(2)).requireAccepted(any(), eq(CORRELATION));
        verifyNoMoreInteractions(gate);
        assertThat(https.requests).isEmpty();
    }

    @Test
    void resumeRequiresApprovalAndAuditsOnlyTheCommittedHeldTransition(CapturedOutput output) {
        forward.reserve(reserve(3, CORRELATION));
        https.replies.add(request -> new EvidenceHttpsFixture.Reply(409, "{}"));
        assertThat(sender.runOnce()).isTrue();
        var operation = jdbc.queryForObject("SELECT operation_id FROM inventory_evidence_delivery", UUID.class);
        var before = snapshot();
        var identity = deliveryIdentity();

        assertThat(resume.resumeHeld(operation)).isFalse();
        assertThat(snapshot()).isEqualTo(before);
        assertThat(output.getAll()).doesNotContain("delivery resumed operationId=" + operation);

        when(resumeAuthority.authorize(operation)).thenReturn(Optional.of(new Approval("operator-1", "remediation-54")));
        assertThat(resume.resumeHeld(operation)).isTrue();
        assertThat(deliveryIdentity()).isEqualTo(identity);
        assertThat(delivery()).containsEntry("state", "PENDING").containsEntry("next_action", "POST")
                .containsEntry("attempt_count", 1L).containsEntry("last_failure_code", "POST_CONFLICT");
        assertThat(resume.resumeHeld(operation)).isFalse();
        assertThat(output.getAll().lines().filter(line -> line.contains("delivery resumed operationId=" + operation)))
                .singleElement().asString().contains("actorId=operator-1", "remediationReference=remediation-54",
                        "attemptCount=1", "priorFailureCode=POST_CONFLICT");
        assertThat(https.requests).hasSize(1);

        https.replies.add(request -> postReceipt(request, "ACCEPTED"));
        assertThat(sender.runOnce()).isTrue();
        var first = https.requests.remove();
        var replay = https.requests.remove();
        assertThat(replay.body()).isEqualTo(first.body());
        assertThat(replay.headers().getFirst("Idempotency-Key")).isEqualTo(first.headers().getFirst("Idempotency-Key"));
        assertThat(delivery()).containsEntry("state", "DELIVERED").containsEntry("attempt_count", 2L);
        assertThat(resume.resumeHeld(operation)).isFalse();
    }

    private Map<String, Object> deliveryIdentity() {
        return jdbc.queryForMap("""
                SELECT d.operation_id, d.correlation_id, d.created_at, d.attempt_count, d.last_attempt_at,
                       p.evidence_id, p.evidence_hash, p.resource_version, o.idempotency_key, o.payload_hash
                FROM inventory_evidence_delivery d JOIN inventory_journal_proof_history p USING (operation_id)
                JOIN inventory_operations o USING (operation_id)
                """);
    }

    private void makeDue() {
        jdbc.update("UPDATE inventory_evidence_delivery SET next_attempt_at = clock_timestamp() WHERE state = 'PENDING'");
    }

    private Map<String, Object> delivery() {
        return jdbc.queryForMap("""
                SELECT state, next_action, last_failure_code, attempt_count, confirmation_source, receipt_disposition
                FROM inventory_evidence_delivery
                """);
    }

    private static EvidenceHttpsFixture.Reply postReceipt(EvidenceHttpsFixture.Request request, String disposition) {
        return new EvidenceHttpsFixture.Reply(202, """
                {"evidenceId":"%s","disposition":"%s","receivedAt":"%s"}
                """.formatted(request.body().path("evidenceId").asText(), disposition, RECEIVED_AT));
    }

    private Reserve reserve(int quantity, String correlation) {
        return new Reserve(identity("RESERVE", "reserve:ORD-1:v1"), "b".repeat(64),
                new ReserveRequest("ORD-1", "RES-1", "STORE", List.of(new Item("SKU", quantity))),
                new Fence(correlation, UUID.randomUUID(), 1));
    }

    private Commit commit(Fence fence) {
        return new Commit(identity("COMMIT", "inventory:commit:ORD-1:RES-1:v1"), "COMMIT-1", fence);
    }

    private CommandIdentity identity(String operation, String key) {
        return new CommandIdentity(operation, "ORD-1", "RES-1", UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), key, "a".repeat(64), "canonical-v1");
    }

    private List<String> snapshot() {
        return jdbc.queryForList("""
                SELECT to_jsonb(t)::text FROM inventory t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_order_guards t UNION ALL
                SELECT to_jsonb(t)::text FROM reservations t UNION ALL
                SELECT to_jsonb(t)::text FROM reservation_items t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_operations t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_journal_proof_history t UNION ALL
                SELECT to_jsonb(t)::text FROM inventory_evidence_delivery t ORDER BY 1
                """, String.class);
    }
}
