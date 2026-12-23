package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orderworkflow.order.ControlledForwardTestDriver.Slot;
import com.example.orderworkflow.order.api.OrderDtos.CreateOrderRequest;
import com.example.orderworkflow.order.api.OrderDtos.ItemRequest;
import com.example.orderworkflow.order.orchestration.ForwardRunner;
import com.example.orderworkflow.order.security.OrderPrincipal;
import com.example.orderworkflow.order.service.OrderService;
import com.example.orderworkflow.order.orchestration.ForwardRunner.Outcome;
import com.example.orderworkflow.order.repository.SagaRepository.ForwardClaim;
import com.example.orderworkflow.order.repository.OrderEvidenceIntake;
import com.example.orderworkflow.order.repository.OrderEvidenceIntake.Disposition;
import com.example.orderworkflow.order.repository.OrderEvidenceIntake.Facts;
import com.example.orderworkflow.order.repository.OrderEvidenceIntake.JournalSnapshot;
import com.example.orderworkflow.order.repository.OrderEvidenceIntake.OwnerJournal;
import com.example.orderworkflow.order.repository.OrderEvidenceIntake.Tombstone;
import com.example.orderworkflow.order.repository.OrderGateAuthority;
import com.example.orderworkflow.order.repository.OrderGateAuthority.Invocation;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Claim;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.ClosureJournal;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Evidence;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Intent;
import com.example.orderworkflow.order.repository.SagaRepository;
import com.example.orderworkflow.order.repository.DurableRetryRepository;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Action;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation;
import com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig;
import com.example.orderworkflow.order.service.OrderException;
import com.example.orderworkflow.order.service.OrderService;
import com.example.orderworkflow.order.security.OrderPrincipal;
import com.example.orderworkflow.order.service.OrderStateMachine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false", "order.dispatch.lock-timeout=3s",
        "order.gate.lock-timeout=3s", "order.dispatch.send-budget=2"})
class OrderGateAuthorityIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final String HASH = "a".repeat(64);
    private static final String INVENTORY = "inventory-service";
    private static final String PAYMENT = "payment-service";
    private static final String INVENTORY_TOKEN = randomBearer();
    private static final String PAYMENT_TOKEN = randomBearer();
    private static final String TLS_PASSWORD = UUID.randomUUID().toString();
    private static final Path KEYSTORE = makeKeyStore();
    private static final HttpClient HTTP = makeClient();

    private static final java.util.concurrent.ConcurrentMap<String, ProofReply> PROOFS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentMap<String, java.util.concurrent.CyclicBarrier> PROOF_BARRIERS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentMap<String, java.util.concurrent.atomic.AtomicInteger>
            DELIVERY_LOOKUPS = new java.util.concurrent.ConcurrentHashMap<>();
    private record ProofPause(CountDownLatch entered, CountDownLatch release) { }
    private static final java.util.concurrent.ConcurrentMap<String, ProofPause> DELIVERY_PAUSES =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger FOLLOWED_REDIRECTS =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final com.sun.net.httpserver.HttpsServer OWNER = proofServer();
    private static final java.util.concurrent.ExecutorService OWNER_THREADS = Executors.newCachedThreadPool();
    private record ProofReply(int status, byte[] body, String service, long bodyDelayMillis) { }

    @org.junit.jupiter.api.BeforeAll
    static void startOwner() {
        OWNER.setExecutor(OWNER_THREADS);
        OWNER.start();
    }

    @org.junit.jupiter.api.AfterAll
    static void stopOwner() {
        OWNER.stop(0);
        OWNER_THREADS.shutdownNow();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("order.payment-attempt.http-enabled", () -> true);
        properties.add("order.capture-authority.statement-timeout", () -> "350ms");
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("ORDER_INTERNAL_INVENTORY_TOKEN", () -> INVENTORY_TOKEN);
        properties.add("ORDER_INTERNAL_PAYMENT_TOKEN", () -> PAYMENT_TOKEN);
        properties.add("server.ssl.enabled", () -> true);
        properties.add("server.ssl.key-store", KEYSTORE::toUri);
        properties.add("server.ssl.key-store-password", () -> TLS_PASSWORD);
        properties.add("server.ssl.key-store-type", () -> "PKCS12");
        for (String service : java.util.List.of("inventory", "payment")) {
            properties.add("order.evidence.proof." + service + ".base-url",
                    () -> "https://localhost:" + OWNER.getAddress().getPort());
            properties.add("order.evidence.proof." + service + ".bearer-token", () -> service + "-owner-fixture");
        }
        properties.add("order.evidence.proof.ssl-bundle", () -> "owner-fixture");
        properties.add("spring.ssl.bundle.jks.owner-fixture.truststore.location", KEYSTORE::toUri);
        properties.add("spring.ssl.bundle.jks.owner-fixture.truststore.password", () -> TLS_PASSWORD);
        properties.add("spring.ssl.bundle.jks.owner-fixture.truststore.type", () -> "PKCS12");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired OrderService orders;
    @Autowired SagaRepository sagas;
    @Autowired OrderGateAuthority gate;
    @Autowired OrderEvidenceIntake evidence;
    @Autowired com.example.orderworkflow.order.service.OwnerJournalProofClient ownerProofClient;
    @Autowired com.example.orderworkflow.order.service.OwnerJournalProofProperties proofProperties;
    @Autowired OrderStateMachine machine;
    @Autowired com.example.orderworkflow.order.service.CompensationIntentCoordinator compensation;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;
    @LocalServerPort int port;

    @Test
    void takeoverReauthorizesSameIntentWithoutRewritingIssueGeneration() throws Exception {
        var f = order();
        var reserve = intent(f, f.claim(), "RESERVE", Map.of("reservationId", f.reservation()));
        var step = step(reserve);
        var first = send(step, f.claim());
        var old = invocation(f, reserve, f.claim(), "tx-old", INVENTORY, null);
        assertThat(decide(old).decision()).isEqualTo("ACCEPTED");

        var current = takeover(f);
        assertThat(current.generation()).isEqualTo(8);
        scheduleRetry(step, current);
        assertThatThrownBy(() -> send(step, f.claim())).hasMessageContaining("Stale Saga claim");
        var stale = invocation(f, reserve, f.claim(), "tx-stale", INVENTORY, null);
        assertThat(decide(stale).reasonCode()).isEqualTo("STALE_GENERATION");

        var second = send(step, current);
        assertThat(second).isNotEqualTo(first);
        assertThat(jdbc.queryForMap("""
                SELECT issued_generation,dispatch_generation,command_id,idempotency_key,payload_hash
                FROM saga_intents WHERE intent_id=?
                """, reserve.id())).containsEntry("issued_generation", 7L).containsEntry("dispatch_generation", 8L)
                .containsEntry("command_id", reserve.commandId()).containsEntry("idempotency_key", reserve.key())
                .containsEntry("payload_hash", HASH);
        assertThat(jdbc.queryForList("""
                SELECT (new_state->>'generation')::bigint FROM saga_audit
                WHERE order_id=? AND action='SEND_AUTHORIZED' ORDER BY happened_at
                """, Long.class, f.orderId())).containsExactly(7L, 8L);
        assertThat(decide(invocation(f, reserve, current, "tx-current", INVENTORY, null)).decision())
                .isEqualTo("ACCEPTED");
    }

    @Test
    void gateReplayIsImmutableAndNewTargetTransactionRequiresNewInvocation() throws Exception {
        var f = order();
        var reserve = intent(f, f.claim(), "RESERVE", Map.of("reservationId", f.reservation()));
        send(step(reserve), f.claim());
        var first = invocation(f, reserve, f.claim(), "tx-1", INVENTORY, null);
        var second = invocation(f, reserve, f.claim(), "tx-2", INVENTORY, null);
        var snapshot = decide(first);
        assertThat(snapshot.decision()).isEqualTo("ACCEPTED");
        assertThat(decide(first)).isEqualTo(snapshot);
        assertThat(decide(second).decisionId()).isNotEqualTo(snapshot.decisionId());
        assertThat(gate.query(INVENTORY, first.invocationId())).contains(snapshot);
        assertThat(gate.query(PAYMENT, first.invocationId())).isEmpty();
        assertThatThrownBy(() -> jdbc.update("UPDATE gate_invocations SET decision_id=? WHERE invocation_id=?",
                UUID.randomUUID(), first.invocationId())).hasMessageContaining("snapshot is immutable");
        assertThatThrownBy(() -> gate.decide(INVENTORY, "wrong-key", "corr", first))
                .isInstanceOfSatisfying(OrderException.class, error ->
                        assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        var duplicateTarget = invocation(f, reserve, f.claim(), "tx-1", INVENTORY, null);
        assertThatThrownBy(() -> decide(duplicateTarget))
                .isInstanceOfSatisfying(OrderException.class, error ->
                        assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        var changedFencing = new Invocation(first.invocationId(), first.orderId(), first.intentId(), first.operation(),
                first.commandId(), first.targetTransactionId(), null, HASH, UUID.randomUUID(), 7, INVENTORY);
        assertThatThrownBy(() -> decide(changedFencing)).isInstanceOfSatisfying(OrderException.class,
                error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        var changedHash = new Invocation(first.invocationId(), first.orderId(), first.intentId(), first.operation(),
                first.commandId(), first.targetTransactionId(), null, "b".repeat(64), first.claimToken(), 7, INVENTORY);
        assertThatThrownBy(() -> decide(changedHash)).isInstanceOfSatisfying(OrderException.class,
                error -> assertThat(error.code()).isEqualTo("INVALID_PAYLOAD_HASH"));
        assertThatThrownBy(() -> gate.decide(PAYMENT, key(first), "corr", first))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(403));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_audit WHERE order_id=? AND action='GATE_DECISION'",
                Integer.class, f.orderId())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT request_hash FROM gate_invocations WHERE invocation_id=?",
                String.class, first.invocationId())).isNotEqualTo(HASH);
        takeover(f);
        assertThat(decide(first)).isEqualTo(snapshot);
    }

    @Test
    void authorizationIsAtomicWithSendTraceAndSingleWinner() throws Exception {
        var f = order();
        var reserve = intent(f, f.claim(), "RESERVE", Map.of("reservationId", f.reservation()));
        var step = step(reserve);
        jdbc.execute("""
                CREATE FUNCTION reject_gate_test_send() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'send trace rejected'; END $$
                """);
        jdbc.execute("""
                CREATE TRIGGER reject_gate_test_send BEFORE INSERT ON saga_attempts
                FOR EACH ROW EXECUTE FUNCTION reject_gate_test_send()
                """);
        try {
            assertThatThrownBy(() -> send(step, f.claim())).hasMessageContaining("send trace rejected");
            assertThat(jdbc.queryForMap("SELECT status,dispatch_generation FROM saga_intents WHERE intent_id=?", reserve.id()))
                    .containsEntry("status", "AUTHORIZED").containsEntry("dispatch_generation", null);
            assertThat(sendCount(step)).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER reject_gate_test_send ON saga_attempts");
            jdbc.execute("DROP FUNCTION reject_gate_test_send()");
        }
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> trySend(start, step, f.claim()));
            var second = pool.submit(() -> trySend(start, step, f.claim()));
            start.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isNotEqualTo(second.get(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertThat(sendCount(step)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND'",
                Integer.class, step)).isOne();
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(status -> send(step, f.claim())))
                .hasMessageContaining("must commit before returning");
    }

    @Test
    void sendRequiresDueScheduleAndCannotExceedBudget() throws Exception {
        var f = order();
        var reserve = intent(f, f.claim(), "RESERVE", Map.of("reservationId", f.reservation()));
        var step = step(reserve);
        assertThat(decide(invocation(f, reserve, f.claim(), "tx-ungranted", INVENTORY, null)).decision())
                .isEqualTo("DENIED");
        send(step, f.claim());
        assertThat(sagas.updateStep(step, "NOT_STARTED", "IN_PROGRESS", "TRANSIENT", "{}",
                Instant.now().plusSeconds(60), null, null, "retry", f.claim().token(), f.claim().generation())).isOne();
        assertThatThrownBy(() -> send(step, f.claim())).hasMessageContaining("no current dispatch right");
        jdbc.update("UPDATE saga_steps SET next_attempt_at=clock_timestamp() WHERE step_id=?", step);
        send(step, f.claim());
        jdbc.update("UPDATE saga_steps SET next_attempt_at=clock_timestamp() WHERE step_id=?", step);
        assertThatThrownBy(() -> send(step, f.claim())).hasMessageContaining("no current dispatch right");
        assertThat(sendCount(step)).isEqualTo(2);
    }

    @Test
    void gateUsesClockAfterLockAndDeniesPreviouslyDispatchedForwardAtTtl() throws Exception {
        var f = order();
        var reserve = intent(f, f.claim(), "RESERVE", Map.of("reservationId", f.reservation()));
        send(step(reserve), f.claim());
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp()+interval '600 milliseconds' WHERE order_id=?", f.orderId());
        var invocation = invocation(f, reserve, f.claim(), "tx-lock-wait", INVENTORY, null);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var pending = new TransactionTemplate(transactions).execute(status -> {
                jdbc.queryForList("SELECT order_id FROM orders WHERE order_id=? FOR UPDATE", f.orderId());
                var result = pool.submit(() -> decide(invocation));
                jdbc.execute("SELECT pg_sleep(0.9)");
                assertThat(result.isDone()).isFalse();
                return result;
            });
            assertThat(pending.get(5, TimeUnit.SECONDS).decision()).isEqualTo("DENIED");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void lockWaitAcrossTtlCannotAuthorizeForwardSend() throws Exception {
        var f = order();
        var reserve = intent(f, f.claim(), "RESERVE", Map.of("reservationId", f.reservation()));
        var step = step(reserve);
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp()+interval '600 milliseconds' WHERE order_id=?", f.orderId());
        var start = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var result = new TransactionTemplate(transactions).execute(status -> {
                jdbc.queryForList("SELECT order_id FROM orders WHERE order_id=? FOR UPDATE", f.orderId());
                var pending = pool.submit(() -> trySend(start, step, f.claim()));
                start.countDown();
                jdbc.execute("SELECT pg_sleep(0.9)");
                assertThat(pending.isDone()).isFalse();
                return pending;
            });
            assertThat(result.get(5, TimeUnit.SECONDS)).isFalse();
        } finally {
            pool.shutdownNow();
        }
        assertThat(sendCount(step)).isZero();
        assertThat(decide(invocation(f, reserve, f.claim(), "tx-expired", INVENTORY, null)).decision())
                .isEqualTo("DENIED");
    }

    @Test
    void expiredUnknownCaptureRejectsLegacyUnboundClosure() throws Exception {
        var f = order();
        var capture = capture(f);
        send(step(capture.intent()), f.claim());
        var current = takeover(f);
        scheduleRetry(step(capture.intent()), current);
        send(step(capture.intent()), current);

        UUID attempt = capture.attempt();
        UUID obligation = capture.obligation();
        var observation = new Evidence(UUID.randomUUID(), capture.intent().id(), capture.intent().commandId(),
                attempt, null, PAYMENT, "CAPTURE", attempt.toString(), "1", "NO_EFFECT", "{}", HASH,
                "b".repeat(64), "canonical-v1", null, null, null, Instant.now());
        var closeKey = "closure:payment-service:CAPTURE:" + capture.intent().commandId() + ":" + attempt + ":v1";
        assertThatThrownBy(() -> persistence.recordClosureEvidence(f.orderId(), observation,
                new ClosureJournal("old-closure", closeKey, 7L, Instant.now(), null)))
                .hasMessageContaining("does not cover");
        jdbc.update("UPDATE payment_attempts SET status='UNKNOWN' WHERE attempt_id=?", attempt);
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
        var closure = intent(f, current, "CLOSURE", Map.of("operation", "CAPTURE",
                "intentId", capture.intent().id().toString(), "commandId", capture.intent().commandId().toString(),
                "attemptId", attempt.toString(), "obligationId", obligation.toString(),
                "ownerPrincipalId", f.owner(), "payloadHash", HASH));
        assertThatThrownBy(() -> send(step(closure), current)).hasMessageContaining("no current dispatch right");
        assertThat(decide(invocation(f, closure, current, "tx-closure", PAYMENT, attempt)).decision())
                .isEqualTo("DENIED");
        assertThat(machine.claimExpired(f.orderId(), current.token(), current.generation())).isNull();
        assertThat(jdbc.queryForObject("SELECT branch FROM sagas WHERE order_id=?", String.class, f.orderId()))
                .isEqualTo("SUCCESS");
        var refund = newIntent(f, "REFUND", Map.of("paymentId", "PAY-NOT-VERIFIED"));
        assertThatThrownBy(() -> persistence.insertIntent(f.orderId(), current.token(), current.generation(), refund))
                .hasMessageContaining("verified successful Capture Attempt");
        var release = intent(f, current, "RELEASE", Map.of("reservationId", f.reservation()));
        assertThatThrownBy(() -> send(step(release), current)).hasMessageContaining("no current dispatch right");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_intents WHERE intent_id=?",
                Integer.class, refund.id())).isZero();
        assertThat(decide(invocation(f, release, current, "tx-release", INVENTORY, null)).decision()).isEqualTo("DENIED");
    }

    @Test
    void forwardGateAcceptsCanonicalCaptureAndCommitOnlyAfterMatchingProof() throws Exception {
        var f = order();
        var capture = capture(f, true);
        // Authorize CAPTURE while the verified Reserve proof and current Attempt are in place.
        send(step(capture.intent()), f.claim());
        var capGate = invocation(f, capture.intent(), f.claim(), "tx-capture", PAYMENT, capture.attempt());
        assertThat(decide(capGate).decision()).isEqualTo("ACCEPTED");
        var wrong = invocation(f, capture.intent(), f.claim(), "tx-wrong-attempt", PAYMENT, UUID.randomUUID());
        assertThatThrownBy(() -> decide(wrong)).isInstanceOfSatisfying(OrderException.class,
                error -> assertThat(error.status()).isEqualTo(404));
        var wrongOrder = new Invocation(UUID.randomUUID(), order().orderId(), capGate.intentId(), capGate.operation(),
                capGate.commandId(), "tx-wrong-order", capGate.attemptId(), capGate.payloadHash(),
                capGate.claimToken(), capGate.generation(), PAYMENT);
        assertThatThrownBy(() -> decide(wrongOrder)).isInstanceOfSatisfying(OrderException.class,
                error -> assertThat(error.status()).isEqualTo(404));
        var commit = canonicalIntent(f, "COMMIT", Map.of("reservationId", f.reservation(), "commitId", "commit-1"));
        assertThat(persistence.insertIntent(f.orderId(), f.claim().token(), f.claim().generation(), commit)).isTrue();
        assertThatThrownBy(() -> send(step(commit), f.claim())).hasMessageContaining("no current dispatch right");
        assertThat(decide(invocation(f, commit, f.claim(), "tx-missing-capture", INVENTORY, null)).decision())
                .isEqualTo("DENIED");

        UUID receiptId = UUID.randomUUID();
        var body = envelope(f, capture.intent(), receiptId.toString(), PAYMENT, capture.attempt(), null, "SUCCEEDED", 10);
        assertThat(intake(body, capture.intent(), captureResult("POSTED", false)).disposition())
                .isEqualTo(Disposition.ACCEPTED);
        assertThat(persistence.findCurrentAttempt(f.orderId()).orElseThrow().status()).isEqualTo("NOT_STARTED");
        assertThat(persistence.applyCaptureEvidence(f.orderId(), f.claim().token(), f.claim().generation(), storedEvidenceId(PAYMENT, receiptId.toString())))
                .isTrue();
        jdbc.update("UPDATE users SET roles=ARRAY['CUSTOMER'] WHERE principal_id=?", f.owner());
        var paid = orders.get(f.orderId(), customer(f));
        assertThat(paid.attempts()).singleElement().satisfies(a -> assertThat(a.status()).isEqualTo("SUCCEEDED"));
        assertThat(paid.canRetryPayment()).isFalse();
        send(step(commit), f.claim());
        assertThat(decide(invocation(f, commit, f.claim(), "tx-commit", INVENTORY, null)).decision())
                .isEqualTo("ACCEPTED");
        // Simulate absent authoritative proof despite an existing COMMIT dispatch marker.
        jdbc.update("DELETE FROM verified_evidence WHERE evidence_id=?", storedEvidenceId(PAYMENT, receiptId.toString()));
        assertThat(decide(invocation(f, commit, f.claim(), "tx-commit-proof-missing", INVENTORY, null)).decision())
                .isEqualTo("DENIED");
        assertThat(intake(body, capture.intent(), captureResult("POSTED", false)).disposition())
                .isEqualTo(Disposition.ACCEPTED);
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
        assertThat(decide(invocation(f, commit, f.claim(), "tx-commit-after-ttl", INVENTORY, null)).decision())
                .isEqualTo("DENIED");
    }

    @Autowired org.springframework.beans.factory.config.AutowireCapableBeanFactory beans;

    private record RefundFixture(Fixture f, Capture capture, String paymentId, Claim expiry) {}

    private RefundFixture refundExpiry() throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        UUID captureEvidence = UUID.randomUUID();
        String paymentId = "PAY-" + captureEvidence;
        var captureBody = envelope(f, capture.intent(), captureEvidence.toString(), PAYMENT,
                capture.attempt(), paymentId, "SUCCEEDED", 10);
        assertThat(intake(captureBody, capture.intent(), captureResult("POSTED", false)
                .put("paymentId", paymentId)).disposition()).isEqualTo(Disposition.ACCEPTED);
        assertThat(persistence.applyCaptureEvidence(f.orderId(), f.claim().token(), f.claim().generation(), storedEvidenceId(PAYMENT, captureEvidence.toString())))
                .isTrue();

        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
        var expiry = machine.claimExpired(f.orderId(), f.claim().token(), f.claim().generation());
        assertThat(expiry).isNotNull();
        return new RefundFixture(f,capture,paymentId,expiry);
    }

    @Test
    void refundWorkerTakesExpiredClaimAndQueriesAfterLostResponse() throws Exception {
        var fixture=refundExpiry();
        var f=fixture.f();
        var paymentId=fixture.paymentId();

        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                """,f.orderId());
        var postCount=new java.util.concurrent.atomic.AtomicInteger();
        var getCount=new java.util.concurrent.atomic.AtomicInteger();
        String path="/internal/v1/payments/"+paymentId+"/refunds";
        String key="payment:refund:"+f.orderId()+":"+paymentId+":v1";
        String lookup="/internal/v1/payments/refunds/by-idempotency-key/"+key;
        OWNER.createContext(path, exchange -> {
            try {
                if ("POST".equals(exchange.getRequestMethod())
                        && key.equals(exchange.getRequestHeaders().getFirst("Idempotency-Key"))) postCount.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
            } finally { exchange.close(); }
        });
        OWNER.createContext(lookup, exchange -> {
            try {
                if ("GET".equals(exchange.getRequestMethod())) getCount.incrementAndGet();
                exchange.sendResponseHeaders(404,-1);
            } finally { exchange.close(); }
        });
        var worker=new com.example.orderworkflow.order.repository.RefundProbe(beans,f.orderId()).worker();
        try {
            worker.start();
            worker.start();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(45)).until(() -> getCount.get()>0);
        } finally {
            worker.stop();
            OWNER.removeContext(path);
            OWNER.removeContext(lookup);
        }
        assertThat(worker.isRunning()).isFalse();
        assertThat(postCount.get()).isOne();
        assertThat(jdbc.queryForMap("""
                SELECT st.attempt_count,st.retry_reason,b.status FROM saga_steps st JOIN saga_obligations b USING(saga_id)
                WHERE b.order_id=? AND b.type='PAYMENT_REFUND' AND st.operation='REFUND'
                """,f.orderId())).containsEntry("attempt_count",1).containsEntry("status","OPEN")
                .containsEntry("retry_reason","EFFECT_UNRESOLVED");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"SUCCEEDED","FAILED","RESTART"})
    void refundCallerRequiresIndependentProof(String mode) throws Exception {
        var fixture=refundExpiry();
        var f=fixture.f();
        var capture=fixture.capture();
        var paymentId=fixture.paymentId();
        var expiry=fixture.expiry();

        var probe=new com.example.orderworkflow.order.repository.RefundProbe(beans,f.orderId());
        probe.admit(expiry);
        var refund=jdbc.queryForObject("""
                SELECT i.* FROM saga_intents i JOIN sagas s USING(saga_id)
                WHERE s.order_id=? AND i.operation='REFUND'
                """,(rs,n) -> new Intent(rs.getObject("intent_id",UUID.class),"REFUND",rs.getObject("command_id",UUID.class),
                rs.getString("idempotency_key"),rs.getString("request_payload"),rs.getString("payload_hash"),
                rs.getString("hash_schema_version")),f.orderId());
        probe.admit(expiry);
        UUID step=step(refund);
        assertThat(sendCount(step)).isOne();
        var invocation=invocation(f,refund,expiry,"refund-caller",PAYMENT,capture.attempt());
        assertThat(decide(invocation).decision()).isEqualTo("ACCEPTED");
        String path="/internal/v1/payments/"+paymentId+"/refunds";
        var received=new java.util.concurrent.CompletableFuture<com.fasterxml.jackson.databind.JsonNode>();
        OWNER.createContext(path, exchange -> {
            try {
                received.complete(json.readTree(exchange.getRequestBody()));
                // Loss after the request was received. No owner proof in this transport.
            } finally { exchange.close(); }
        });
        Claim owner=expiry;
        try {
            if ("RESTART".equals(mode)) {
                owner=takeover(new Fixture(f.orderId(), f.reservation(), f.owner(), expiry));
                assertThat(decide(invocation(f,refund,expiry,"fenced-refund",PAYMENT,capture.attempt())).decision())
                        .isEqualTo("DENIED");
                var successor=new com.example.orderworkflow.order.repository.RefundProbe(beans,f.orderId());
                successor.admit(owner);
                probe=successor;
            } else {
                probe.send();
                var body=received.get(5,java.util.concurrent.TimeUnit.SECONDS);
                assertThat(body.path("reason").asText()).isEqualTo("ORDER_EXPIRED");
                assertThat(body.path("payloadHash").asText()).isEqualTo(refund.hash());
                assertThat(body.path("claimToken").asText()).isEqualTo(expiry.token().toString());
            }
        } finally { OWNER.removeContext(path); }
        assertThat(jdbc.queryForMap("SELECT retry_in_flight, retry_reason FROM saga_steps WHERE step_id=?",step))
                .containsEntry("retry_in_flight",null).containsEntry("retry_reason","EFFECT_UNRESOLVED");
        boolean failed="FAILED".equals(mode);
        String result=failed ? "FAILED" : "SUCCEEDED";
        var eid=UUID.randomUUID().toString();
        var envelope=envelope(f,refund,eid,PAYMENT,capture.attempt(),paymentId,result,1);
        var journal=ownerJournal(refundFacts(f,refund,capture.attempt(),paymentId,result,1),refund,
                json.createObjectNode().put("paymentId",paymentId).put("refundId","REF-"+eid));
        assertThat(evidence.intake(PAYMENT,evidenceKey(envelope),wire(envelope),journal).disposition())
                .isEqualTo(Disposition.ACCEPTED);
        probe.admit(owner);
        assertThat(jdbc.queryForMap("""
                SELECT st.retry_reason,st.retry_waiter,st.retry_in_flight,st.next_query_at,st.next_attempt_at,
                       st.attempt_count,b.status FROM saga_steps st JOIN saga_obligations b USING(saga_id)
                WHERE st.step_id=? AND b.type='PAYMENT_REFUND'
                """,step)).containsEntry("retry_reason",failed ? "MANUAL_INTERVENTION":"FINAL_OUTCOME")
                .containsEntry("retry_waiter",null).containsEntry("retry_in_flight",null)
                .containsEntry("next_query_at",null).containsEntry("next_attempt_at",null)
                .containsEntry("attempt_count",1).containsEntry("status",failed ? "OPEN":"CLOSED");
        if (failed) assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_audit WHERE order_id=? AND action='REFUND_MANUAL'",
                Integer.class,f.orderId())).isOne();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"missing","branch","journal","generation","stale"})
    void refundRequiresOpenCompensationObligation(String fault) throws Exception {
        var fixture=refundExpiry();
        var f=fixture.f();
        var capture=fixture.capture();
        var paymentId=fixture.paymentId();
        var expiry=fixture.expiry();
        var draft = canonicalIntent(f, "REFUND", Map.of("paymentId", paymentId, "reason", "ORDER_EXPIRED"));
        var refund = new Intent(draft.id(), draft.operation(), draft.commandId(),
                "payment:refund:" + f.orderId() + ":" + paymentId + ":v1",
                draft.payload(), draft.hash(), draft.hashVersion());
        assertThat(persistence.insertIntent(f.orderId(), expiry.token(), expiry.generation(), refund)).isTrue();
        assertThat(jdbc.queryForObject("SELECT payment_attempt_id FROM saga_intents WHERE intent_id=?",
                UUID.class, refund.id())).isEqualTo(capture.attempt());

        assertThatThrownBy(() -> send(step(refund), expiry)).isInstanceOf(IllegalStateException.class);
        // Reproduce the historical committed SEND, then lose the obligation before fresh Gate.
        jdbc.update("""
                INSERT INTO saga_obligations(obligation_id,saga_id,order_id,type,owner_service,related_entity_id,opened_at)
                SELECT gen_random_uuid(),saga_id,order_id,'PAYMENT_REFUND','payment-service',?,clock_timestamp()
                FROM sagas WHERE order_id=?
                """, paymentId, f.orderId());
        send(step(refund), expiry);
        var historical=invocation(f,refund,expiry,"refund-before-loss",PAYMENT,capture.attempt());
        var grant=decide(historical);
        assertThat(grant.decision()).isEqualTo("ACCEPTED");
        switch (fault) {
            case "missing" -> assertThat(jdbc.update(
                    "DELETE FROM saga_obligations WHERE order_id=? AND type='PAYMENT_REFUND'",f.orderId())).isOne();
            case "branch" -> {
                var pool=Executors.newSingleThreadExecutor();
                try {
                    var pending=new TransactionTemplate(transactions).execute(status -> {
                        jdbc.queryForList("SELECT order_id FROM orders WHERE order_id=? FOR UPDATE",f.orderId());
                        var future=pool.submit(() -> decide(invocation(f,refund,expiry,"refund-racing-branch",
                                PAYMENT,capture.attempt())));
                        org.awaitility.Awaitility.await().pollInSameThread().atMost(Duration.ofSeconds(2))
                                .until(() -> jdbc.queryForObject("""
                                    SELECT EXISTS(SELECT FROM pg_stat_activity
                                      WHERE pg_backend_pid()=ANY(pg_blocking_pids(pid)))
                                    """,Boolean.class));
                        jdbc.update("UPDATE orders SET status='COMPENSATING' WHERE order_id=?",f.orderId());
                        jdbc.update("UPDATE sagas SET branch='FAILURE' WHERE order_id=?",f.orderId());
                        return future;
                    });
                    assertThat(pending.get(5,TimeUnit.SECONDS).decision()).isEqualTo("DENIED");
                } finally { pool.shutdownNow(); }
            }
            case "journal" -> assertThat(jdbc.update(
                    "DELETE FROM saga_attempts WHERE step_id=? AND kind='SEND'",step(refund))).isOne();
            case "generation" -> jdbc.update(
                    "UPDATE saga_steps SET saga_generation=saga_generation+1 WHERE intent_id=?",refund.id());
            case "stale" -> takeover(new Fixture(f.orderId(), f.reservation(), f.owner(), expiry));
            default -> throw new AssertionError(fault);
        }
        var gateRequest = invocation(f, refund, expiry, "refund-tx-1", PAYMENT, capture.attempt());
        var accepted = post(gateRequest, PAYMENT_TOKEN, key(gateRequest), wire(gateRequest));
        expect(accepted, 200, "DENIED");
        assertThat(decide(historical)).isEqualTo(grant);
    }

    @Test
    void refundGateAndEvidenceBindToVerifiedSuccessfulCaptureAttempt() throws Exception {
        var fixture=refundExpiry();
        var f=fixture.f();
        var capture=fixture.capture();
        var paymentId=fixture.paymentId();
        var expiry=fixture.expiry();
        var refund = compensation.materialize(f.orderId(), expiry.token(), expiry.generation()).createdIntent();
        assertThat(refund).isNotNull();
        assertThat(refund.operation()).isEqualTo("REFUND");
        assertThat(refund.key()).isEqualTo("payment:refund:" + f.orderId() + ":" + paymentId + ":v1");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM saga_obligations WHERE order_id=? AND type='PAYMENT_REFUND'
                    AND status='OPEN' AND owner_service='payment-service' AND related_entity_id=?
                """, Integer.class, f.orderId(), paymentId)).isOne();
        assertThat(jdbc.queryForObject("SELECT payment_attempt_id FROM saga_intents WHERE intent_id=?",
                UUID.class, refund.id())).isEqualTo(capture.attempt());

        send(step(refund), expiry);
        var gateRequest = invocation(f, refund, expiry, "refund-tx-1", PAYMENT, capture.attempt());
        var accepted = post(gateRequest, PAYMENT_TOKEN, key(gateRequest), wire(gateRequest));
        expect(accepted, 200, "ACCEPTED");
        var decision = json.readTree(accepted.body());
        assertThat(decision.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "invocationId", "decisionId", "decision", "reasonCode", "decidedAt", "generation");
        assertThat(decision.path("invocationId").asText()).isEqualTo(gateRequest.invocationId().toString());
        assertThat(decision.path("decisionId").asText()).isNotBlank();
        assertThat(decision.path("decision").asText()).isEqualTo("ACCEPTED");
        assertThat(decision.path("reasonCode").isNull()).isTrue();
        assertThat(decision.path("decidedAt").asText()).isNotBlank();
        assertThat(decision.path("generation").asLong()).isEqualTo(expiry.generation());
        assertThat(json.readTree(post(gateRequest, PAYMENT_TOKEN, key(gateRequest), wire(gateRequest)).body()))
                .isEqualTo(decision);
        assertThat(json.readTree(get(gateRequest.invocationId(), PAYMENT_TOKEN).body())).isEqualTo(decision);
        assertThat(get(gateRequest.invocationId(), INVENTORY_TOKEN).statusCode()).isEqualTo(404);

        int decisions = jdbc.queryForObject("SELECT count(*) FROM gate_invocations WHERE intent_id=?",
                Integer.class, refund.id());
        Long dispatchGeneration = jdbc.queryForObject("SELECT dispatch_generation FROM saga_intents WHERE intent_id=?",
                Long.class, refund.id());
        var missingAttempt = invocation(f, refund, expiry, "refund-missing-attempt", PAYMENT, null);
        assertError(post(missingAttempt, PAYMENT_TOKEN, key(missingAttempt), wire(missingAttempt)), 400,
                "VALIDATION_ERROR");
        var wrongAttempt = invocation(f, refund, expiry, "refund-wrong-attempt", PAYMENT, UUID.randomUUID());
        assertError(post(wrongAttempt, PAYMENT_TOKEN, key(wrongAttempt), wire(wrongAttempt)), 404,
                "INTENT_OR_RESOURCE_NOT_FOUND");
        var other = capture(order(), true);
        var crossOrder = invocation(f, refund, expiry, "refund-cross-order-attempt", PAYMENT, other.attempt());
        assertError(post(crossOrder, PAYMENT_TOKEN, key(crossOrder), wire(crossOrder)), 404,
                "INTENT_OR_RESOURCE_NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gate_invocations WHERE intent_id=?",
                Integer.class, refund.id())).isEqualTo(decisions);
        assertThat(jdbc.queryForObject("SELECT dispatch_generation FROM saga_intents WHERE intent_id=?",
                Long.class, refund.id())).isEqualTo(dispatchGeneration);

        String refundEvidenceId = UUID.randomUUID().toString();
        var refundBody = envelope(f, refund, refundEvidenceId, PAYMENT, capture.attempt(), paymentId,
                "SUCCEEDED", 1);
        var refundResult = json.createObjectNode().put("paymentId", paymentId).put("refundId", "REF-" + refundEvidenceId);
        var ownerFacts = refundFacts(f, refund, capture.attempt(), paymentId, "SUCCEEDED", 1);
        var ownerJournal = ownerJournal(ownerFacts, refund, refundResult);
        var current = takeover(new Fixture(f.orderId(), f.reservation(), f.owner(), expiry));
        var authority = refundAuthoritySnapshot(f, refund);
        assertThat(evidence.intake(PAYMENT, evidenceKey(refundBody), wire(refundBody), ownerJournal).disposition())
                .isEqualTo(Disposition.ACCEPTED);
        assertThat(evidence.intake(PAYMENT, evidenceKey(refundBody), wire(refundBody), ownerJournal).disposition())
                .isEqualTo(Disposition.DUPLICATE);
        assertThat(jdbc.queryForMap("""
                SELECT payment_attempt_id,resource_id,entity_id,amount,currency
                FROM verified_evidence WHERE evidence_id=?
                """, storedEvidenceId(PAYMENT, refundEvidenceId)))
                .containsEntry("payment_attempt_id", capture.attempt())
                .containsEntry("resource_id", paymentId)
                .containsEntry("entity_id", "REF-" + refundEvidenceId)
                .containsEntry("currency", "VND");

        var missingEvidenceAttempt = refundBody.deepCopy().putNull("attemptId").put("evidenceId", UUID.randomUUID().toString());
        assertThatThrownBy(() -> evidence.intake(PAYMENT, evidenceKey(missingEvidenceAttempt), wire(missingEvidenceAttempt),
                ownerJournal))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(400));

        var failed = envelope(f, refund, UUID.randomUUID().toString(), PAYMENT, capture.attempt(), paymentId,
                "FAILED", 2);
        var failedFacts = refundFacts(f, refund, capture.attempt(), paymentId, "FAILED", 2);
        assertThatThrownBy(() -> evidence.intake(PAYMENT, evidenceKey(failed), wire(failed),
                ownerJournal(failedFacts, refund, refundResult)))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(409));
        var stale = envelope(f, refund, UUID.randomUUID().toString(), PAYMENT, capture.attempt(), paymentId,
                "UNKNOWN", 0);
        var staleFacts = refundFacts(f, refund, capture.attempt(), paymentId, "UNKNOWN", 0);
        assertThat(evidence.intake(PAYMENT, evidenceKey(stale), wire(stale),
                ownerJournal(staleFacts, refund, refundResult)).disposition()).isEqualTo(Disposition.STALE);

        var mismatchBody = envelope(f, refund, UUID.randomUUID().toString(), PAYMENT, capture.attempt(), paymentId,
                "IN_PROGRESS", 3);
        var mismatches = java.util.List.of(
                new Facts(PAYMENT, f.orderId(), refund.id(), "REFUND", refund.commandId(), UUID.randomUUID(), paymentId,
                        "IN_PROGRESS", null, new BigDecimal("100.00"), "VND", BigInteger.valueOf(3), refund.hash()),
                new Facts(PAYMENT, f.orderId(), refund.id(), "REFUND", refund.commandId(), capture.attempt(), "PAY-OTHER",
                        "IN_PROGRESS", null, new BigDecimal("100.00"), "VND", BigInteger.valueOf(3), refund.hash()),
                new Facts(PAYMENT, f.orderId(), refund.id(), "REFUND", refund.commandId(), capture.attempt(), paymentId,
                        "IN_PROGRESS", null, new BigDecimal("99.00"), "VND", BigInteger.valueOf(3), refund.hash()),
                new Facts(PAYMENT, f.orderId(), refund.id(), "REFUND", refund.commandId(), capture.attempt(), paymentId,
                        "IN_PROGRESS", null, new BigDecimal("100.00"), "USD", BigInteger.valueOf(3), refund.hash()),
                new Facts(PAYMENT, f.orderId(), refund.id(), "REFUND", refund.commandId(), capture.attempt(), paymentId,
                        "IN_PROGRESS", null, new BigDecimal("100.00"), "VND", BigInteger.valueOf(4), refund.hash()),
                new Facts(PAYMENT, f.orderId(), refund.id(), "REFUND", refund.commandId(), capture.attempt(), paymentId,
                        "IN_PROGRESS", null, new BigDecimal("100.00"), "VND", BigInteger.valueOf(3), "f".repeat(64)),
                new Facts(INVENTORY, f.orderId(), refund.id(), "REFUND", refund.commandId(), capture.attempt(), paymentId,
                        "IN_PROGRESS", null, new BigDecimal("100.00"), "VND", BigInteger.valueOf(3), refund.hash()));
        for (var mismatch : mismatches) {
            assertThatThrownBy(() -> evidence.intake(PAYMENT, evidenceKey(mismatchBody), wire(mismatchBody),
                    ownerJournal(mismatch, refund, refundResult)))
                    .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(400));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE intent_id=?",
                Integer.class, refund.id())).isOne();
        assertThat(refundAuthoritySnapshot(f, refund)).isEqualTo(authority)
                .containsEntry("claim_token", current.token()).containsEntry("generation", 9L);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"duplicate", "same-target", "same-invocation", "stale"})
    void concurrentHttpsGateDecisionsRemainImmutable(String scenario) throws Exception {
        var f = order();
        var capture = capture(f, true);
        var intent = capture.intent();
        send(step(intent), f.claim());
        var first = invocation(f, intent, f.claim(), "target-a", PAYMENT, capture.attempt());
        if ("stale".equals(scenario)) takeover(f);
        var second = switch (scenario) {
            case "same-target" -> invocation(f, intent, f.claim(), "target-a", PAYMENT, capture.attempt());
            case "same-invocation" -> new Invocation(first.invocationId(), first.orderId(), first.intentId(),
                    first.operation(), first.commandId(), "target-b", first.attemptId(), first.payloadHash(),
                    first.claimToken(), first.generation(), PAYMENT);
            default -> first;
        };
        var before = nonGateState(f);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var calls = new TransactionTemplate(transactions).execute(status -> {
                jdbc.queryForList("SELECT order_id FROM orders WHERE order_id=? FOR UPDATE", f.orderId());
                var pending = java.util.List.of(
                        pool.submit(() -> post(first, PAYMENT_TOKEN, key(first), wire(first))),
                        pool.submit(() -> post(second, PAYMENT_TOKEN, key(second), wire(second))));
                // Observe both backend sessions waiting for this row (directly or behind the first waiter).
                org.awaitility.Awaitility.await().pollInSameThread().pollInterval(Duration.ofMillis(20))
                        .atMost(Duration.ofSeconds(2)).until(() -> {
                            jdbc.execute("SELECT pg_stat_clear_snapshot()");
                            return jdbc.queryForObject("""
                                    WITH RECURSIVE blocked(pid) AS (
                                        SELECT pg_backend_pid()
                                        UNION
                                        SELECT a.pid FROM pg_stat_activity a JOIN blocked b
                                          ON b.pid=ANY(pg_blocking_pids(a.pid))
                                         WHERE a.datname=current_database() AND a.wait_event_type='Lock'
                                           AND a.query ILIKE '%FROM orders WHERE order_id=%FOR UPDATE%'
                                    )
                                    SELECT count(*) FROM blocked WHERE pid<>pg_backend_pid()
                                    """, Integer.class) == 2;
                        });
                return pending;
            });
            var left = calls.get(0).get(5, TimeUnit.SECONDS);
            var right = calls.get(1).get(5, TimeUnit.SECONDS);
            boolean leftWon = left.statusCode() == 200;
            var winner = leftWon ? first : second;
            var accepted = leftWon ? left : right;
            var other = leftWon ? right : left;
            expect(accepted, 200, "stale".equals(scenario) ? "DENIED" : "ACCEPTED");
            if (first.equals(second)) {
                assertThat(other.statusCode()).isEqualTo(200);
                assertThat(other.body().equals(accepted.body())).as("Identical concurrent replay").isTrue();
            } else {
                assertError(other, 409, "IDEMPOTENCY_KEY_CONFLICT");
                if ("same-target".equals(scenario)) {
                    assertThat(get((leftWon ? second : first).invocationId(), PAYMENT_TOKEN).statusCode()).isEqualTo(404);
                }
            }
            if ("stale".equals(scenario)) {
                assertThat(json.readTree(accepted.body()).path("reasonCode").asText()).isEqualTo("STALE_GENERATION");
            }
            assertThat(get(winner.invocationId(), PAYMENT_TOKEN).body().equals(accepted.body()))
                    .as("GET returns winning decision").isTrue();
            assertThat(post(winner, PAYMENT_TOKEN, key(winner), wire(winner)).body().equals(accepted.body()))
                    .as("POST retains winning decision").isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM gate_invocations WHERE intent_id=?",
                    Integer.class, intent.id())).isOne();
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM gate_invocations WHERE intent_id=? AND invocation_id=?
                        AND target_transaction_id=? AND decision_id::text=?
                    """, Integer.class, intent.id(), winner.invocationId(), winner.targetTransactionId(),
                    json.readTree(accepted.body()).path("decisionId").asText())).isOne();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_audit WHERE order_id=? AND action='GATE_DECISION'",
                    Integer.class, f.orderId())).isOne();
            assertThat(before.equals(nonGateState(f))).as("No authority, evidence or business mutation").isTrue();
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).as("Gate callers stopped").isTrue();
        }
    }

    private Map<String, Object> nonGateState(Fixture f) {
        var state = new HashMap<>(deliveryAuthority(f));
        state.remove("gate_decisions");
        state.put("evidence", jdbc.queryForObject("""
                SELECT jsonb_agg(to_jsonb(e) ORDER BY e.evidence_id)::text FROM verified_evidence e WHERE order_id=?
                """, String.class, f.orderId()));
        state.put("saga_obligations", jdbc.queryForObject("""
                SELECT jsonb_agg(to_jsonb(b) ORDER BY to_jsonb(b))::text
                FROM saga_obligations b JOIN sagas s USING(saga_id) WHERE s.order_id=?
                """, String.class, f.orderId()));
        return state;
    }

    @Test
    void authenticatedHttpsCommitsCaptureAndCommitAndScopesImmutableReplay() throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        var first = invocation(f, capture.intent(), f.claim(), "https-capture-1", PAYMENT, capture.attempt());

        var accepted = post(first, PAYMENT_TOKEN, key(first), wire(first));
        expect(accepted, 200, "ACCEPTED");
        var snapshot = json.readTree(accepted.body());
        assertThat(snapshot.path("invocationId").textValue()).isEqualTo(first.invocationId().toString());
        String decisionId = snapshot.path("decisionId").textValue();
        assertThat(UUID.fromString(decisionId).toString()).isEqualTo(decisionId);
        assertThat(jdbc.queryForObject("SELECT decision_id FROM gate_invocations WHERE invocation_id=?",
                UUID.class, first.invocationId()).toString()).isEqualTo(decisionId);
        assertThat(post(first, PAYMENT_TOKEN, key(first), wire(first)).body()).isEqualTo(accepted.body());
        assertThat(get(first.invocationId(), PAYMENT_TOKEN).body()).isEqualTo(accepted.body());
        assertThat(get(first.invocationId(), INVENTORY_TOKEN).statusCode()).isEqualTo(404);
        assertThat(jdbc.queryForObject("SELECT decision FROM gate_invocations WHERE invocation_id=?",
                String.class, first.invocationId())).isEqualTo("ACCEPTED");

        var next = invocation(f, capture.intent(), f.claim(), "https-capture-2", PAYMENT, capture.attempt());
        var nextResponse = post(next, PAYMENT_TOKEN, key(next), wire(next));
        expect(nextResponse, 200, "ACCEPTED");
        assertThat(json.readTree(nextResponse.body()).path("decisionId").textValue()).isNotEqualTo(decisionId);
        var reused = wire(next).put("invocationId", first.invocationId().toString());
        assertError(post(next, PAYMENT_TOKEN, key(next), reused), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gate_invocations WHERE intent_id=?",
                Integer.class, capture.intent().id())).isEqualTo(2);
        assertThat(json.readTree(get(first.invocationId(), PAYMENT_TOKEN).body())).isEqualTo(snapshot);

        var wrongDestination = new Invocation(UUID.randomUUID(), first.orderId(), first.intentId(), first.operation(),
                first.commandId(), "https-wrong-destination", first.attemptId(), first.payloadHash(),
                first.claimToken(), first.generation(), INVENTORY);
        assertError(post(wrongDestination, INVENTORY_TOKEN, key(wrongDestination), wire(wrongDestination)), 403,
                "FORBIDDEN");
        var wrongOperation = new Invocation(UUID.randomUUID(), first.orderId(), first.intentId(), "COMMIT",
                first.commandId(), "https-wrong-operation", null, first.payloadHash(),
                first.claimToken(), first.generation(), PAYMENT);
        assertError(post(wrongOperation, PAYMENT_TOKEN, key(wrongOperation), wire(wrongOperation)), 404,
                "INTENT_OR_RESOURCE_NOT_FOUND");

        UUID receiptId = UUID.randomUUID();
        var evidenceBody = envelope(f, capture.intent(), receiptId.toString(), PAYMENT, capture.attempt(), null,
                "SUCCEEDED", 10);
        assertThat(intake(evidenceBody, capture.intent(), captureResult("POSTED", false)
                .put("paymentId", "PAY-" + receiptId)).disposition())
                .isEqualTo(Disposition.ACCEPTED);
        assertThat(persistence.applyCaptureEvidence(f.orderId(), f.claim().token(), f.claim().generation(), storedEvidenceId(PAYMENT, receiptId.toString())))
                .isTrue();
        var commit = canonicalIntent(f, "COMMIT", Map.of("reservationId", f.reservation(), "commitId", "https-commit"));
        assertThat(persistence.insertIntent(f.orderId(), f.claim().token(), f.claim().generation(), commit)).isTrue();
        send(step(commit), f.claim());
        var commitGate = invocation(f, commit, f.claim(), "https-commit-1", INVENTORY, null);
        assertError(post(commitGate, INVENTORY_TOKEN, key(commitGate),
                wire(commitGate).put("attemptId", capture.attempt().toString())), 400, "VALIDATION_ERROR");
        expect(post(commitGate, INVENTORY_TOKEN, key(commitGate), wire(commitGate)), 200, "ACCEPTED");
    }

    @Test
    void invalidHttpsRequestsNeverCreateDecisionOrChangeAuthority() throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        var request = invocation(f, capture.intent(), f.claim(), "https-invalid", PAYMENT, capture.attempt());
        var before = authoritySnapshot(f, capture);

        assertError(post(request, PAYMENT_TOKEN, null, wire(request)), 400, "VALIDATION_ERROR");
        assertError(post(request, PAYMENT_TOKEN, "bad key", wire(request)), 400, "VALIDATION_ERROR");
        assertError(postWithDuplicateKey(request, wire(request)), 400, "VALIDATION_ERROR");
        assertError(post(request, PAYMENT_TOKEN, key(request), "{"), 400, "VALIDATION_ERROR");
        var mismatch = wire(request).put("commandId", UUID.randomUUID().toString());
        assertError(post(request, PAYMENT_TOKEN, key(request), mismatch), 400, "HEADER_BODY_MISMATCH");
        for (String malformed : java.util.List.of("A".repeat(64), "a".repeat(63), "g".repeat(64))) {
            assertError(post(request, PAYMENT_TOKEN, key(request), wire(request).put("payloadHash", malformed)),
                    400, "INVALID_PAYLOAD_HASH");
        }
        assertError(post(request, PAYMENT_TOKEN, key(request), wire(request).put("payloadHash", "b".repeat(64))),
                400, "INVALID_PAYLOAD_HASH");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gate_invocations WHERE intent_id=?",
                Integer.class, capture.intent().id())).isZero();
        assertThat(authoritySnapshot(f, capture)).isEqualTo(before);
    }

    @Test
    void gateValidatesTechnicalUuidFormatBeforeIdentityLookup() throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        var request = new Invocation(UUID.fromString("abcdef01-2345-0000-0000-123456789abc"),
                f.orderId(), capture.intent().id(), "CAPTURE", capture.intent().commandId(), "uuid-format",
                capture.attempt(), capture.intent().hash(), f.claim().token(), f.claim().generation(), PAYMENT);
        var before = authoritySnapshot(f, capture);

        for (String malformed : malformedUuidStrings()) {
            for (String field : java.util.List.of("invocationId", "intentId", "claimToken", "attemptId")) {
                assertError(post(request, PAYMENT_TOKEN, key(request), wire(request).put(field, malformed)),
                        400, "VALIDATION_ERROR");
            }
            if (!malformed.startsWith(" ")) {
                assertError(postWithCommandHeader(PAYMENT_TOKEN, key(request),
                        wire(request).put("commandId", malformed), malformed), 400, "VALIDATION_ERROR");
            }
            assertError(get(malformed.replace(" ", "%20"), PAYMENT_TOKEN), 400, "VALIDATION_ERROR");
        }
        for (String field : java.util.List.of("invocationId", "intentId", "claimToken", "attemptId")) {
            assertError(post(request, PAYMENT_TOKEN, key(request), wire(request).put(field, 1)),
                    400, "VALIDATION_ERROR");
        }
        assertError(post(request, PAYMENT_TOKEN, key(request), wire(request).put("commandId", 1)),
                400, "HEADER_BODY_MISMATCH");
        assertError(post(request, PAYMENT_TOKEN, key(request), wire(request).putNull("attemptId")),
                400, "VALIDATION_ERROR");
        assertError(get(request.invocationId(), PAYMENT_TOKEN), 404, "INTENT_OR_RESOURCE_NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gate_invocations WHERE intent_id=?",
                Integer.class, capture.intent().id())).isZero();
        assertThat(authoritySnapshot(f, capture)).isEqualTo(before);

        var accepted = post(request, PAYMENT_TOKEN, key(request), wire(request));
        expect(accepted, 200, "ACCEPTED");
        assertThat(json.readTree(accepted.body()).path("invocationId").textValue())
                .isEqualTo(request.invocationId().toString());
        assertThat(get(request.invocationId(), PAYMENT_TOKEN).body()).isEqualTo(accepted.body());
    }

    @Test
    void evidenceRejectsMalformedTechnicalIdsWithoutConsultingOwnerJournal() throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        var candidate = envelope(f, capture.intent(), "non-uuid-evidence", PAYMENT, capture.attempt(), null,
                "SUCCEEDED", 10);
        var before = authoritySnapshot(f, capture);
        var countBefore = jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE order_id=?",
                Integer.class, f.orderId());

        for (String field : java.util.List.of("intentId", "commandId", "attemptId")) {
            for (String malformed : malformedUuidStrings()) {
                assertInvalidEvidenceUuid(candidate.deepCopy().put(field, malformed));
            }
            assertInvalidEvidenceUuid(candidate.deepCopy().put(field, 1));
            assertInvalidEvidenceUuid(candidate.deepCopy().putNull(field));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE order_id=?",
                Integer.class, f.orderId())).isEqualTo(countBefore);
        assertThat(evidence.query(PAYMENT, "non-uuid-evidence")).isEmpty();
        assertThat(authoritySnapshot(f, capture)).isEqualTo(before);
    }

    private void assertInvalidEvidenceUuid(ObjectNode malformed) throws Exception {
        byte[] rehashed = wire(malformed);
        assertThatThrownBy(() -> evidence.intake(PAYMENT, evidenceKey(malformed), rehashed, facts -> {
            throw new AssertionError("Malformed identity must be rejected before consulting owner journal");
        })).isInstanceOfSatisfying(OrderException.class, error -> {
            assertThat(error.status()).isEqualTo(400);
            assertThat(error.code()).isEqualTo("VALIDATION_ERROR");
        });
    }

    private static java.util.List<String> malformedUuidStrings() {
        return java.util.List.of("ABCDEF01-2345-0000-0000-123456789ABC", "1-1-1-1-1",
                " abcdef01-2345-0000-0000-123456789abc", "not-a-uuid");
    }

    @Test
    void httpsDenialsAndLockFailureFailClosedWithoutMutatingAuthority() throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        var current = takeover(f);
        var stale = invocation(f, capture.intent(), f.claim(), "https-stale", PAYMENT, capture.attempt());
        expect(post(stale, PAYMENT_TOKEN, key(stale), wire(stale)), 200, "DENIED");
        assertThat(json.readTree(get(stale.invocationId(), PAYMENT_TOKEN).body()).path("reasonCode").asText())
                .isEqualTo("STALE_GENERATION");

        scheduleRetry(step(capture.intent()), current);
        send(step(capture.intent()), current);
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
        var expired = invocation(f, capture.intent(), current, "https-expired", PAYMENT, capture.attempt());
        expect(post(expired, PAYMENT_TOKEN, key(expired), wire(expired)), 200, "DENIED");

        var beforeFailure = authoritySnapshot(f, capture);
        var lockFailure = invocation(f, capture.intent(), current, "https-lock-failure", PAYMENT, capture.attempt());
        var pool = Executors.newSingleThreadExecutor();
        try {
            HttpResponse<String> response = new TransactionTemplate(transactions).execute(status -> {
                jdbc.queryForList("SELECT order_id FROM orders WHERE order_id=? FOR UPDATE", f.orderId());
                var pending = pool.submit(() -> post(lockFailure, PAYMENT_TOKEN, key(lockFailure), wire(lockFailure)));
                jdbc.execute("SELECT pg_sleep(3.2)");
                try { return pending.get(5, TimeUnit.SECONDS); }
                catch (Exception error) { throw new IllegalStateException(error); }
            });
            assertThat(response.statusCode()).isIn(500, 503);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM gate_invocations WHERE invocation_id=?",
                Integer.class, lockFailure.invocationId())).isZero();
        assertThat(authoritySnapshot(f, capture)).isEqualTo(beforeFailure);
    }

    @Test
    void evidenceIntakeComparesNumericVersionsAndLeavesSagaAuthorityUntouched() throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        var current = takeover(f);
        var progress = envelope(f, capture.intent(), "progress-2", PAYMENT, capture.attempt(), null, "IN_PROGRESS", 2);
        var success = envelope(f, capture.intent(), "success-10", PAYMENT, capture.attempt(), null, "SUCCEEDED", 10);
        assertThat(intake(progress, capture.intent(), captureResult(null, false)).disposition()).isEqualTo(Disposition.ACCEPTED);
        var accepted = intake(success, capture.intent(), captureResult("POSTED", false));
        assertThat(accepted.disposition()).isEqualTo(Disposition.ACCEPTED);
        var repeated = evidence.intake(PAYMENT, evidenceKey(success), wire(success), expected -> Optional.empty());
        assertThat(repeated.disposition()).isEqualTo(Disposition.DUPLICATE);
        assertThat(repeated.receivedAt()).isEqualTo(accepted.receivedAt());
        assertThat(evidence.query(PAYMENT, "success-10").orElseThrow().envelope())
                .isEqualTo(json.readTree(wire(success)));
        assertThat(evidence.query(INVENTORY, "success-10")).isEmpty();

        var older = envelope(f, capture.intent(), "unknown-9", PAYMENT, capture.attempt(), null, "UNKNOWN", 9);
        var laterUnknown = envelope(f, capture.intent(), "unknown-11", PAYMENT, capture.attempt(), null, "UNKNOWN", 11);
        assertThat(intake(older, capture.intent(), captureResult(null, false)).disposition()).isEqualTo(Disposition.STALE);
        assertThat(intake(laterUnknown, capture.intent(), captureResult(null, false)).disposition()).isEqualTo(Disposition.STALE);
        assertThat(evidence.query(PAYMENT, "unknown-9")).isEmpty();
        var sameVersion = envelope(f, capture.intent(), "conflict-10", PAYMENT, capture.attempt(), null, "FAILED", 10);
        assertThatThrownBy(() -> intake(sameVersion, capture.intent(), captureResult("NO_DEBIT", true)))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(409));

        assertThat(jdbc.queryForMap("SELECT branch,generation,claim_token FROM sagas WHERE order_id=?", f.orderId()))
                .containsEntry("branch", "SUCCESS").containsEntry("generation", 8L)
                .containsEntry("claim_token", current.token());
        assertThat(persistence.findCurrentAttempt(f.orderId()).orElseThrow().attemptId()).isEqualTo(capture.attempt());
        assertThat(persistence.findCurrentAttempt(f.orderId()).orElseThrow().status()).isEqualTo("NOT_STARTED");
        assertThat(jdbc.queryForObject("SELECT dispatch_generation FROM saga_intents WHERE intent_id=?",
                Long.class, capture.intent().id())).isEqualTo(7L);
    }

    @Test
    void rejectsMissingJournalForgedProofInvalidWireAndUnmatchedIdentity() throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        var success = envelope(f, capture.intent(), "proof", PAYMENT, capture.attempt(), "PAY-FIXTURE", "SUCCEEDED", 10);
        assertThatThrownBy(() -> evidence.intake(PAYMENT, evidenceKey(success), wire(success), expected -> Optional.empty()))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(503));
        assertThatThrownBy(() -> intake(success, capture.intent(), captureResult("NO_DEBIT", false)))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(400));
        var wrongResource = success.deepCopy().put("resourceId", "PAY-OTHER");
        assertThatThrownBy(() -> intake(wrongResource, capture.intent(), captureResult("POSTED", false)))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(404));
        var wrongVersion = success.deepCopy().put("resourceVersion", "10");
        assertThatThrownBy(() -> intake(wrongVersion, capture.intent(), captureResult("POSTED", false)))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(400));
        var wrongAmount = success.deepCopy().put("amount", "99.00");
        assertThatThrownBy(() -> intake(wrongAmount, capture.intent(), captureResult("POSTED", false)))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(400));
        var wrongCommand = success.deepCopy().put("commandId", UUID.randomUUID().toString());
        assertThatThrownBy(() -> intake(wrongCommand, capture.intent(), captureResult("POSTED", false)))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(404));
        var wrongIntentHash = success.deepCopy().put("commandPayloadHash", "c".repeat(64));
        assertThatThrownBy(() -> intake(wrongIntentHash, capture.intent(), captureResult("POSTED", false)))
                .isInstanceOfSatisfying(OrderException.class, error ->
                        assertThat(error.code()).isEqualTo("INVALID_PAYLOAD_HASH"));
        byte[] tampered = new String(wire(success), StandardCharsets.UTF_8)
                .replace("SUCCEEDED", "FAILED").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> evidence.intake(PAYMENT, evidenceKey(success), tampered, expected -> Optional.empty()))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.code()).isEqualTo("INVALID_PAYLOAD_HASH"));
        assertThatThrownBy(() -> evidence.intake(INVENTORY, evidenceKey(success), wire(success), expected -> Optional.empty()))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(403));
        assertThat(evidence.query(PAYMENT, "proof")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"UNKNOWN,SUCCEEDED,POSTED,false", "IN_PROGRESS,FAILED,NO_DEBIT,true"})
    void retainsLateAuthoritativeFinalAfterNewerObservation(String observation, String result, String debit,
            boolean retryable) throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        var current = takeover(f);
        var newer = envelope(f, capture.intent(), "newer-" + f.orderId(), PAYMENT, capture.attempt(), null, observation, 11);
        String paymentId = "PAY-" + f.orderId();
        var finalId = UUID.randomUUID();
        var older = envelope(f, capture.intent(), finalId.toString(), PAYMENT, capture.attempt(), null, result, 10);
        assertThat(intake(newer, capture.intent(), captureResult(null, false).put("paymentId", paymentId)).disposition()).isEqualTo(Disposition.ACCEPTED);
        assertThat(intake(older, capture.intent(), captureResult(debit, retryable).put("paymentId", paymentId)).disposition()).isEqualTo(Disposition.ACCEPTED);
        assertThat(evidence.query(PAYMENT, finalId.toString()).orElseThrow().envelope().path("status").asText())
                .isEqualTo(result);
        assertThat(evidence.query(PAYMENT, newer.path("evidenceId").asText()).orElseThrow().envelope().path("status").asText())
                .isEqualTo(observation);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM saga_audit WHERE order_id=? AND action='EVIDENCE_OUT_OF_SEQUENCE'
                  AND new_state->>'evidenceId'=? AND new_state->>'version'='10'
                """, Integer.class, f.orderId(), finalId.toString())).isOne();
        var contradictory = envelope(f, capture.intent(), "conflict-" + f.orderId(), PAYMENT, capture.attempt(), null,
                "SUCCEEDED".equals(result) ? "FAILED" : "SUCCEEDED", 12);
        assertThatThrownBy(() -> intake(contradictory, capture.intent(),
                captureResult("SUCCEEDED".equals(result) ? "NO_DEBIT" : "POSTED", false).put("paymentId", paymentId)))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(409));
        assertUnchangedIntakeAuthority(f, capture, current, 7L, "NOT_STARTED");
        assertThat(persistence.applyCaptureEvidence(f.orderId(), current.token(), current.generation(), storedEvidenceId(PAYMENT, finalId.toString()))).isTrue();
        assertThat(persistence.findCurrentAttempt(f.orderId()).orElseThrow().status()).isEqualTo(result);
    }

    @Test
    void retainsOlderGenerationEffectFoundWithoutClosingCapture() throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        var current = takeover(f);
        scheduleRetry(step(capture.intent()), current);
        send(step(capture.intent()), current);
        jdbc.update("UPDATE payment_attempts SET status='UNKNOWN' WHERE attempt_id=?", capture.attempt());
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
        String key = "closure:payment-service:CAPTURE:" + capture.intent().commandId() + ":" + capture.attempt() + ":v1";
        var observation = envelope(f, capture.intent(), "unknown-" + f.orderId(), PAYMENT, capture.attempt(),
                null, "UNKNOWN", 11);
        assertThat(intake(observation, capture.intent(), captureResult(null, false)).disposition())
                .isEqualTo(Disposition.ACCEPTED);
        String id = "found-" + f.orderId();
        var found = envelope(f, capture.intent(), id, PAYMENT, capture.attempt(), null, "EFFECT_FOUND", 10);
        var oldJournal = new ClosureJournal("closure-found", key, 7, Instant.now(), "PAY-FIXTURE");
        assertThat(evidence.intake(PAYMENT, evidenceKey(found), wire(found), facts ->
                Optional.of(new JournalSnapshot(facts, capture.intent().key(), null, oldJournal, null))).disposition())
                .isEqualTo(Disposition.ACCEPTED);
        assertThat(evidence.query(PAYMENT, id).orElseThrow().envelope().path("status").asText()).isEqualTo("EFFECT_FOUND");
        assertThat(jdbc.queryForMap("""
                SELECT closure_generation,closure_effect_id FROM verified_evidence
                WHERE order_id=? AND status='EFFECT_FOUND'
                """, f.orderId())).containsEntry("closure_generation", 7L).containsEntry("closure_effect_id", "PAY-FIXTURE");
        assertThat(machine.claimExpired(f.orderId(), current.token(), current.generation())).isNull();
        assertUnchangedIntakeAuthority(f, capture, current, 8L, "UNKNOWN");
        var noEffect = envelope(f, capture.intent(), "contradicts-found-" + f.orderId(), PAYMENT, capture.attempt(),
                null, "NO_EFFECT", 12);
        var currentJournal = new ClosureJournal("closure-conflict", key, 8, Instant.now(), null);
        assertThatThrownBy(() -> evidence.intake(PAYMENT, evidenceKey(noEffect), wire(noEffect), facts ->
                Optional.of(new JournalSnapshot(facts, capture.intent().key(), null, currentJournal, tombstone(capture, 8)))))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(409));
        assertThat(machine.claimExpired(f.orderId(), current.token(), current.generation())).isNull();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void completesLateRefundThroughHttpsGateAndIndependentOwnerJournal(boolean automatic) throws Exception {
        var f = order();
        var capture = capture(f, true);
        var cancel = intent(f, f.claim(), "CANCEL", Map.of());
        assertThat(persistence.recordVerifiedEvidence(f.orderId(), new Evidence(UUID.randomUUID(), cancel.id(),
                cancel.commandId(), null, f.orderId(), INVENTORY, "CANCEL", f.orderId(), "1",
                "CANCELLATION_RECORDED", "{\"reservationStatus\":\"RELEASED\"}", cancel.hash(), "d".repeat(64),
                "canonical-v1", null, null, null, Instant.now()))).isTrue();
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
        var expiry = machine.claimExpired(f.orderId(), f.claim().token(), f.claim().generation());
        assertThat(expiry).isNotNull();
        assertThat(machine.expire(f.orderId(), expiry.token(), expiry.generation()))
                .isEqualTo(OrderStateMachine.Transition.APPLIED);
        var terminalOrder = jdbc.queryForMap("SELECT * FROM orders WHERE order_id=?", f.orderId());
        assertThat(terminalOrder).containsEntry("status", "EXPIRED");
        var outbox = jdbc.queryForList("SELECT * FROM outbox_events WHERE aggregate_id=?", f.orderId());
        assertThat(outbox).singleElement().satisfies(row -> assertThat(row).containsEntry("event_type", "OrderExpired"));

        // Seed verified owner evidence at the established late-Capture fixture boundary.
        String paymentId = "PAY-" + f.orderId();
        UUID captureEvidenceId = UUID.randomUUID();
        var captureJournal = captureResult("POSTED", false).put("paymentId", paymentId);
        assertThat(persistence.recordVerifiedEvidence(f.orderId(), new Evidence(captureEvidenceId,
                capture.intent().id(), capture.intent().commandId(), capture.attempt(), paymentId, PAYMENT, "CAPTURE",
                capture.attempt().toString(), "10", "SUCCEEDED", captureJournal.toString(), capture.intent().hash(),
                digest(json.writeValueAsBytes(captureJournal)), "canonical-v1", null, new BigDecimal("100.00"), "VND",
                Instant.now()))).isTrue();
        var lateProbe=new com.example.orderworkflow.order.repository.RefundProbe(beans,f.orderId());
        if (automatic) lateProbe.admit(null);
        else assertThat(machine.reopenLateCapture(f.orderId(), captureEvidenceId)).isTrue();
        assertThat(machine.reopenLateCapture(f.orderId(), captureEvidenceId)).isFalse();
        var refund = jdbc.queryForObject("""
                SELECT i.* FROM saga_intents i JOIN sagas s USING(saga_id)
                WHERE s.order_id=? AND i.operation='REFUND'
                """, (rs, row) -> new Intent(rs.getObject("intent_id", UUID.class), rs.getString("operation"),
                rs.getObject("command_id", UUID.class), rs.getString("idempotency_key"),
                rs.getString("request_payload"), rs.getString("payload_hash"), rs.getString("hash_schema_version")),
                f.orderId());
        String refundKey = "payment:refund:" + f.orderId() + ":" + paymentId + ":v1";
        var canonical = new TreeMap<>(Map.of("commandId", refund.commandId().toString(),
                "intentId", refund.id().toString(), "operation", "REFUND", "orderId", f.orderId(),
                "paymentId", paymentId, "reason", "LATE_CAPTURE"));
        assertThat(refund.key()).isEqualTo(refundKey);
        assertThat(refund.hash()).isEqualTo(digest(json.writeValueAsBytes(canonical)));
        assertThat(jdbc.queryForObject("SELECT payment_attempt_id FROM saga_intents WHERE intent_id=?",
                UUID.class, refund.id())).isEqualTo(capture.attempt());
        var claim = persistence.initialClaim(f.orderId(), Duration.ofSeconds(30)).orElseThrow();
        if (automatic) {
            lateProbe.admit(claim);
            lateProbe.send();
        } else send(step(refund), claim);
        var invocation = invocation(f, refund, claim, "late-refund-tx", PAYMENT, capture.attempt());
        var response = post(invocation, PAYMENT_TOKEN, key(invocation), wire(invocation));
        expect(response, 200, "ACCEPTED");
        assertThat(jdbc.queryForMap("""
                SELECT intent_id,target_transaction_id,generation,destination_service FROM gate_invocations
                WHERE invocation_id=?
                """, invocation.invocationId())).containsEntry("intent_id", refund.id())
                .containsEntry("target_transaction_id", invocation.targetTransactionId())
                .containsEntry("generation", claim.generation()).containsEntry("destination_service", PAYMENT);

        UUID refundEvidenceId = UUID.randomUUID();
        String refundId = "REF-" + UUID.randomUUID();
        var journal = ownerJournal(refundFacts(f, refund, capture.attempt(), paymentId, "SUCCEEDED", 1), refund,
                json.createObjectNode().put("paymentId", paymentId).put("refundId", refundId));
        var body = envelope(f, refund, refundEvidenceId.toString(), PAYMENT, capture.attempt(), paymentId, "SUCCEEDED", 1);
        var authority = refundAuthoritySnapshot(f, refund);
        assertThat(authority).containsEntry("branch", "LATE_REFUND").containsEntry("forward_dispatch_open", false)
                .containsEntry("current_attempt_id", capture.attempt()).containsEntry("successful_attempt_id", capture.attempt());
        assertThat(evidence.intake(PAYMENT, evidenceKey(body), wire(body), journal).disposition())
                .isEqualTo(Disposition.ACCEPTED);
        assertThat(refundAuthoritySnapshot(f, refund)).isEqualTo(authority);
        assertThat(persistence.findOpenObligations(f.orderId())).singleElement().satisfies(obligation -> {
            assertThat(obligation.type()).isEqualTo("PAYMENT_REFUND");
            if (!automatic) assertThat(persistence.closeObligation(f.orderId(), claim.token(), claim.generation(), obligation.id(),
                    storedEvidenceId(PAYMENT, refundEvidenceId.toString()))).isTrue();
        });
        if (automatic) lateProbe.admit(claim);
        else assertThat(machine.completeLateRefund(f.orderId(), claim.token(), claim.generation())).isTrue();
        assertThat(persistence.findOpenObligations(f.orderId())).isEmpty();
        assertThat(jdbc.queryForMap("SELECT status,completed_at FROM sagas WHERE order_id=?", f.orderId()))
                .containsEntry("status", "COMPLETED").hasEntrySatisfying("completed_at",
                        completedAt -> assertThat(completedAt).isNotNull());
        assertThat(jdbc.queryForList("SELECT attempt_id FROM payment_attempts WHERE obligation_id=?",
                UUID.class, capture.obligation())).containsExactly(capture.attempt());
        assertThat(jdbc.queryForMap("SELECT idempotency_key,payload_hash FROM saga_intents WHERE intent_id=?", refund.id()))
                .containsEntry("idempotency_key", refundKey).containsEntry("payload_hash", refund.hash());
        assertThat(jdbc.queryForMap("SELECT * FROM orders WHERE order_id=?", f.orderId())).isEqualTo(terminalOrder);
        assertThat(jdbc.queryForList("SELECT * FROM outbox_events WHERE aggregate_id=?", f.orderId())).isEqualTo(outbox);
    }

    @Test
    void evidenceHttpScopesSameWireIdToSourceAndReplaysWithoutOwner() throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        var inventory = order();
        var reserve = canonicalIntent(inventory, "RESERVE", Map.of("reservationId", inventory.reservation()));
        assertThat(persistence.insertIntent(inventory.orderId(), inventory.claim().token(),
                inventory.claim().generation(), reserve)).isTrue();
        send(step(reserve), inventory.claim());
        String id = "shared-" + UUID.randomUUID();

        var paymentEnvelope = envelope(f, capture.intent(), id, PAYMENT, capture.attempt(), null, "SUCCEEDED", 1);
        var paymentProof = proof(f, capture.intent(), id, PAYMENT, capture.attempt(), null, "SUCCEEDED", 1,
                captureResult("POSTED", false));
        PROOFS.put(proofPath(capture.intent(), 1), new ProofReply(200, paymentProof, "payment", 0));
        var authority = authoritySnapshot(f, capture);
        var accepted = postEvidence(paymentEnvelope, PAYMENT_TOKEN);
        assertThat(accepted.statusCode()).isEqualTo(202);
        assertThat(json.readTree(accepted.body()).path("disposition").asText()).isEqualTo("ACCEPTED");
        assertThat(getEvidence(id, INVENTORY_TOKEN).statusCode()).isEqualTo(404);
        PROOFS.remove(proofPath(capture.intent(), 1));
        var duplicate = postEvidence(paymentEnvelope, PAYMENT_TOKEN);
        assertThat(duplicate.statusCode()).isEqualTo(202);
        assertThat(json.readTree(duplicate.body()).path("disposition").asText()).isEqualTo("DUPLICATE");
        assertThat(json.readTree(duplicate.body()).path("receivedAt"))
                .isEqualTo(json.readTree(accepted.body()).path("receivedAt"));
        assertError(postEvidence(paymentEnvelope.deepCopy().put("resourceVersion", 2), PAYMENT_TOKEN),
                409, "IDEMPOTENCY_KEY_CONFLICT");

        var reserveEnvelope = envelope(inventory, reserve, id, INVENTORY, null, inventory.reservation(), "RESERVED", 1);
        var reserveResult = json.createObjectNode().put("reservationId", inventory.reservation())
                .put("orderId", inventory.orderId()).put("status", "RESERVED")
                .put("reservedAt", "2026-12-05T06:00:00Z").putNull("reasonCode");
        PROOFS.put(proofPath(reserve, 1), new ProofReply(200, proof(inventory, reserve, id, INVENTORY, null,
                inventory.reservation(), "RESERVED", 1, reserveResult), "inventory", 0));
        assertThat(postEvidence(reserveEnvelope, INVENTORY_TOKEN).statusCode()).isEqualTo(202);
        assertThat(storedEvidenceId(PAYMENT, id)).isNotEqualTo(storedEvidenceId(INVENTORY, id));
        assertThat(json.readTree(getEvidence(id, PAYMENT_TOKEN).body()).path("evidence")).isEqualTo(json.readTree(wire(paymentEnvelope)));
        assertThat(json.readTree(getEvidence(id, INVENTORY_TOKEN).body()).path("evidence")).isEqualTo(json.readTree(wire(reserveEnvelope)));
        assertThat(authoritySnapshot(f, capture)).isEqualTo(authority);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"RESERVE", "CAPTURE", "COMMIT"})
    void deliveryHarnessRetriesAfterDiscardingCommittedReceipt(String operation) throws Exception {
        var f = order();
        String id = UUID.randomUUID().toString();
        Intent intent;
        UUID attempt = null;
        String resource = f.reservation();
        String status;
        ObjectNode result;
        switch (operation) {
            case "RESERVE" -> {
                intent = canonicalIntent(f, operation, Map.of("reservationId", resource));
                assertThat(persistence.insertIntent(f.orderId(), f.claim().token(), f.claim().generation(),
                        intent)).isTrue();
                status = "RESERVED";
                result = json.createObjectNode().put("reservationId", resource).put("orderId", f.orderId())
                        .put("status", status).put("reservedAt", "2026-12-05T06:00:00Z").putNull("reasonCode");
            }
            case "CAPTURE" -> {
                var capture = capture(f, true);
                intent = capture.intent();
                attempt = capture.attempt();
                resource = null;
                status = "SUCCEEDED";
                result = captureResult("POSTED", false);
            }
            case "COMMIT" -> {
                var capture = capture(f, true);
                send(step(capture.intent()), f.claim());
                String captured = UUID.randomUUID().toString();
                var successful = envelope(f, capture.intent(), captured, PAYMENT, capture.attempt(), null,
                        "SUCCEEDED", 1);
                var captureProof = captureResult("POSTED", false).put("paymentId", "PAY-" + captured);
                assertThat(intake(successful, capture.intent(), captureProof).disposition())
                        .isEqualTo(Disposition.ACCEPTED);
                assertThat(persistence.applyCaptureEvidence(f.orderId(), f.claim().token(), f.claim().generation(),
                        storedEvidenceId(PAYMENT, captured))).isTrue();
                String commit = "delivery-commit";
                intent = canonicalIntent(f, operation, Map.of("reservationId", resource, "commitId", commit));
                assertThat(persistence.insertIntent(f.orderId(), f.claim().token(), f.claim().generation(),
                        intent)).isTrue();
                status = "COMMITTED";
                result = json.createObjectNode().put("commitId", commit);
            }
            default -> throw new IllegalArgumentException(operation);
        }
        send(step(intent), f.claim());
        boolean payment = "CAPTURE".equals(operation);
        String source = payment ? PAYMENT : INVENTORY;
        String token = payment ? PAYMENT_TOKEN : INVENTORY_TOKEN;
        String path = proofPath(intent, 1);
        var bytes = proof(f, intent, id, source, attempt, resource, status, 1, result);
        var expected = json.readTree(wire(envelope(f, intent, id, source, attempt, resource, status, 1)));
        var request = EvidenceDeliveryFixture.request(json, bytes, uri(""), token, "evidence-fixture",
                Duration.ofSeconds(5));
        var lookups = new java.util.concurrent.atomic.AtomicInteger();
        DELIVERY_LOOKUPS.put(path, lookups);
        PROOFS.put(path, new ProofReply(200, bytes, payment ? "payment" : "inventory", 0));
        try {
            var authority = deliveryAuthority(f);
            assertThat(deliveryRows(source, id).isEmpty()).as("initial evidence").isTrue();

            // The observer checks HTTP status, but the simulated sender retains no receipt body.
            assertThat(HTTP.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(202);
            var committed = deliveryRows(source, id);
            assertThat(committed.size()).as("committed evidence count").isOne();
            assertThat(lookups.get()).isEqualTo(1);
            assertThat(authority.equals(deliveryAuthority(f))).as("authority after initial POST").isTrue();

            PROOFS.remove(path);
            var duplicate = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(duplicate.statusCode()).isEqualTo(202);
            var receipt = json.readTree(duplicate.body());
            assertThat(receipt.path("disposition").asText()).isEqualTo("DUPLICATE");
            assertThat(receipt.path("evidenceId").asText()).isEqualTo(id);
            assertThat(authority.equals(deliveryAuthority(f))).as("authority after duplicate POST").isTrue();
            var read = getEvidence(id, token);
            assertThat(read.statusCode()).isEqualTo(200);
            var queried = json.readTree(read.body());
            assertThat(expected.equals(queried.path("evidence"))).as("exact evidence envelope").isTrue();
            assertThat(Instant.parse(queried.path("receivedAt").asText())).isEqualTo(
                    ((java.sql.Timestamp) committed.get(0).get("received_at")).toInstant());
            assertThat(queried.path("receivedAt")).isEqualTo(receipt.path("receivedAt"));
            assertThat(committed.equals(deliveryRows(source, id))).as("immutable evidence rows").isTrue();
            assertThat(authority.equals(deliveryAuthority(f))).as("authority after same-source GET").isTrue();
            assertThat(lookups.get()).isEqualTo(1);
            System.out.printf("F02-A simulated owner %s: POST=2 [202 body discarded, DUPLICATE], "
                    + "GET=1, owner lookups=%d, committed rows=%d, authority unchanged%n",
                    operation, lookups.get(), committed.size());
        } finally {
            PROOFS.remove(path);
            DELIVERY_LOOKUPS.remove(path);
        }
    }

    @Test
    void deliveryHarnessKeepsOwnerCapacityIndependentAndReleasesFailedLookups() throws Exception {
        var f = order();
        var reserve = canonicalIntent(f, "RESERVE", Map.of("reservationId", f.reservation()));
        assertThat(persistence.insertIntent(f.orderId(), f.claim().token(), f.claim().generation(), reserve)).isTrue();
        send(step(reserve), f.claim());
        String id = UUID.randomUUID().toString();
        var result = json.createObjectNode().put("reservationId", f.reservation()).put("orderId", f.orderId())
                .put("status", "RESERVED").put("reservedAt", "2026-12-05T06:00:00Z").putNull("reasonCode");
        var bytes = proof(f, reserve, id, INVENTORY, null, f.reservation(), "RESERVED", 1, result);
        var request = EvidenceDeliveryFixture.request(json, bytes, uri(""), INVENTORY_TOKEN, "evidence-fixture",
                Duration.ofSeconds(5));
        var inventory = new Facts(INVENTORY, f.orderId(), reserve.id(), "RESERVE", reserve.commandId(), null,
                f.reservation(), "RESERVED", null, null, null, BigInteger.ONE, reserve.hash());
        // A second owner fixture answers independently. No Payment business command is issued.
        var paymentOrder = order();
        var capture = capture(paymentOrder, true);
        var captureIntent = capture.intent();
        var payment = new Facts(PAYMENT, paymentOrder.orderId(), captureIntent.id(), "CAPTURE",
                captureIntent.commandId(), capture.attempt(), null, "SUCCEEDED", null, new BigDecimal("100.00"),
                "VND", BigInteger.ONE, captureIntent.hash());
        var paymentProof = proof(paymentOrder, captureIntent, UUID.randomUUID().toString(), PAYMENT,
                capture.attempt(), null, "SUCCEEDED", 1, captureResult("POSTED", false));
        String inventoryPath = proofPath(reserve, 1);
        String paymentPath = proofPath(captureIntent, 1);
        int capacity = proofProperties.maxInFlightPerOwner();
        var pause = new ProofPause(new CountDownLatch(capacity), new CountDownLatch(1));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var paymentCalls = new java.util.concurrent.atomic.AtomicInteger();
        var authority = deliveryAuthority(f);
        var pool = Executors.newFixedThreadPool(capacity);
        PROOFS.put(paymentPath, new ProofReply(200, paymentProof, "payment", 0));
        PROOFS.put(inventoryPath, new ProofReply(503, new byte[0], "inventory", 0));
        DELIVERY_LOOKUPS.put(inventoryPath, calls);
        DELIVERY_LOOKUPS.put(paymentPath, paymentCalls);
        DELIVERY_PAUSES.put(inventoryPath, pause);
        try {
            var post = HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            var inFlight = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 1; i < capacity; i++) {
                inFlight.add(pool.submit(() -> assertProofCapacityUnavailable(inventory)));
            }
            assertThat(pause.entered().await(proofProperties.requestTimeout().toMillis(), TimeUnit.MILLISECONDS))
                    .isTrue();
            assertProofCapacityUnavailable(inventory);
            assertThat(calls.get()).isEqualTo(capacity);
            assertThat(java.util.Arrays.equals(ownerProofClient.read(payment, "evidence-fixture"), paymentProof))
                    .as("independent Payment proof").isTrue();
            assertThat(paymentCalls.get()).isOne();
            assertThat(post.isDone()).isFalse();
            assertThat(jdbc.queryForObject("SELECT order_id FROM orders WHERE order_id=? FOR UPDATE NOWAIT",
                    String.class, f.orderId())).isEqualTo(f.orderId());
            assertThat(deliveryRows(INVENTORY, id).isEmpty()).as("pending evidence").isTrue();

            pause.release().countDown();
            assertError(post.get(5, TimeUnit.SECONDS), 503, "SERVICE_UNAVAILABLE");
            for (var lookup : inFlight) lookup.get(5, TimeUnit.SECONDS);
            assertThat(deliveryRows(INVENTORY, id).isEmpty()).as("failed lookup evidence").isTrue();
            assertThat(authority.equals(deliveryAuthority(f))).as("authority after B0 failure").isTrue();
            DELIVERY_PAUSES.remove(inventoryPath);
            PROOFS.put(inventoryPath, new ProofReply(200, bytes, "inventory", 0));
            var accepted = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(accepted.statusCode()).isEqualTo(202);
            assertThat(json.readTree(accepted.body()).path("disposition").asText()).isEqualTo("ACCEPTED");
            assertThat(calls.get()).isEqualTo(capacity + 1);
            assertThat(deliveryRows(INVENTORY, id).size()).as("committed evidence count").isOne();
            assertThat(authority.equals(deliveryAuthority(f))).as("authority after B0 retry").isTrue();
            System.out.printf("F02-A proof capacity: %d Inventory lookups held, overflow rejected, "
                    + "Payment lookups=%d, Inventory retry accepted after failure%n", capacity, paymentCalls.get());
        } finally {
            pause.release().countDown();
            pool.shutdownNow();
            DELIVERY_PAUSES.remove(inventoryPath);
            DELIVERY_LOOKUPS.remove(inventoryPath);
            DELIVERY_LOOKUPS.remove(paymentPath);
            PROOFS.remove(inventoryPath);
            PROOFS.remove(paymentPath);
        }
    }

    private void assertProofCapacityUnavailable(Facts facts) {
        assertThatThrownBy(() -> ownerProofClient.read(facts, "evidence-fixture"))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(503));
    }

    private java.util.List<Map<String, Object>> deliveryRows(String source, String id) {
        return jdbc.queryForList("""
                SELECT * FROM verified_evidence
                WHERE source_service=? AND payload->'_envelope'->>'evidenceId'=?
                """, source, id);
    }

    private Map<String, Object> deliveryAuthority(Fixture f) {
        return jdbc.queryForMap("""
                SELECT to_jsonb(o) AS order_state, to_jsonb(s) AS saga_state,
                  (SELECT jsonb_agg(to_jsonb(p) ORDER BY p.obligation_id) FROM payment_obligations p
                   WHERE p.order_id=o.order_id) AS obligations,
                  (SELECT jsonb_agg(to_jsonb(a) ORDER BY a.attempt_id)
                   FROM payment_attempts a JOIN payment_obligations p USING(obligation_id)
                   WHERE p.order_id=o.order_id) AS attempts,
                  (SELECT jsonb_agg(to_jsonb(i) ORDER BY i.intent_id) FROM saga_intents i
                   WHERE i.saga_id=s.saga_id) AS intents,
                  (SELECT jsonb_agg(to_jsonb(st) ORDER BY st.step_id) FROM saga_steps st
                   WHERE st.saga_id=s.saga_id) AS steps,
                  (SELECT jsonb_agg(to_jsonb(a) ORDER BY a.attempt_id)
                   FROM saga_attempts a JOIN saga_steps st USING(step_id)
                   WHERE st.saga_id=s.saga_id) AS sends_and_queries,
                  (SELECT jsonb_agg(to_jsonb(g) ORDER BY g.invocation_id)
                   FROM gate_invocations g JOIN saga_intents i USING(intent_id)
                   WHERE i.saga_id=s.saga_id) AS gate_decisions,
                  (SELECT jsonb_agg(to_jsonb(e) ORDER BY e.event_id)
                   FROM outbox_events e WHERE e.aggregate_id=o.order_id) AS outbox
                FROM orders o JOIN sagas s USING(order_id) WHERE o.order_id=?
                """, f.orderId());
    }

    @Test
    void evidenceHttpFailsClosedForMalformedUnavailableAndClosureProof() throws Exception {
        var f = order();
        var capture = capture(f, true);
        var intent = capture.intent();
        send(step(intent), f.claim());
        var before = authoritySnapshot(f, capture);
        String id = "invalid-" + UUID.randomUUID();
        var candidate = envelope(f, intent, id, PAYMENT, capture.attempt(), null, "SUCCEEDED", 1);
        String path = proofPath(intent, 1);

        assertError(postEvidence(candidate, PAYMENT_TOKEN), 503, "SERVICE_UNAVAILABLE");
        assertError(postEvidence(candidate, INVENTORY_TOKEN), 403, "FORBIDDEN");
        var missing = candidate.deepCopy();
        missing.remove("commandId");
        assertError(postEvidence(missing, PAYMENT_TOKEN, intent.commandId().toString()), 400, "VALIDATION_ERROR");
        assertError(postEvidence(candidate.deepCopy().putNull("commandId"), PAYMENT_TOKEN,
                intent.commandId().toString()), 400, "HEADER_BODY_MISMATCH");
        assertError(postEvidence(candidate.deepCopy().put("commandId", "1-1-1-1-1"), PAYMENT_TOKEN,
                "1-1-1-1-1"), 400, "VALIDATION_ERROR");
        assertError(postEvidence(candidate, PAYMENT_TOKEN, UUID.randomUUID().toString()), 400, "HEADER_BODY_MISMATCH");
        var closure = envelope(f, intent, id, PAYMENT, capture.attempt(), null, "NO_EFFECT", 1);
        assertError(postEvidence(closure, PAYMENT_TOKEN), 503, "SERVICE_UNAVAILABLE");

        var result = captureResult("POSTED", false);
        byte[] valid = proof(f, intent, id, PAYMENT, capture.attempt(), null, "SUCCEEDED", 1, result);
        byte[] wrongVersion = proof(f, intent, id, PAYMENT, capture.attempt(), null, "SUCCEEDED", 2, result);
        PROOFS.put(path, new ProofReply(200, wrongVersion, "payment", 0));
        assertError(postEvidence(candidate, PAYMENT_TOKEN), 400, "VALIDATION_ERROR");
        var wrongHash = ((ObjectNode) json.readTree(valid)).put("evidenceHash", "0".repeat(64));
        PROOFS.put(path, new ProofReply(200, json.writeValueAsBytes(wrongHash), "payment", 0));
        assertError(postEvidence(candidate, PAYMENT_TOKEN), 400, "INVALID_PAYLOAD_HASH");
        var extra = (ObjectNode) json.readTree(valid);
        ((ObjectNode) extra.get("result")).put("unapproved", true);
        PROOFS.put(path, new ProofReply(200, json.writeValueAsBytes(extra), "payment", 0));
        assertError(postEvidence(candidate, PAYMENT_TOKEN), 400, "VALIDATION_ERROR");
        int redirectCount = FOLLOWED_REDIRECTS.get();
        for (var reply : java.util.List.of(new ProofReply(503, new byte[0], "payment", 0),
                new ProofReply(302, new byte[0], "payment", 0), new ProofReply(200, new byte[65537], "payment", 0),
                new ProofReply(200, valid, "payment", 2400))) {
            PROOFS.put(path, reply);
            assertError(postEvidence(candidate, PAYMENT_TOKEN), 503, "SERVICE_UNAVAILABLE");
        }
        assertThat(FOLLOWED_REDIRECTS.get()).isEqualTo(redirectCount);
        var facts = new Facts(PAYMENT, f.orderId(), intent.id(), "CAPTURE", intent.commandId(),
                capture.attempt(), null, "SUCCEEDED", null, new BigDecimal("100.00"), "VND",
                BigInteger.ONE, intent.hash());
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(
                tx -> ownerProofClient.read(facts, "evidence-fixture")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("outside");
        assertThat(getEvidence(id, PAYMENT_TOKEN).statusCode()).isEqualTo(404);
        assertThat(authoritySnapshot(f, capture)).isEqualTo(before);
    }

    @Test
    void concurrentEvidenceWritesResolveSameSourceConflictAndDuplicate() throws Exception {
        var a = order();
        var b = order();
        var first = capture(a, true);
        var second = capture(b, true);
        send(step(first.intent()), a.claim());
        send(step(second.intent()), b.claim());
        String wireId = "race-" + UUID.randomUUID();
        var firstBody = envelope(a, first.intent(), wireId, PAYMENT, first.attempt(), null, "SUCCEEDED", 1);
        var secondBody = envelope(b, second.intent(), wireId, PAYMENT, second.attempt(), null, "SUCCEEDED", 1);
        PROOFS.put(proofPath(first.intent(), 1), new ProofReply(200,
                proof(a, first.intent(), wireId, PAYMENT, first.attempt(), null, "SUCCEEDED", 1,
                        captureResult("POSTED", false)), "payment", 0));
        PROOFS.put(proofPath(second.intent(), 1), new ProofReply(200,
                proof(b, second.intent(), wireId, PAYMENT, second.attempt(), null, "SUCCEEDED", 1,
                        captureResult("POSTED", false)), "payment", 0));
        var beforeA = authoritySnapshot(a, first);
        var beforeB = authoritySnapshot(b, second);
        var ownerBarrier = new java.util.concurrent.CyclicBarrier(2);
        PROOF_BARRIERS.put(proofPath(first.intent(), 1), ownerBarrier);
        PROOF_BARRIERS.put(proofPath(second.intent(), 1), ownerBarrier);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var start = new java.util.concurrent.CyclicBarrier(2);
            var writeA = pool.submit(() -> {
                start.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return postEvidence(firstBody, PAYMENT_TOKEN);
            });
            var writeB = pool.submit(() -> {
                start.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return postEvidence(secondBody, PAYMENT_TOKEN);
            });
            var resultA = writeA.get(10, java.util.concurrent.TimeUnit.SECONDS);
            var resultB = writeB.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(java.util.List.of(resultA.statusCode(), resultB.statusCode()))
                    .containsExactlyInAnyOrder(202, 409);
            assertError(resultA.statusCode() == 409 ? resultA : resultB, 409, "IDEMPOTENCY_KEY_CONFLICT");
            PROOFS.remove(proofPath(first.intent(), 1));
            PROOFS.remove(proofPath(second.intent(), 1));
            var winner = resultA.statusCode() == 202 ? firstBody : secondBody;
            var repeatA = pool.submit(() -> postEvidence(winner, PAYMENT_TOKEN));
            var repeatB = pool.submit(() -> postEvidence(winner, PAYMENT_TOKEN));
            for (var response : java.util.List.of(repeatA.get(10, java.util.concurrent.TimeUnit.SECONDS),
                    repeatB.get(10, java.util.concurrent.TimeUnit.SECONDS))) {
                assertThat(response.statusCode()).isEqualTo(202);
                assertThat(json.readTree(response.body()).path("disposition").textValue()).isEqualTo("DUPLICATE");
            }
        } finally {
            PROOF_BARRIERS.remove(proofPath(first.intent(), 1));
            PROOF_BARRIERS.remove(proofPath(second.intent(), 1));
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM verified_evidence
                WHERE source_service=? AND payload->'_envelope'->>'evidenceId'=?
                """, Integer.class, PAYMENT, wireId)).isOne();
        assertThat(authoritySnapshot(a, first)).isEqualTo(beforeA);
        assertThat(authoritySnapshot(b, second)).isEqualTo(beforeB);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void evidenceHttpReplaysPreexistingWireEnvelopeAndPreservesAuditUuid(boolean uuidWireId) throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        var wireId = uuidWireId ? UUID.randomUUID().toString() : "legacy-" + UUID.randomUUID();
        var pk = uuidWireId ? UUID.fromString(wireId) : oldStorageId(wireId);
        var request = envelope(f, capture.intent(), wireId, PAYMENT, capture.attempt(), null, "SUCCEEDED", 1);
        var signed = (ObjectNode) json.readTree(wire(request));
        var payload = json.createObjectNode().set("_envelope", signed);
        assertThat(persistence.recordVerifiedEvidence(f.orderId(), new Evidence(pk,
                capture.intent().id(), capture.intent().commandId(), capture.attempt(), null, PAYMENT, "CAPTURE",
                capture.attempt().toString(), "1", "SUCCEEDED", payload.toString(), capture.intent().hash(),
                signed.path("evidenceHash").textValue(), "canonical-v1", null, new BigDecimal("100.00"), "VND",
                Instant.parse("2026-12-05T06:00:00Z")))).isTrue();
        jdbc.update("""
                INSERT INTO saga_audit(audit_id,saga_id,order_id,actor_type,actor_id,action,evidence_ids,correlation_id,happened_at)
                SELECT gen_random_uuid(),saga_id,order_id,'SYSTEM','test','LEGACY_EVIDENCE',ARRAY[?]::uuid[],'legacy-fixture',now()
                FROM sagas WHERE order_id=?
                """, pk, f.orderId());
        var replay = postEvidence(request, PAYMENT_TOKEN);
        assertThat(replay.statusCode()).isEqualTo(202);
        assertThat(json.readTree(replay.body()).path("disposition").textValue()).isEqualTo("DUPLICATE");
        assertThat(json.readTree(getEvidence(wireId, PAYMENT_TOKEN).body()).path("evidence")).isEqualTo(signed);
        assertThat(storedEvidenceId(PAYMENT, wireId)).isEqualTo(pk);
        assertThat(jdbc.queryForObject("SELECT evidence_ids[1] FROM saga_audit WHERE order_id=? AND action='LEGACY_EVIDENCE'",
                UUID.class, f.orderId())).isEqualTo(pk);
    }

    private static UUID oldStorageId(String evidenceId) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256")
                .digest(("app08:wire-evidence:" + evidenceId).getBytes(StandardCharsets.UTF_8));
        var bytes = java.nio.ByteBuffer.wrap(digest);
        return new UUID((bytes.getLong() & 0xffffffffffff0fffL) | 0x8000L,
                (bytes.getLong() & 0x3fffffffffffffffL) | 0x8000000000000000L);
    }

    @Test
    void evidenceHttpBindsUndoIdToPersistedCommandAfterProofLookup() throws Exception {
        var f = order();
        var undo = canonicalIntent(f, "UNDO_COMMIT", Map.of("reservationId", f.reservation(),
                "commitId", "COMMIT-FIXTURE", "undoId", "UNDO-EXPECTED", "reason", "ORDER_EXPIRED"));
        assertThat(persistence.insertIntent(f.orderId(), f.claim().token(), f.claim().generation(), undo)).isTrue();
        // Seed a dispatched intent for this boundary fixture. Dispatch authorization itself is tested separately.
        jdbc.update("""
                UPDATE saga_intents SET status='DISPATCH_AUTHORIZED',dispatch_generation=issued_generation,
                    dispatch_authorized_at=now() WHERE intent_id=?
                """, undo.id());
        String id = "undo-" + UUID.randomUUID();
        var request = envelope(f, undo, id, INVENTORY, null, f.reservation(), "RELEASED", 1);
        var result = json.createObjectNode().put("commitId", "COMMIT-FIXTURE").put("undoId", "WRONG-UNDO");
        PROOFS.put(proofPath(undo, 1), new ProofReply(200, proof(f, undo, id, INVENTORY, null,
                f.reservation(), "RELEASED", 1, result), "inventory", 0));
        assertError(postEvidence(request, INVENTORY_TOKEN), 400, "VALIDATION_ERROR");
        assertThat(getEvidence(id, INVENTORY_TOKEN).statusCode()).isEqualTo(404);
        result.put("undoId", "UNDO-EXPECTED");
        PROOFS.put(proofPath(undo, 1), new ProofReply(200, proof(f, undo, id, INVENTORY, null,
                f.reservation(), "RELEASED", 1, result), "inventory", 0));
        assertThat(postEvidence(request, INVENTORY_TOKEN).statusCode()).isEqualTo(202);
    }

    private static String proofPath(Intent intent, long version) {
        return "/internal/v1/journal-proofs/" + intent.id() + "/versions/" + version
                + "?operation=" + intent.operation() + "&commandId=" + intent.commandId();
    }

    private byte[] proof(Fixture f, Intent intent, String id, String source, UUID attempt, String resource,
            String status, long version, ObjectNode result) throws Exception {
        var snapshot = (ObjectNode) json.readTree(wire(envelope(f, intent, id, source, attempt, resource, status, version)));
        snapshot.put("commandKey", intent.key()).set("result", result);
        snapshot.putNull("closure").putNull("tombstone");
        return json.writeValueAsBytes(snapshot);
    }

    private HttpResponse<String> postEvidence(ObjectNode body, String token) throws Exception {
        return postEvidence(body, token, body.path("commandId").asText());
    }

    private HttpResponse<String> postEvidence(ObjectNode body, String token, String command) throws Exception {
        var request = HttpRequest.newBuilder(uri("/internal/v1/saga/evidence"))
                .header("Authorization", "Bearer " + token).header("X-Correlation-Id", "evidence-fixture")
                .header("X-Command-Id", command).header("Idempotency-Key", evidenceKey(body))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(wire(body))).build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getEvidence(String id, String token) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(uri("/internal/v1/saga/evidence/" + id)).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token).header("X-Correlation-Id", "evidence-fixture")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static com.sun.net.httpserver.HttpsServer proofServer() {
        try (var stream = Files.newInputStream(KEYSTORE)) {
            var store = KeyStore.getInstance("PKCS12");
            store.load(stream, TLS_PASSWORD.toCharArray());
            var keys = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, TLS_PASSWORD.toCharArray());
            var tls = SSLContext.getInstance("TLS");
            tls.init(keys.getKeyManagers(), null, null);
            var server = com.sun.net.httpserver.HttpsServer.create(new java.net.InetSocketAddress("localhost", 0), 0);
            server.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(tls));
            server.createContext("/unexpected-redirect", exchange -> {
                FOLLOWED_REDIRECTS.incrementAndGet();
                try (exchange) { exchange.sendResponseHeaders(404, -1); }
            });
            server.createContext("/internal/v1/journal-proofs/", exchange -> {
                try (exchange) {
                    String path = exchange.getRequestURI().toString();
                    var lookups = DELIVERY_LOOKUPS.get(path);
                    if (lookups != null) lookups.incrementAndGet();
                    var reply = PROOFS.get(path);
                    if (reply == null) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    if (!"GET".equals(exchange.getRequestMethod())
                            || !("Bearer " + reply.service() + "-owner-fixture").equals(exchange.getRequestHeaders().getFirst("Authorization"))
                            || !"evidence-fixture".equals(exchange.getRequestHeaders().getFirst("X-Correlation-Id"))) {
                        exchange.sendResponseHeaders(403, -1);
                        return;
                    }
                    var barrier = PROOF_BARRIERS.get(exchange.getRequestURI().toString());
                    if (barrier != null) {
                        try { barrier.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS); }
                        catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            exchange.sendResponseHeaders(503, -1);
                            return;
                        } catch (java.util.concurrent.TimeoutException | java.util.concurrent.BrokenBarrierException failure) {
                            exchange.sendResponseHeaders(503, -1);
                            return;
                        }
                    }
                    var pause = DELIVERY_PAUSES.get(path);
                    if (pause != null) {
                        pause.entered().countDown();
                        try {
                            if (!pause.release().await(5, TimeUnit.SECONDS)) {
                                exchange.sendResponseHeaders(503, -1);
                                return;
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    if (reply.status() == 302) {
                        exchange.getResponseHeaders().set("Location", "/unexpected-redirect");
                    }
                    exchange.sendResponseHeaders(reply.status(), reply.body().length);
                    if (reply.bodyDelayMillis() > 0) {
                        try { Thread.sleep(reply.bodyDelayMillis()); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                    }
                    exchange.getResponseBody().write(reply.body());
                }
            });
            return server;
        } catch (Exception failure) {
            throw new IllegalStateException("Could not start HTTPS journal fixture", failure);
        }
    }

    private UUID storedEvidenceId(String source, String wireId) {
        return jdbc.queryForObject("""
                SELECT evidence_id FROM verified_evidence
                WHERE source_service=? AND payload->'_envelope'->>'evidenceId'=?
                """, UUID.class, source, wireId);
    }

    private ObjectNode wire(Invocation invocation) {
        var body = json.createObjectNode()
                .put("invocationId", invocation.invocationId().toString())
                .put("orderId", invocation.orderId())
                .put("intentId", invocation.intentId().toString())
                .put("operation", invocation.operation())
                .put("commandId", invocation.commandId().toString())
                .put("targetTransactionId", invocation.targetTransactionId())
                .put("payloadHash", invocation.payloadHash())
                .put("claimToken", invocation.claimToken().toString())
                .put("generation", invocation.generation())
                .put("destinationService", invocation.destinationService());
        if (invocation.attemptId() == null) body.putNull("attemptId");
        else body.put("attemptId", invocation.attemptId().toString());
        return body;
    }

    private HttpResponse<String> post(Invocation invocation, String token, String key, JsonNode body) throws Exception {
        return postWithCommandHeader(token, key, body, invocation.commandId().toString());
    }

    private HttpResponse<String> postWithCommandHeader(String token, String key, JsonNode body, String commandHeader)
            throws Exception {
        var request = HttpRequest.newBuilder(uri("/internal/v1/saga/gate-invocations"))
                .header("Authorization", "Bearer " + token)
                .header("X-Correlation-Id", "https-gate-test")
                .header("X-Command-Id", commandHeader)
                .header("Content-Type", "application/json");
        if (key != null) request.header("Idempotency-Key", key);
        return HTTP.send(request.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(Invocation invocation, String token, String key, String body) throws Exception {
        var request = HttpRequest.newBuilder(uri("/internal/v1/saga/gate-invocations"))
                .header("Authorization", "Bearer " + token)
                .header("X-Correlation-Id", "https-gate-test")
                .header("X-Command-Id", invocation.commandId().toString())
                .header("Content-Type", "application/json");
        if (key != null) request.header("Idempotency-Key", key);
        return HTTP.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postWithDuplicateKey(Invocation invocation, JsonNode body) throws Exception {
        var request = HttpRequest.newBuilder(uri("/internal/v1/saga/gate-invocations"))
                .header("Authorization", "Bearer " + PAYMENT_TOKEN)
                .header("X-Correlation-Id", "https-gate-test")
                .header("X-Command-Id", invocation.commandId().toString())
                .header("Idempotency-Key", key(invocation))
                .header("Idempotency-Key", key(invocation) + "-duplicate")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(UUID invocationId, String token) throws Exception {
        return get(invocationId.toString(), token);
    }

    private HttpResponse<String> get(String invocationPath, String token) throws Exception {
        var request = HttpRequest.newBuilder(uri("/internal/v1/saga/gate-invocations/" + invocationPath))
                .header("Authorization", "Bearer " + token)
                .header("X-Correlation-Id", "https-gate-query").GET().build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void expect(HttpResponse<String> response, int status, String decision) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(json.readTree(response.body()).path("decision").asText()).isEqualTo(decision);
    }

    private void assertError(HttpResponse<String> response, int status, String code) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(json.readTree(response.body()).at("/error/code").asText()).isEqualTo(code);
    }

    private Map<String, Object> authoritySnapshot(Fixture f, Capture capture) {
        var snapshot = new HashMap<String, Object>();
        snapshot.putAll(jdbc.queryForMap("SELECT branch,generation,claim_token,forward_dispatch_open FROM sagas WHERE order_id=?",
                f.orderId()));
        snapshot.put("attemptId", persistence.findCurrentAttempt(f.orderId()).orElseThrow().attemptId());
        snapshot.putAll(jdbc.queryForMap("SELECT status,dispatch_generation FROM saga_intents WHERE intent_id=?",
                capture.intent().id()));
        return snapshot;
    }

    private URI uri(String path) { return URI.create("https://localhost:" + port + path); }

    private static String randomBearer() {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    private static Path makeKeyStore() {
        try {
            Path dir = Files.createTempDirectory("order-gate-tls");
            Path store = dir.resolve("localhost.p12");
            dir.toFile().deleteOnExit();
            store.toFile().deleteOnExit();
            var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
            var process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "localhost",
                    "-keyalg", "RSA", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
                    "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", TLS_PASSWORD,
                    "-validity", "2", "-noprompt").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            if (process.waitFor() != 0) throw new IllegalStateException("Could not create Gate test certificate");
            return store;
        } catch (Exception error) {
            throw new IllegalStateException("Could not set up Gate HTTPS test", error);
        }
    }

    private static HttpClient makeClient() {
        try (var stream = Files.newInputStream(KEYSTORE)) {
            var store = KeyStore.getInstance("PKCS12");
            store.load(stream, TLS_PASSWORD.toCharArray());
            var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            var tls = SSLContext.getInstance("TLS");
            tls.init(null, trust.getTrustManagers(), null);
            return HttpClient.newBuilder().sslContext(tls).build();
        } catch (Exception error) {
            throw new IllegalStateException("Could not trust Gate HTTPS test certificate", error);
        }
    }

    private void assertUnchangedIntakeAuthority(Fixture f, Capture capture, Claim claim, long dispatchGeneration,
            String attemptStatus) {
        assertThat(jdbc.queryForMap("SELECT branch,generation,claim_token,forward_dispatch_open FROM sagas WHERE order_id=?",
                f.orderId())).containsEntry("branch", "SUCCESS").containsEntry("generation", claim.generation())
                .containsEntry("claim_token", claim.token()).containsEntry("forward_dispatch_open", true);
        var attempt = persistence.findCurrentAttempt(f.orderId()).orElseThrow();
        assertThat(attempt.attemptId()).isEqualTo(capture.attempt());
        assertThat(attempt.status()).isEqualTo(attemptStatus);
        assertThat(jdbc.queryForMap("SELECT dispatch_generation,status FROM saga_intents WHERE intent_id=?",
                capture.intent().id())).containsEntry("dispatch_generation", dispatchGeneration)
                .containsEntry("status", "DISPATCH_AUTHORIZED");
    }

    @Test
    void closureIntakeRequiresMatchingTombstoneAtLatestDispatchGeneration() throws Exception {
        var f = order();
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        var current = takeover(f);
        scheduleRetry(step(capture.intent()), current);
        send(step(capture.intent()), current);
        jdbc.update("UPDATE payment_attempts SET status='UNKNOWN' WHERE attempt_id=?", capture.attempt());
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
        var open = envelope(f, capture.intent(), "unresolved", PAYMENT, capture.attempt(), null, "EFFECT_UNRESOLVED", 10);
        String key = "closure:payment-service:CAPTURE:" + capture.intent().commandId() + ":" + capture.attempt() + ":v1";
        var unresolved = new ClosureJournal("closure-1", key, 8, null, null);
        assertThat(evidence.intake(PAYMENT, evidenceKey(open), wire(open), facts ->
                Optional.of(new JournalSnapshot(facts, capture.intent().key(), null, unresolved, null))).disposition())
                .isEqualTo(Disposition.ACCEPTED);
        assertThat(machine.claimExpired(f.orderId(), current.token(), current.generation())).isNull();
        var closed = envelope(f, capture.intent(), "no-effect", PAYMENT, capture.attempt(), null, "NO_EFFECT", 11);
        var journal = new ClosureJournal("closure-1", key, 8, Instant.now(), null);
        assertThatThrownBy(() -> evidence.intake(PAYMENT, evidenceKey(closed), wire(closed), facts ->
                Optional.of(new JournalSnapshot(facts, capture.intent().key(), null, journal, null))))
                .hasMessageContaining("tombstone");
        var old = new ClosureJournal("closure-1", key, 7, Instant.now(), null);
        assertThatThrownBy(() -> evidence.intake(PAYMENT, evidenceKey(closed), wire(closed), facts ->
                Optional.of(new JournalSnapshot(facts, capture.intent().key(), null, old, tombstone(capture, 7)))))
                .hasMessageContaining("latest dispatch generation");
        assertThat(machine.claimExpired(f.orderId(), current.token(), current.generation())).isNull();
        assertUnchangedIntakeAuthority(f, capture, current, 8L, "UNKNOWN");
        assertThat(evidence.intake(PAYMENT, evidenceKey(closed), wire(closed), facts ->
                Optional.of(new JournalSnapshot(facts, capture.intent().key(), null, journal,
                        tombstone(capture, 8)))).disposition()).isEqualTo(Disposition.ACCEPTED);
        // This in-process legacy snapshot lacks a C/decision binding. It is historical only.
        assertThat(machine.claimExpired(f.orderId(), current.token(), current.generation())).isNull();
    }

    private Tombstone tombstone(Capture c, long generation) {
        return new Tombstone(c.intent().id(), c.intent().commandId(), c.attempt(), null, c.intent().hash(), generation);
    }

    private ObjectNode envelope(Fixture f, Intent intent, String id, String source, UUID attempt, String resource,
            String status, long version) {
        var body = json.createObjectNode().put("evidenceId", id).put("sourceService", source)
                .put("intentId", intent.id().toString()).put("commandId", intent.commandId().toString())
                .put("orderId", f.orderId()).put("operation", intent.operation()).put("status", status)
                .put("resourceVersion", version).put("observedAt", "2026-12-05T06:00:00Z")
                .put("commandPayloadHash", intent.hash());
        body.put("attemptId", attempt == null ? null : attempt.toString()).put("resourceId", resource);
        boolean financial = PAYMENT.equals(source) && !java.util.Set.of("NO_EFFECT", "EFFECT_UNRESOLVED", "EFFECT_FOUND").contains(status);
        body.put("reasonCode", "FAILED".equals(status) ? "DECLINED"
                : "REJECTED".equals(status) ? "INSUFFICIENT_STOCK" : null)
                .put("amount", financial ? "100.00" : null).put("currency", financial ? "VND" : null);
        return body;
    }

    private ObjectNode captureResult(String debitEvidence, boolean retryable) {
        return json.createObjectNode().put("paymentId", "PAY-FIXTURE").put("debitEvidence", debitEvidence)
                .put("retryable", retryable);
    }

    private OrderEvidenceIntake.Receipt intake(ObjectNode body, Intent intent, ObjectNode result) throws Exception {
        return evidence.intake(body.path("sourceService").asText(), evidenceKey(body), wire(body), facts -> {
            // This test-only reader stands in for a successful authenticated owner journal query.
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return Optional.of(new JournalSnapshot(facts, intent.key(), result, null, null));
        });
    }

    private Facts refundFacts(Fixture f, Intent refund, UUID attempt, String paymentId, String status, long version) {
        return new Facts(PAYMENT, f.orderId(), refund.id(), "REFUND", refund.commandId(), attempt, paymentId,
                status, "FAILED".equals(status) ? "DECLINED" : null, new BigDecimal("100.00"), "VND",
                BigInteger.valueOf(version), refund.hash());
    }

    private OwnerJournal ownerJournal(Facts storedFacts, Intent intent, ObjectNode storedResult) {
        var snapshot = new JournalSnapshot(storedFacts, intent.key(), storedResult.deepCopy(), null, null);
        return lookup -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if (!lookup.intentId().equals(storedFacts.intentId()) || !lookup.operation().equals(storedFacts.operation())) {
                return Optional.empty();
            }
            return Optional.of(snapshot);
        };
    }

    private Map<String, Object> refundAuthoritySnapshot(Fixture f, Intent refund) {
        var snapshot = new HashMap<String, Object>();
        snapshot.putAll(jdbc.queryForMap("""
                SELECT branch,generation,claim_token,forward_dispatch_open FROM sagas WHERE order_id=?
                """, f.orderId()));
        snapshot.putAll(jdbc.queryForMap("""
                SELECT current_attempt_id,successful_attempt_id FROM payment_obligations WHERE order_id=?
                """, f.orderId()));
        snapshot.putAll(jdbc.queryForMap("""
                SELECT status AS intent_status,dispatch_generation FROM saga_intents WHERE intent_id=?
                """, refund.id()));
        return snapshot;
    }

    private byte[] wire(ObjectNode body) throws Exception {
        var signed = body.deepCopy();
        signed.remove("evidenceHash");
        var sorted = new TreeMap<String, com.fasterxml.jackson.databind.JsonNode>();
        signed.fields().forEachRemaining(field -> sorted.put(field.getKey(), field.getValue()));
        signed.put("evidenceHash", digest(json.writeValueAsBytes(sorted)));
        return json.writeValueAsBytes(signed);
    }

    private static String evidenceKey(ObjectNode body) {
        return "evidence:" + body.path("sourceService").asText() + ":" + body.path("operation").asText()
                + ":" + body.path("evidenceId").asText() + ":v1";
    }

    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private Intent canonicalIntent(Fixture f, String operation, Map<String, ?> fields) throws Exception {
        var id = UUID.randomUUID();
        var command = UUID.randomUUID();
        var preimage = new TreeMap<String, Object>(fields);
        preimage.put("operation", operation);
        preimage.put("orderId", f.orderId());
        preimage.put("intentId", id.toString());
        if (Set.of("CAPTURE", "REFUND").contains(operation)) preimage.put("commandId", command.toString());
        byte[] canonical = com.example.orderworkflow.order.repository.CanonicalJson.encode(json.valueToTree(preimage))
                .getBytes(StandardCharsets.UTF_8);
        return new Intent(id, operation, command, "key-" + UUID.randomUUID(),
                new String(canonical, StandardCharsets.UTF_8), digest(canonical), "canonical-v1");
    }

    @Autowired com.example.orderworkflow.order.repository.PaymentAttemptAuthorization attemptAuthorization;
    @Autowired com.example.orderworkflow.order.repository.ForwardProgress forwardProgress;
    @Autowired org.springframework.context.ApplicationContext applicationContext;

    @Test
    void forwardRunnerIsAbsentByDefault() {
        assertThat(applicationContext.getBeansOfType(ForwardRunner.class)).isEmpty();
    }

    @Autowired DurableRetryRepository durableRetry;

    @Test
    void enrolledForwardStepUsesOnlyItsDurableSlot() throws Exception {
        var f = order();
        var reserve = canonicalIntent(f, "RESERVE", Map.of("reservationId", f.reservation(), "storeId", "store",
                "items", java.util.List.of(Map.of("sku", "SKU-1", "quantity", 1))));
        var claim = f.claim();
        assertThat(persistence.insertIntent(f.orderId(), claim.token(), claim.generation(), reserve)).isTrue();
        UUID stepId = step(reserve);
        var owner = new DurableRetryRepository.Owner(
                claim.token(), claim.generation());
        assertThat(durableRetry.enroll(stepId, owner,
                OrderRetryPolicyConfig.demo())).isTrue();
        var client = new com.example.orderworkflow.order.orchestration.ForwardHttpClient(
                URI.create("https://localhost:" + OWNER.getAddress().getPort()), INVENTORY_TOKEN,
                Duration.ofSeconds(5), HTTP.sslContext(), json);
        var runner = new ForwardRunner(sagas,
                new com.example.orderworkflow.order.orchestration.ForwardSagaOrchestrator(
                        sagas, persistence, client, client), forwardProgress);
        assertThat(runner.runOnce(new ForwardClaim(f.orderId(), claim))).isEqualTo(Outcome.WAITING);
        assertThat(sagas.findRetryable(10)).noneMatch(step -> step.stepId().equals(stepId));
        assertThatThrownBy(() -> sagas.insertFirstForwardSend(stepId, claim.token(), claim.generation()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no current dispatch right");
        assertThatThrownBy(() -> send(stepId, claim))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no current dispatch right");
        assertThat(sagas.findAttempts(stepId)).isEmpty();

        var slot = durableRetry.await(stepId, owner).orElseThrow();
        var started = durableRetry.consume(slot, owner).orElseThrow();
        assertThat(started.action()).isEqualTo(Action.SEND);
        assertThat(started.commandId()).isEqualTo(reserve.commandId());
        assertThat(durableRetry.consume(slot, owner)).isEmpty();
        assertThat(sendCount(stepId)).isOne();
        assertThat(sagas.findAttempts(stepId)).hasSize(1);

        sagas.markForwardSendUncertain(stepId, started.attemptId(), claim.token(), claim.generation());
        sagas.finishAttempt(started.attemptId(), "UNKNOWN", "LEGACY_TIMEOUT", null);
        assertThat(sagas.updateStep(stepId, "NOT_STARTED", "UNKNOWN", "UNKNOWN", "{}",
                null, Instant.now(), Instant.now(), "legacy", claim.token(), claim.generation())).isZero();
        assertThat(sagas.findStep(stepId).orElseThrow().status()).isEqualTo("NOT_STARTED");
        assertThat(sagas.findAttempts(stepId)).singleElement().satisfies(attempt ->
                assertThat(attempt.finishedAt()).isNull());
        assertThat(durableRetry.complete(stepId, owner, started.attemptId(),
                Observation.UNKNOWN, null, "TIMEOUT")).isTrue();
        assertThat(sagas.findReconciliationDue(10)).noneMatch(step -> step.stepId().equals(stepId));
        for (String kind : java.util.List.of("QUERY", "BACKGROUND_QUERY")) {
            assertThatThrownBy(() -> sagas.insertAttempt(stepId, kind, claim.token(), claim.generation()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("enrolled durable retry slot");
        }
        assertThat(sagas.findStep(stepId).orElseThrow().queryCount()).isZero();
        assertThat(sagas.findStep(stepId).orElseThrow().backgroundQueryCount()).isZero();
        assertThat(sagas.findAttempts(stepId)).hasSize(1);
    }

    @Test
    void forwardRunnerClaimsOnlyOnceAndLeavesUnavailableSendUnresolved() throws Exception {
        var f = order();
        var reserve = canonicalIntent(f, "RESERVE", Map.of("reservationId", f.reservation(), "storeId", "store",
                "items", java.util.List.of(Map.of("sku", "SKU-1", "quantity", 1))));
        assertThat(persistence.insertIntent(f.orderId(), f.claim().token(), f.claim().generation(), reserve)).isTrue();
        jdbc.update("UPDATE sagas SET claim_token=NULL,claimed_at=NULL,lease_until=NULL WHERE order_id=?", f.orderId());
        var client = new com.example.orderworkflow.order.orchestration.ForwardHttpClient(
                URI.create("https://localhost:" + OWNER.getAddress().getPort()), INVENTORY_TOKEN,
                Duration.ofSeconds(5), HTTP.sslContext(), json);
        var orchestrator = new com.example.orderworkflow.order.orchestration.ForwardSagaOrchestrator(
                sagas, persistence, client, client);
        var first = new ForwardRunner(sagas, orchestrator, forwardProgress);
        var second = new ForwardRunner(sagas, orchestrator, forwardProgress);
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        ForwardClaim winner;
        try {
            var left = executor.submit(() -> {
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Claim start timed out");
                return first.claimNext(Duration.ofSeconds(30));
            });
            var right = executor.submit(() -> {
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Claim start timed out");
                return second.claimNext(Duration.ofSeconds(30));
            });
            start.countDown();
            var claims = java.util.stream.Stream.concat(left.get(10, TimeUnit.SECONDS).stream(),
                    right.get(10, TimeUnit.SECONDS).stream()).toList();
            assertThat(claims).hasSize(1);
            winner = claims.get(0);
        } finally {
            executor.shutdownNow();
        }
        assertThat(winner.orderId()).isEqualTo(f.orderId());
        var tx = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> tx.execute(status -> first.runOnce(winner)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("committed");
        assertThat(first.runOnce(new ForwardClaim(f.orderId(), f.claim()))).isEqualTo(Outcome.WAITING);
        assertThat(first.runOnce(winner)).isEqualTo(Outcome.UNRESOLVED);
        var stepId = step(reserve);
        assertThat(sagas.findStep(stepId).orElseThrow().status()).isEqualTo("UNKNOWN");
        assertThat(first.runOnce(winner)).isEqualTo(Outcome.WAITING);
        jdbc.update("UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds', "
                + "lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?", f.orderId());
        var takeover = persistence.takeoverExpiredLease(f.orderId(), winner.claim().generation(),
                Duration.ofSeconds(30)).orElseThrow();
        assertThat(second.runOnce(new ForwardClaim(f.orderId(), takeover))).isEqualTo(Outcome.WAITING);
        assertThat(sagas.findAttempts(stepId)).singleElement().satisfies(send ->
                assertThat(send.outcome()).isEqualTo("UNKNOWN"));
        var stored = sagas.findStep(stepId).orElseThrow();
        assertThat(stored.commandId()).isEqualTo(reserve.commandId());
        assertThat(stored.idempotencyKey()).isEqualTo(reserve.key());
        assertThat(stored.payloadHash()).isEqualTo(reserve.hash());
        assertThat(persistence.findCurrentAttempt(f.orderId()).orElseThrow().attemptId()).isNull();
    }

    @Test
    void restartedForwardRunnersRecoverExpiredClaimBeforeFirstSend() throws Exception {
        var created = createForwardOrder();
        var reserve = forwardIntent(created, "RESERVE");
        UUID stepId = step(reserve);
        var lease = Duration.ofSeconds(30);
        var abandoned = runnerAt(OWNER).claimNext(lease).orElseThrow();
        assertThat(abandoned.orderId()).isEqualTo(created.orderId());
        assertThat(sagas.findAttempts(stepId)).isEmpty();

        var left = runnerAt(OWNER);
        var right = runnerAt(OWNER);
        assertThat(left.claimNext(lease)).isEmpty(); // The original owner's lease is still live.
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                """, created.orderId());
        assertThat(jdbc.queryForObject("SELECT expire_at>clock_timestamp() FROM orders WHERE order_id=?",
                Boolean.class, created.orderId())).isTrue();

        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var a = workers.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return left.claimNext(lease);
            });
            var b = workers.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return right.claimNext(lease);
            });
            start.countDown();
            var resumed = java.util.stream.Stream.concat(a.get(10, TimeUnit.SECONDS).stream(),
                    b.get(10, TimeUnit.SECONDS).stream()).toList();
            assertThat(resumed).as("exactly one successor after lease expiry").hasSize(1);
            var successor = resumed.get(0);
            assertThat(successor.orderId()).isEqualTo(created.orderId());
            assertThat(successor.claim().token()).isNotEqualTo(abandoned.claim().token());
            assertThat(successor.claim().generation()).isEqualTo(abandoned.claim().generation() + 1);
            assertThat(left.runOnce(abandoned)).isEqualTo(Outcome.WAITING);
            assertThat(sagas.findAttempts(stepId)).isEmpty();
            assertThat(left.runOnce(successor)).isEqualTo(Outcome.UNRESOLVED);
            assertThat(right.runOnce(successor)).isEqualTo(Outcome.WAITING);
            assertThat(sagas.findAttempts(stepId)).hasSize(1);
            assertThat(forwardIntent(created, "RESERVE")).isEqualTo(reserve);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id=?",
                    Integer.class, created.orderId())).isZero();
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void restartedForwardRunnerWaitsForOriginalProofWithoutResending() throws Exception {
        var created = createForwardOrder();
        var reserve = forwardIntent(created, "RESERVE");
        UUID stepId = step(reserve);
        var lease = Duration.ofSeconds(30);
        var first = runnerAt(OWNER);
        var abandoned = first.claimNext(lease).orElseThrow();
        assertThat(first.runOnce(abandoned)).isEqualTo(Outcome.UNRESOLVED);
        assertThat(sagas.findAttempts(stepId)).hasSize(1);
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                """, created.orderId());

        var restarted = runnerAt(OWNER);
        assertThat(restarted.claimNext(lease)).isEmpty();
        assertThat(sagas.findAttempts(stepId)).hasSize(1);
        assertThat(persistence.findCurrentAttempt(created.orderId()).orElseThrow().attemptId()).isNull();
        UUID verified = acceptForwardEvidence(created, reserve, INVENTORY, null, created.reservation(), "RESERVED",
                json.createObjectNode().put("reservationId", created.reservation()).put("orderId", created.orderId())
                        .put("status", "RESERVED").put("reservedAt", Instant.now().toString()).putNull("reasonCode"));
        assertThat(forwardProgress.advance(created.orderId(), abandoned.claim().token(),
                abandoned.claim().generation(), verified)).isFalse();
        var resumed = restarted.claimNext(lease);
        assertThat(resumed).as("expired claim with verified original Evidence").isPresent();
        var successor = resumed.orElseThrow();
        assertThat(successor.claim().generation()).isEqualTo(abandoned.claim().generation() + 1);
        assertThat(successor.claim().token()).isNotEqualTo(abandoned.claim().token());
        assertThat(restarted.runOnce(successor)).isEqualTo(Outcome.ADVANCED);
        assertThat(persistence.findCurrentAttempt(created.orderId()).orElseThrow().attemptId()).isNotNull();
        assertThat(sagas.findAttempts(stepId)).hasSize(1);
        assertThat(forwardIntent(created, "RESERVE")).isEqualTo(reserve);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id=?",
                Integer.class, created.orderId())).isZero();
    }

    @Test
    void expiredForwardLeaseCannotBeTakenAtOrderTtl() {
        var created = createForwardOrder();
        var lease = Duration.ofSeconds(30);
        var abandoned = runnerAt(OWNER).claimNext(lease).orElseThrow();
        assertThat(abandoned.orderId()).isEqualTo(created.orderId());
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                """, created.orderId());
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", created.orderId());

        assertThat(runnerAt(OWNER).claimNext(lease)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT generation FROM sagas WHERE order_id=?",
                Long.class, created.orderId())).isEqualTo(abandoned.claim().generation());
        assertThat(sagas.findAttempts(step(forwardIntent(created, "RESERVE")))).isEmpty();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void expiredForwardTakeoverRechecksTtlAfterLockAndRollsBackOnTimeout(boolean timeout) throws Exception {
        var created = createForwardOrder();
        var lease = Duration.ofSeconds(30);
        var abandoned = runnerAt(OWNER).claimNext(lease).orElseThrow();
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                """, created.orderId());
        if (!timeout) {
            jdbc.update("UPDATE orders SET expire_at=clock_timestamp()+interval '1 second' WHERE order_id=?",
                    created.orderId());
        }
        var restarted = runnerAt(OWNER);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var pending = new TransactionTemplate(transactions).execute(status -> {
                // Hold the Saga lock so discovery can lock Order, but must wait before reading DB time.
                jdbc.queryForList("SELECT saga_id FROM sagas WHERE order_id=? FOR UPDATE", created.orderId());
                var task = worker.submit(() -> restarted.claimNext(lease));
                if (timeout) {
                    assertThatThrownBy(() -> task.get(5, TimeUnit.SECONDS))
                            .hasCauseInstanceOf(org.springframework.dao.DataAccessException.class)
                            .hasRootCauseInstanceOf(org.postgresql.util.PSQLException.class);
                } else {
                    jdbc.execute("SELECT pg_sleep(1.2)");
                    assertThat(task.isDone()).isFalse();
                }
                return task;
            });
            if (!timeout) assertThat(pending.get(5, TimeUnit.SECONDS)).isEmpty();
        } finally {
            worker.shutdownNow();
        }
        assertThat(jdbc.queryForMap("SELECT claim_token,generation FROM sagas WHERE order_id=?", created.orderId()))
                .containsEntry("claim_token", abandoned.claim().token())
                .containsEntry("generation", abandoned.claim().generation());
        assertThat(sagas.findAttempts(step(forwardIntent(created, "RESERVE")))).isEmpty();
        if (timeout) assertThat(restarted.claimNext(lease)).isPresent();
    }

    @Test
    void verifiedReserveRejectionClaimsFailureWithoutCaptureOrTerminalEvent() throws Exception {
        var f = createForwardOrder();
        var reserve = forwardIntent(f, "RESERVE");
        var runner = runnerAt(OWNER);
        var handle = runner.claimNext(Duration.ofSeconds(30)).orElseThrow();
        assertThat(handle.orderId()).isEqualTo(f.orderId());
        assertThat(runner.runOnce(handle)).isEqualTo(Outcome.UNRESOLVED);
        assertThat(persistence.findCurrentAttempt(f.orderId()).orElseThrow().attemptId()).isNull();
        acceptForwardEvidence(f, reserve, INVENTORY, null, f.reservation(), "REJECTED",
                json.createObjectNode().putNull("reservationId").put("orderId", f.orderId())
                        .put("status", "REJECTED").putNull("reservedAt").put("reasonCode", "INSUFFICIENT_STOCK"));
        assertThat(runner.runOnce(handle)).isEqualTo(Outcome.ADVANCED);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM orders o WHERE o.order_id=? AND o.status='COMPENSATING'
                  AND NOT EXISTS (SELECT 1 FROM payment_attempts a JOIN payment_obligations p USING(obligation_id) WHERE p.order_id=o.order_id)
                  AND NOT EXISTS (SELECT 1 FROM saga_intents i JOIN sagas s USING(saga_id) WHERE s.order_id=o.order_id AND i.operation='CAPTURE')
                  AND NOT EXISTS (SELECT 1 FROM outbox_events WHERE aggregate_id=o.order_id)
                """, Integer.class, f.orderId())).isOne();
        assertThat(sagas.findAttempts(step(reserve))).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void sendsOnlyAfterDurableAuthorizationAndWaitsForVerifiedEvidence(
            boolean expireBeforeConfirm, boolean lostResponses) throws Exception {
        var f = createForwardOrder();
        var reserve = forwardIntent(f, "RESERVE");
        var stepId = step(reserve);
        var server = com.sun.net.httpserver.HttpsServer.create(new java.net.InetSocketAddress("localhost", 0), 0);
        var tls = SSLContext.getInstance("TLS");
        var store = KeyStore.getInstance("PKCS12");
        try (var stream = Files.newInputStream(KEYSTORE)) {
            store.load(stream, TLS_PASSWORD.toCharArray());
        }
        var keys = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, TLS_PASSWORD.toCharArray());
        tls.init(keys.getKeyManagers(), null, null);
        server.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(tls));
        var reserveEntered = new CountDownLatch(1);
        var releaseReserve = new CountDownLatch(1);
        server.createContext("/internal/v1/reservations", exchange -> {
            try (exchange) {
                var request = json.readTree(exchange.getRequestBody());
                boolean authorized = jdbc.queryForObject("""
                        SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND'
                        """, Integer.class, stepId) == 1;
                boolean valid = authorized && reserve.hash().equals(request.path("payloadHash").asText())
                        && reserve.commandId().toString().equals(exchange.getRequestHeaders().getFirst("X-Command-Id"))
                        && reserve.key().equals(exchange.getRequestHeaders().getFirst("Idempotency-Key"))
                        && jdbc.queryForObject("SELECT claim_token::text FROM sagas WHERE order_id=?", String.class, f.orderId())
                                .equals(request.path("claimToken").asText());
                reserveEntered.countDown();
                try {
                    if (!releaseReserve.await(5, TimeUnit.SECONDS)) throw new java.io.IOException("Fixture timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException(interrupted);
                }
                var response = json.writeValueAsBytes(json.createObjectNode().put("orderId", f.orderId())
                        .put("reservationId", f.reservation()).put("status", "RESERVED")
                        .put("reservedAt", Instant.now().toString()).putNull("reasonCode"));
                exchange.sendResponseHeaders(valid ? 200 : 409, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.createContext("/internal/v1/payments/captures", exchange -> {
            try (exchange) {
                var request = json.readTree(exchange.getRequestBody());
                if (lostResponses) {
                    try {
                        Thread.sleep(6000); // Exceed the real client's five-second deadline.
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return;
                }
                var response = json.createObjectNode();
                for (String field : java.util.List.of("orderId", "obligationId", "attemptId", "commandId", "amount", "currency")) {
                    response.set(field, request.get(field));
                }
                var body = json.writeValueAsBytes(response.put("paymentId", "PAY-" + f.orderId())
                        .put("status", "SUCCEEDED").put("debitEvidence", "POSTED").put("retryable", false)
                        .putNull("reasonCode").put("createdAt", Instant.now().toString()).put("capturedAt", Instant.now().toString())
                        .put("idempotencyKey", exchange.getRequestHeaders().getFirst("Idempotency-Key")));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.createContext("/internal/v1/reservations/" + f.reservation() + "/commit", exchange -> {
            try (exchange) {
                var request = json.readTree(exchange.getRequestBody());
                if (lostResponses) return; // Close without a response after receiving COMMIT.
                var body = json.writeValueAsBytes(json.createObjectNode().put("operation", "COMMIT")
                        .put("status", "COMMITTED").put("orderId", request.path("orderId").asText())
                        .put("reservationId", request.path("reservationId").asText())
                        .put("commitId", request.path("commitId").asText()).put("committedAt", Instant.now().toString())
                        .put("idempotencyKey", exchange.getRequestHeaders().getFirst("Idempotency-Key")));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var client = new com.example.orderworkflow.order.orchestration.ForwardHttpClient(
                    URI.create("https://localhost:" + server.getAddress().getPort()),
                    INVENTORY_TOKEN, Duration.ofSeconds(5), HTTP.sslContext(), json);
            var orchestrator = new com.example.orderworkflow.order.orchestration.ForwardSagaOrchestrator(
                    sagas, persistence, client, client);
            var runner = new ForwardRunner(sagas, orchestrator, forwardProgress);
            var driver = driver(runner, jdbc);
            assertThat(driver.tick().slot()).isEqualTo(Slot.CLAIMED);
            var claimed = driver.held();
            assertThat(claimed.orderId()).isEqualTo(f.orderId());
            var claim = claimed.claim();
            var worker = Executors.newSingleThreadExecutor();
            try {
                var sending = worker.submit(driver::tick);
                assertThat(reserveEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(driver.tick().slot()).isEqualTo(Slot.BUSY);
                assertThat(runner.runOnce(claimed)).isEqualTo(Outcome.BUSY);
                assertThat(runner.claimNext(Duration.ofSeconds(30))).isEmpty();
                assertThat(decide(invocation(f, reserve, claim, "tx-forward-fixture", INVENTORY, null)).decision())
                        .isEqualTo("ACCEPTED");
                assertThat(persistence.findCurrentAttempt(f.orderId()).orElseThrow().attemptId()).isNull();
                releaseReserve.countDown();
                assertThat(sending.get(10, TimeUnit.SECONDS).action()).isEqualTo(Outcome.OBSERVED);
            } finally {
                releaseReserve.countDown();
                worker.shutdownNow();
            }
            assertThat(driver.tick().slot()).isEqualTo(Slot.WAITING_EVIDENCE);
            assertThat(runner.runOnce(claimed)).isEqualTo(Outcome.WAITING);
            // Make the step eligible for legacy retry so the first-SEND guard is decisive.
            scheduleRetry(stepId, claim);
            assertThat(sagas.findRetryable(1000)).anyMatch(step -> step.stepId().equals(stepId));
            assertThat(runner.runOnce(claimed)).isEqualTo(Outcome.WAITING);
            assertThat(driver.tick().slot()).isEqualTo(Slot.UNRESOLVED);
            assertThat(driver.held()).isEqualTo(claimed);
            assertThatThrownBy(() -> sagas.insertFirstForwardSend(stepId, claim.token(), claim.generation()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("no current dispatch right");
            assertThat(sagas.findAttempts(stepId)).hasSize(1);
            assertThat(forwardProgress.advance(f.orderId(), claim.token(), claim.generation(),
                    UUID.randomUUID())).isFalse();
            assertThat(persistence.findCurrentAttempt(f.orderId()).orElseThrow().attemptId()).isNull();
            UUID verified = acceptForwardEvidence(f, reserve, INVENTORY, null, f.reservation(), "RESERVED",
                    json.createObjectNode().put("reservationId", f.reservation()).put("orderId", f.orderId())
                            .put("status", "RESERVED").put("reservedAt", Instant.now().toString()).putNull("reasonCode"));
            assertThat(forwardProgress.advance(f.orderId(), UUID.randomUUID(), claim.generation(), verified))
                    .isFalse();
            assertThat(driver.tick().action()).isEqualTo(Outcome.ADVANCED);
            var current = persistence.findCurrentAttempt(f.orderId()).orElseThrow();
            assertThat(current.attemptId()).isNotNull();
            var capture = forwardIntent(f, "CAPTURE");
            UUID captureStep = step(capture);
            var stale = new Claim(UUID.randomUUID(), claim.generation(), claim.leaseUntil());
            assertThatThrownBy(() -> orchestrator.dispatch(captureStep, stale)).isInstanceOf(IllegalStateException.class);
            assertThat(sagas.findAttempts(captureStep)).isEmpty();
            assertThat(driver.tick().action()).isEqualTo(lostResponses ? Outcome.UNRESOLVED : Outcome.OBSERVED);
            assertThat(driver.tick().slot()).isEqualTo(lostResponses ? Slot.UNRESOLVED : Slot.WAITING_EVIDENCE);
            assertThat(persistence.findCurrentAttempt(f.orderId()).orElseThrow().attemptId()).isEqualTo(current.attemptId());
            assertThat(sagas.findAttempts(captureStep)).hasSize(1);
            acceptForwardEvidence(f, capture, PAYMENT, current.attemptId(), null, "IN_PROGRESS",
                    captureResult(null, false).put("paymentId", "PAY-" + f.orderId()));
            assertThat(driver.tick().slot()).isEqualTo(Slot.UNRESOLVED);
            assertThat(persistence.findCurrentAttempt(f.orderId()).orElseThrow().attemptId()).isEqualTo(current.attemptId());
            assertThat(sagas.findAttempts(captureStep)).hasSize(1);
            acceptForwardEvidence(f, capture, PAYMENT, current.attemptId(), null, "SUCCEEDED",
                    captureResult("POSTED", false).put("paymentId", "PAY-" + f.orderId()), 2);
            assertThat(driver.tick().action()).isEqualTo(Outcome.ADVANCED);
            assertThat(machine.confirm(f.orderId(), claim.token(), claim.generation()))
                    .isEqualTo(OrderStateMachine.Transition.REJECTED);
            var commit = forwardIntent(f, "COMMIT");
            assertThat(driver.tick().action()).isEqualTo(lostResponses ? Outcome.UNRESOLVED : Outcome.OBSERVED);
            assertThat(driver.tick().slot()).isEqualTo(lostResponses ? Slot.UNRESOLVED : Slot.WAITING_EVIDENCE);
            assertThat(sagas.findAttempts(step(commit))).hasSize(1);
            if (lostResponses) {
                assertThat(machine.confirm(f.orderId(), claim.token(), claim.generation()))
                        .isEqualTo(OrderStateMachine.Transition.REJECTED);
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM orders o JOIN payment_obligations p USING(order_id)
                        JOIN sagas s USING(order_id)
                        WHERE o.order_id=? AND o.status='PENDING' AND s.status='RUNNING'
                          AND p.successful_attempt_id=? AND p.status='SATISFIED' AND p.closed_at IS NULL
                          AND NOT EXISTS (SELECT 1 FROM outbox_events WHERE aggregate_id=o.order_id)
                          AND NOT EXISTS (SELECT 1 FROM saga_obligations b WHERE b.order_id=o.order_id
                                          AND b.status='CLOSED')
                        """, Integer.class, f.orderId(), current.attemptId())).isOne();
                assertThat(sagas.findAttempts(captureStep)).hasSize(1);
            }
            var commitResult = json.createObjectNode().put("commitId", json.readTree(commit.payload()).get("commitId").asText());
            acceptForwardEvidence(f, commit, INVENTORY, null, f.reservation(), "COMMITTED",
                    commitResult);
            if (expireBeforeConfirm) {
                jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
            }
            var finalTick = driver.tick();
            assertThat(finalTick.slot()).isEqualTo(expireBeforeConfirm ? Slot.TTL_EXPIRED : Slot.TERMINAL);
            assertThat(finalTick.action()).isEqualTo(expireBeforeConfirm ? null : Outcome.ADVANCED);
            assertThat(driver.held()).isNull();
            assertThat(driver.tick().slot()).isEqualTo(Slot.EMPTY);
            assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE order_id=?", String.class, f.orderId()))
                    .isEqualTo(expireBeforeConfirm ? "PENDING" : "CONFIRMED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id=?",
                    Integer.class, f.orderId())).isEqualTo(expireBeforeConfirm ? 0 : 1);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"oversized", "delayed", "incomplete", "malformed",
            "extra-field", "offset-time", "redirect", "not-found", "lost"})
    void forwardTransportCannotResolveAnUntrustedResponse(String scenario) throws Exception {
        var f = order();
        var reserve = canonicalIntent(f, "RESERVE", Map.of("reservationId", f.reservation(), "storeId", "store",
                "items", java.util.List.of(Map.of("sku", "SKU-1", "quantity", 1))));
        assertThat(persistence.insertIntent(f.orderId(), f.claim().token(), f.claim().generation(), reserve)).isTrue();
        UUID stepId = step(reserve);
        var server = proofServer();
        var releasesBody = new CountDownLatch(1);
        var sentPartialBody = new CountDownLatch(1);
        var redirects = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/forward-redirect", exchange -> {
            redirects.incrementAndGet();
            exchange.close();
        });
        server.createContext("/internal/v1/reservations", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                var response = json.createObjectNode().put("orderId", f.orderId()).put("reservationId", f.reservation())
                        .put("status", "RESERVED").put("reservedAt", "2026-12-05T06:00:00Z").putNull("reasonCode");
                switch (scenario) {
                    case "lost" -> { return; }
                    case "redirect" -> {
                        exchange.getResponseHeaders().set("Location", "/forward-redirect");
                        exchange.sendResponseHeaders(307, -1);
                        return;
                    }
                    case "not-found" -> {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    case "delayed", "incomplete" -> {
                        exchange.sendResponseHeaders(200, 128);
                        exchange.getResponseBody().write('{');
                        exchange.getResponseBody().flush();
                        sentPartialBody.countDown();
                        if ("delayed".equals(scenario)) {
                            try {
                                releasesBody.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        return;
                    }
                    case "offset-time" -> response.put("reservedAt", "2026-12-05T13:00:00+07:00");
                    case "extra-field" -> response.put("extra", true);
                    default -> { }
                }
                byte[] body = switch (scenario) {
                    case "oversized" -> new byte[2048];
                    case "malformed" -> new byte[] {'{'};
                    default -> json.writeValueAsBytes(response);
                };
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var client = new com.example.orderworkflow.order.orchestration.ForwardHttpClient(
                    URI.create("https://localhost:" + server.getAddress().getPort()), INVENTORY_TOKEN,
                    Duration.ofSeconds(2), 512, HTTP.sslContext(), json);
            var orchestrator = new com.example.orderworkflow.order.orchestration.ForwardSagaOrchestrator(
                    sagas, persistence, client, client);
            new TransactionTemplate(transactions).executeWithoutResult(tx ->
                    assertThatThrownBy(() -> orchestrator.dispatch(stepId, f.claim()))
                            .isInstanceOf(IllegalStateException.class));
            assertThat(sagas.findAttempts(stepId)).isEmpty();

            switch (scenario) {
                case "redirect" -> assertThat(orchestrator.dispatch(stepId, f.claim()).httpStatus()).isEqualTo(307);
                case "not-found" -> assertThat(orchestrator.dispatch(stepId, f.claim()).httpStatus()).isEqualTo(404);
                case "delayed" -> {
                    assertThatThrownBy(() -> orchestrator.dispatch(stepId, f.claim()))
                            .isInstanceOf(java.net.http.HttpTimeoutException.class);
                    assertThat(sentPartialBody.getCount()).isZero();
                }
                default -> assertThatThrownBy(() -> orchestrator.dispatch(stepId, f.claim()))
                        .isInstanceOf(java.io.IOException.class);
            }
            assertThat(redirects.get()).isZero();
            assertThat(sagas.findStep(stepId).orElseThrow().status()).isEqualTo("UNKNOWN");
            assertThat(sagas.findAttempts(stepId)).singleElement().satisfies(send ->
                    assertThat(send.outcome()).isEqualTo("UNKNOWN"));
            assertThat(persistence.findCurrentAttempt(f.orderId()).orElseThrow().attemptId()).isNull();
        } finally {
            releasesBody.countDown();
            server.stop(0);
        }
    }

    private UUID acceptForwardEvidence(Fixture f, Intent intent, String source, UUID attempt,
            String resource, String status, ObjectNode result) throws Exception {
        return acceptForwardEvidence(f, intent, source, attempt, resource, status, result, 1);
    }

    private UUID acceptForwardEvidence(Fixture f, Intent intent, String source, UUID attempt,
            String resource, String status, ObjectNode result, long version) throws Exception {
        String wireId = "forward-" + UUID.randomUUID();
        var body = envelope(f, intent, wireId, source, attempt, resource, status, version);
        String service = INVENTORY.equals(source) ? "inventory" : "payment";
        String token = INVENTORY.equals(source) ? INVENTORY_TOKEN : PAYMENT_TOKEN;
        String path = proofPath(intent, version);
        PROOFS.put(path, new ProofReply(200, proof(f, intent, wireId, source, attempt, resource, status, version, result),
                service, 0));
        try {
            assertThat(postEvidence(body, token).statusCode()).isEqualTo(202);
            return storedEvidenceId(source, wireId);
        } finally {
            PROOFS.remove(path);
        }
    }

    @ParameterizedTest
    @CsvSource({"FAILED,true,PENDING", "FAILED,false,COMPENSATING", "IN_PROGRESS,false,PENDING",
            "UNKNOWN,false,PENDING"})
    void forwardFailureBranchRequiresFinalNonRetryableNoDebit(String result, boolean retryable, String orderStatus)
            throws Exception {
        var f = order();
        jdbc.update("UPDATE users SET roles=ARRAY['CUSTOMER'] WHERE principal_id=?", f.owner());
        var capture = capture(f, true);
        send(step(capture.intent()), f.claim());
        if ("UNKNOWN".equals(result)) {
            jdbc.update("UPDATE payment_attempts SET status='UNKNOWN' WHERE attempt_id=?", capture.attempt());
        } else {
            String debit = "FAILED".equals(result) ? "NO_DEBIT" : null;
            UUID proof = acceptForwardEvidence(f, capture.intent(), PAYMENT, capture.attempt(), null, result,
                    captureResult(debit, retryable).put("paymentId", "PAY-" + f.orderId()));
            assertThat(forwardProgress.advance(f.orderId(), UUID.randomUUID(), f.claim().generation(), proof)).isFalse();
            assertThat(forwardProgress.advance(f.orderId(), f.claim().token(), f.claim().generation(), proof))
                    .isEqualTo("COMPENSATING".equals(orderStatus));
        }
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE order_id=?", String.class, f.orderId()))
                .isEqualTo(orderStatus);
        assertThat(persistence.retryEligibility(f.orderId(), f.owner()).canRetryPayment())
                .isEqualTo("FAILED".equals(result) && retryable);
        var read = orders.get(f.orderId(), customer(f));
        assertThat(read.canRetryPayment()).isEqualTo("FAILED".equals(result) && retryable);
        assertThat(read.retryReason()).isEqualTo("FAILED".equals(result) ? null : "ATTEMPT_ALREADY_OPEN");
        assertThat(machine.confirm(f.orderId(), f.claim().token(), f.claim().generation()))
                .isEqualTo(OrderStateMachine.Transition.REJECTED);
        assertThat(machine.fail(f.orderId(), f.claim().token(), f.claim().generation()))
                .isEqualTo(OrderStateMachine.Transition.REJECTED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id=?",
                Integer.class, f.orderId())).isZero();
        if (Set.of("UNKNOWN", "IN_PROGRESS").contains(result)) {
            jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
            var ttl = machine.claimExpired(f.orderId(), f.claim().token(), f.claim().generation());
            if ("UNKNOWN".equals(result)) assertThat(ttl).isNull();
            else assertThat(ttl).isNotNull();
            assertThat(machine.startCompensation(f.orderId(), f.claim().token(), f.claim().generation(), "PAYMENT_FAILED"))
                    .isEqualTo(OrderStateMachine.Transition.REJECTED);
            assertThat(machine.expire(f.orderId(), f.claim().token(), f.claim().generation()))
                    .isEqualTo(OrderStateMachine.Transition.REJECTED);
        }
    }

    private Intent forwardIntent(Fixture fixture, String operation) {
        return jdbc.queryForObject("""
                SELECT i.* FROM saga_intents i JOIN sagas s USING(saga_id)
                WHERE s.order_id=? AND i.operation=?
                """, (rs, n) -> new Intent(rs.getObject("intent_id", UUID.class), operation,
                rs.getObject("command_id", UUID.class), rs.getString("idempotency_key"),
                rs.getString("request_payload"), rs.getString("payload_hash"), rs.getString("hash_schema_version")),
                fixture.orderId(), operation);
    }

    private OrderPrincipal customer(Fixture f) {
        var principal = org.mockito.Mockito.mock(OrderPrincipal.class);
        org.mockito.Mockito.when(principal.principalId()).thenReturn(f.owner());
        org.mockito.Mockito.when(principal.roles()).thenReturn(java.util.List.of("CUSTOMER"));
        return principal;
    }

    @Autowired org.springframework.security.crypto.password.PasswordEncoder encoder;

    @Test
    void verifiedRetryIsOwnerOnlyWhileAttemptOutcomeIsShared() throws Exception {
        var f = retryableFailure();
        String password = UUID.randomUUID().toString();
        var hash = encoder.encode(password);
        jdbc.update("UPDATE users SET password_hash=? WHERE principal_id=?", hash, f.owner());
        jdbc.update("""
                INSERT INTO users(principal_id,username,password_hash,roles,status)
                VALUES ('OP-1','reader',?,ARRAY['OPERATOR',?],'ACTIVE')
                """, hash, "ORDER_READ:" + f.orderId());
        var http = new org.springframework.boot.test.web.client.TestRestTemplate();
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory(HTTP));
        http.getRestTemplate().setUriTemplateHandler(new org.springframework.web.util.DefaultUriBuilderFactory(uri("").toString()));
        var owner = OrderIntegrationTests.login(http, f.owner(), password);
        var operator = OrderIntegrationTests.login(http, "reader", password);
        var path = "/api/v1/orders/" + f.orderId();
        var mine = http.exchange(path, org.springframework.http.HttpMethod.GET,
                new org.springframework.http.HttpEntity<>(owner), ObjectNode.class).getBody();
        var theirs = http.exchange(path, org.springframework.http.HttpMethod.GET,
                new org.springframework.http.HttpEntity<>(operator), ObjectNode.class).getBody();
        assertThat(mine.required("canRetryPayment").asBoolean()).isTrue();
        assertThat(theirs.required("canRetryPayment").asBoolean()).isFalse();
        assertThat(theirs.required("retryReason").isNull()).isTrue();
        assertThat(theirs.at("/attempts/0/retryable").asBoolean()).isTrue();
        assertThat(mine.put("canRetryPayment", false)).isEqualTo(theirs);
    }

    private Fixture retryableFailure() throws Exception {
        var f = order();
        jdbc.update("UPDATE users SET roles=ARRAY['CUSTOMER'] WHERE principal_id=?", f.owner());
        var old = capture(f, true);
        send(step(old.intent()), f.claim());
        var failedId = UUID.randomUUID();
        var failed = envelope(f, old.intent(), failedId.toString(), PAYMENT, old.attempt(), null, "FAILED", 1);
        intake(failed, old.intent(), captureResult("NO_DEBIT", true).put("paymentId", "PAY-" + f.orderId()));
        UUID persistedEvidence = jdbc.queryForObject("""
                SELECT evidence_id FROM verified_evidence WHERE order_id=? AND intent_id=? AND status='FAILED'
                """, UUID.class, f.orderId(), old.intent().id());
        assertThat(persistence.applyCaptureEvidence(f.orderId(), f.claim().token(), f.claim().generation(),
                persistedEvidence)).isTrue();
        assertThat(persistence.retryEligibility(f.orderId(), f.owner()).canRetryPayment()).isTrue();

        return f;
    }

    @ParameterizedTest
    @CsvSource({"expired,410", "closed,409", "cancelled,409", "missing,409", "inconsistent,409"})
    void advisoryReadAndLockedAuthorizationRecheckTheSameGuards(String change, int status) throws Exception {
        var f = retryableFailure();
        var principal = customer(f);
        var eligible = orders.get(f.orderId(), principal);
        assertThat(eligible.canRetryPayment()).isTrue();
        assertThat(eligible.retryReason()).isNull();
        switch (change) {
            case "expired" -> jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
            case "closed" -> jdbc.update("UPDATE sagas SET forward_dispatch_open=false WHERE order_id=?", f.orderId());
            case "cancelled" -> {
                var cancel = intent(f, f.claim(), "CANCEL", Map.of());
                assertThat(persistence.recordVerifiedEvidence(f.orderId(), new Evidence(UUID.randomUUID(), cancel.id(),
                        cancel.commandId(), null, f.orderId(), INVENTORY, "CANCEL", f.orderId(), "1",
                        "CANCELLATION_RECORDED", "{\"reservationStatus\":\"RELEASED\"}", cancel.hash(), "d".repeat(64),
                        "canonical-v1", null, null, null, Instant.now()))).isTrue();
            }
            case "missing" -> jdbc.update("DELETE FROM verified_evidence WHERE order_id=? AND operation='CAPTURE'",
                    f.orderId());
            case "inconsistent" -> jdbc.update("""
                    UPDATE verified_evidence SET command_payload_hash=repeat('f',64)
                    WHERE order_id=? AND operation='CAPTURE'
                    """, f.orderId());
            default -> throw new AssertionError(change);
        }
        var denied = orders.get(f.orderId(), principal);
        assertThat(denied.canRetryPayment()).isFalse();
        assertThat(denied.retryReason()).isNull();
        assertThatThrownBy(() -> attemptAuthorization.authorize(principal, f.orderId(), "fresh", "MOCK_BALANCE", "consent"))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(status));
        assertThat(orders.get(f.orderId(), principal)).isEqualTo(denied);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void manualAttemptCommitsReplayWithoutCreatingSendOrChangingClaim(boolean retainClaim) throws Exception {
        var f = retryableFailure();
        var principal = customer(f);
        var eligible = orders.get(f.orderId(), principal);
        assertThat(eligible.canRetryPayment()).isTrue();
        assertThat(eligible.retryReason()).isNull();
        var allowed = json.valueToTree(eligible);
        assertThat(allowed.path("canRetryPayment").isBoolean()).isTrue();
        assertThat(allowed.path("canRetryPayment").booleanValue()).isTrue();
        if (!retainClaim) {
            jdbc.update("UPDATE sagas SET claim_token=NULL,claimed_at=NULL,lease_until=NULL WHERE order_id=?",
                    f.orderId());
        }
        var beforeClaim = jdbc.queryForMap("""
                SELECT claim_token,claimed_at,lease_until,generation FROM sagas WHERE order_id=?
                """, f.orderId());
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        Map.Entry<String, ObjectNode> accepted;
        try {
            var requests = new java.util.ArrayList<java.util.concurrent.Future<Map.Entry<String, ObjectNode>>>();
            for (String key : java.util.List.of("first", "second")) {
                requests.add(workers.submit(() -> {
                    start.await();
                    try {
                        return Map.entry(key, attemptAuthorization.authorize(principal, f.orderId(), key,
                                "MOCK_BALANCE", "consent"));
                    } catch (OrderException conflict) {
                        assertThat(conflict.status()).isEqualTo(409);
                        return null;
                    }
                }));
            }
            start.countDown();
            var first = requests.get(0).get(10, TimeUnit.SECONDS);
            var second = requests.get(1).get(10, TimeUnit.SECONDS);
            assertThat((first == null) != (second == null)).isTrue();
            accepted = first == null ? second : first;
        } finally {
            workers.shutdownNow();
        }
        var snapshot = accepted.getValue();
        UUID next = UUID.fromString(snapshot.path("attemptId").asText());
        assertThat(snapshot.propertyStream().map(Map.Entry::getKey)).containsExactlyInAnyOrder(
                "orderId", "attemptId", "obligationId", "commandId", "status", "reasonCode", "amount", "currency", "acceptedAt");
        assertThat(jdbc.queryForMap("""
                SELECT claim_token,claimed_at,lease_until,generation FROM sagas WHERE order_id=?
                """, f.orderId())).isEqualTo(beforeClaim);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM saga_intents i JOIN payment_attempts a USING(intent_id)
                WHERE a.attempt_id=? AND i.status='AUTHORIZED' AND i.dispatch_generation IS NULL
                  AND i.dispatch_authorized_at IS NULL
                """, Integer.class, next)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM saga_attempts t JOIN saga_steps st USING(step_id)
                JOIN payment_attempts a USING(intent_id) WHERE a.attempt_id=? AND t.kind='SEND'
                """, Integer.class, next)).isZero();
        assertThat(persistence.retryEligibility(f.orderId(), f.owner()))
                .isEqualTo(new SagaPersistenceRepository.RetryEligibility(false, "ATTEMPT_ALREADY_OPEN"));
        var opened = orders.get(f.orderId(), principal);
        assertThat(opened.currentAttemptId()).isEqualTo(next);
        assertThat(opened.canRetryPayment()).isFalse();
        assertThat(opened.retryReason()).isEqualTo("ATTEMPT_ALREADY_OPEN");
        assertThatThrownBy(() -> attemptAuthorization.authorize(principal, f.orderId(), "another", "MOCK_BALANCE", "consent"))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(409));

        var other = order();
        UUID otherObligation = persistence.findCurrentAttempt(other.orderId()).orElseThrow().obligationId();
        assertThatThrownBy(() -> jdbc.update("""
                UPDATE order_payment_attempt_requests SET obligation_id=? WHERE attempt_id=?
                """, otherObligation, next)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                UPDATE order_payment_attempt_requests SET order_id=?,owner_principal_id=? WHERE attempt_id=?
                """, other.orderId(), other.owner(), next))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
        assertThat(attemptAuthorization.authorize(principal, f.orderId(), accepted.getKey(), "MOCK_BALANCE", "consent"))
                .isEqualTo(snapshot);
        assertThatThrownBy(() -> attemptAuthorization.authorize(principal, f.orderId(), accepted.getKey(), "MOCK_BALANCE", "different"))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        org.mockito.Mockito.when(principal.principalId()).thenReturn("other-owner");
        assertThatThrownBy(() -> attemptAuthorization.authorize(principal, f.orderId(), accepted.getKey(), "MOCK_BALANCE", "consent"))
                .isInstanceOfSatisfying(OrderException.class, error -> assertThat(error.status()).isEqualTo(403));
    }

    private static final String ATTEMPT_BODY = """
            {"paymentMethod":"MOCK_BALANCE","consentReference":"consent"}
            """;

    @Test
    void attemptHttpChecksSessionCsrfCurrentRoleAndOwnerBeforeReplay() throws Exception {
        var fixture = retryableFailure();
        var http = attemptClient();
        var owner = attemptLogin(http, fixture);
        var noCsrf = new HttpHeaders();
        noCsrf.putAll(owner);
        noCsrf.remove("X-CSRF-TOKEN");
        assertThat(attemptPost(http, fixture, new HttpHeaders(), "key", ATTEMPT_BODY).getStatusCode().value())
                .isEqualTo(401);
        assertThat(attemptPost(http, fixture, noCsrf, "key", ATTEMPT_BODY).getStatusCode().value()).isEqualTo(403);

        var accepted = attemptPost(http, fixture, owner, "key", ATTEMPT_BODY);
        assertThat(accepted.getStatusCode().value()).isEqualTo(202);
        var snapshot = accepted.getBody();
        assertThat(snapshot.propertyStream().map(Map.Entry::getKey)).containsExactlyInAnyOrder(
                "orderId", "obligationId", "attemptId", "commandId", "status", "reasonCode", "amount",
                "currency", "acceptedAt");
        assertThat(snapshot.path("orderId").asText()).isEqualTo(fixture.orderId());
        assertThat(snapshot.path("status").asText()).isEqualTo("NOT_STARTED");
        assertThat(snapshot.path("reasonCode").isNull()).isTrue();
        assertThat(snapshot.path("amount").asText()).isEqualTo("100.00");

        var other = order();
        jdbc.update("UPDATE users SET roles=ARRAY['CUSTOMER'] WHERE principal_id=?", other.owner());
        assertThat(attemptPost(http, fixture, attemptLogin(http, other), "key", ATTEMPT_BODY)
                .getStatusCode().value()).isEqualTo(403);

        var operator = order();
        jdbc.update("UPDATE users SET roles=ARRAY['OPERATOR',?] WHERE principal_id=?",
                "ORDER_READ:" + fixture.orderId(), operator.owner());
        assertThat(attemptPost(http, fixture, attemptLogin(http, operator), "key", ATTEMPT_BODY)
                .getStatusCode().value()).isEqualTo(403);

        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", fixture.orderId());
        var replay = attemptPost(http, fixture, owner, "key", ATTEMPT_BODY);
        assertThat(replay.getStatusCode().value()).isEqualTo(202);
        assertThat(replay.getBody()).isEqualTo(snapshot);
        assertThat(attemptPost(http, fixture, owner, "key", ATTEMPT_BODY.replace("consent\"", "other\""))
                .getStatusCode().value()).isEqualTo(409);
        jdbc.update("UPDATE users SET roles=ARRAY['OPERATOR'] WHERE principal_id=?", fixture.owner());
        assertThat(attemptPost(http, fixture, owner, "key", ATTEMPT_BODY).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void attemptHttpRejectsMalformedInputAndRechecksEligibility() throws Exception {
        var fixture = retryableFailure();
        var http = attemptClient();
        var owner = attemptLogin(http, fixture);
        for (String body : java.util.List.of("{}", "{bad", ATTEMPT_BODY.replace("}", ",\"amount\":1}"),
                ATTEMPT_BODY.replace("}", ",\"paymentMethod\":\"MOCK_BALANCE\"}"))) {
            assertThat(attemptPost(http, fixture, owner, "key", body).getStatusCode().value()).isEqualTo(400);
        }
        assertThat(attemptPost(http, fixture, owner, null, ATTEMPT_BODY).getStatusCode().value()).isEqualTo(400);
        assertThat(attemptPost(http, fixture, owner, "bad key", ATTEMPT_BODY).getStatusCode().value()).isEqualTo(400);
        var duplicate = new HttpHeaders();
        duplicate.putAll(owner);
        duplicate.add("Idempotency-Key", "other");
        assertThat(attemptPost(http, fixture, duplicate, "key", ATTEMPT_BODY).getStatusCode().value()).isEqualTo(400);
        assertThat(attemptPost(http, fixture, owner, "key", ATTEMPT_BODY.replace("consent\"", "other\""))
                .getStatusCode().value()).isEqualTo(403);
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", fixture.orderId());
        assertThat(attemptPost(http, fixture, owner, "key", ATTEMPT_BODY).getStatusCode().value()).isEqualTo(410);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"UNKNOWN", "IN_PROGRESS"})
    void attemptHttpRejectsUnresolvedCapture(String status) throws Exception {
        var fixture = order();
        jdbc.update("UPDATE users SET roles=ARRAY['CUSTOMER'] WHERE principal_id=?", fixture.owner());
        var capture = capture(fixture, true);
        jdbc.update("UPDATE payment_attempts SET status=? WHERE attempt_id=?", status, capture.attempt());
        var http = attemptClient();
        var owner = attemptLogin(http, fixture);
        assertThat(attemptPost(http, fixture, owner, "key", ATTEMPT_BODY).getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void attemptHttpRejectsUnpairedSurrogatesWithoutChangingDurableState() throws Exception {
        var fixture = retryableFailure();
        var http = attemptClient();
        var owner = attemptLogin(http, fixture);
        String consent = "consent-Đ-😀";
        jdbc.update("UPDATE orders SET payment_consent_reference=? WHERE order_id=?", consent, fixture.orderId());
        var valid = ATTEMPT_BODY.replace("consent\"", consent + "\"");

        var before = attemptHttpState(fixture);
        for (String surrogate : java.util.List.of("\\uD800", "\\uDC00")) {
            var rejected = attemptPost(http, fixture, owner, "unicode-key",
                    ATTEMPT_BODY.replace("consent\"", surrogate + "\""));
            assertThat(rejected.getStatusCode().value()).isEqualTo(400);
            assertThat(rejected.getBody().at("/error/code").asText()).isEqualTo("VALIDATION_ERROR");
            assertThat(attemptHttpState(fixture)).isEqualTo(before);
        }

        var accepted = attemptPost(http, fixture, owner, "unicode-key", valid);
        assertThat(accepted.getStatusCode().value()).isEqualTo(202);
        var after = attemptHttpState(fixture);
        var escaped = valid.replace("😀", "\\uD83D\\uDE00");
        var replay = attemptPost(http, fixture, owner, "unicode-key", escaped);
        assertThat(replay.getStatusCode().value()).isEqualTo(202);
        assertThat(replay.getBody()).isEqualTo(accepted.getBody());
        assertThat(attemptHttpState(fixture)).isEqualTo(after);
    }

    private Map<String, Object> attemptHttpState(Fixture fixture) {
        return jdbc.queryForMap("""
                SELECT
                    (SELECT jsonb_agg(to_jsonb(a) ORDER BY a.attempt_id)
                     FROM payment_attempts a JOIN payment_obligations p USING(obligation_id)
                     WHERE p.order_id=?) AS attempts,
                    (SELECT p.current_attempt_id FROM payment_obligations p WHERE p.order_id=?) AS current_attempt,
                    (SELECT jsonb_agg(to_jsonb(i) ORDER BY i.intent_id)
                     FROM saga_intents i JOIN sagas s USING(saga_id) WHERE s.order_id=?) AS intents,
                    (SELECT jsonb_agg(to_jsonb(r) ORDER BY r.attempt_id)
                     FROM order_payment_attempt_requests r WHERE r.order_id=?) AS replay
                """, fixture.orderId(), fixture.orderId(), fixture.orderId(), fixture.orderId());
    }

    @Test
    void attemptHttpSerializesRacingKeysAndRollsBackWhenReplayWriteFails() throws Exception {
        var fixture = retryableFailure();
        var http = attemptClient();
        var owner = attemptLogin(http, fixture);
        var before = persistence.findCurrentAttempt(fixture.orderId());
        jdbc.execute("ALTER TABLE order_payment_attempt_requests ADD CONSTRAINT attempt_http_reject "
                + "CHECK (idempotency_key <> 'test-rollback') NOT VALID");
        try {
            assertThat(attemptPost(http, fixture, owner, "test-rollback", ATTEMPT_BODY).getStatusCode().value())
                    .isEqualTo(503);
            assertThat(persistence.findCurrentAttempt(fixture.orderId())).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM saga_intents i JOIN sagas s USING(saga_id) "
                    + "WHERE s.order_id=? AND i.operation='CAPTURE'", Integer.class, fixture.orderId())).isOne();
        } finally {
            jdbc.execute("ALTER TABLE order_payment_attempt_requests DROP CONSTRAINT attempt_http_reject");
        }

        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> {
                start.await();
                return attemptPost(http, fixture, owner, "first", ATTEMPT_BODY).getStatusCode().value();
            });
            var second = workers.submit(() -> {
                start.await();
                return attemptPost(http, fixture, owner, "second", ATTEMPT_BODY).getStatusCode().value();
            });
            start.countDown();
            assertThat(java.util.List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(202, 409);
        } finally {
            workers.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_payment_attempt_requests WHERE order_id=?",
                Integer.class, fixture.orderId())).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM order_payment_attempt_requests r
                JOIN payment_attempts a USING(attempt_id) JOIN saga_intents i USING(intent_id)
                WHERE r.order_id=? AND i.status='AUTHORIZED' AND i.dispatch_authorized_at IS NULL
                  AND i.dispatch_generation IS NULL
                """, Integer.class, fixture.orderId())).isOne();
    }

    private org.springframework.boot.test.web.client.TestRestTemplate attemptClient() {
        var http = new org.springframework.boot.test.web.client.TestRestTemplate();
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory(HTTP));
        http.getRestTemplate().setUriTemplateHandler(new org.springframework.web.util.DefaultUriBuilderFactory(uri("").toString()));
        return http;
    }

    private HttpHeaders attemptLogin(org.springframework.boot.test.web.client.TestRestTemplate http, Fixture fixture) {
        String password = UUID.randomUUID().toString();
        jdbc.update("UPDATE users SET password_hash=? WHERE principal_id=?", encoder.encode(password), fixture.owner());
        return OrderIntegrationTests.login(http, fixture.owner(), password);
    }

    private ResponseEntity<ObjectNode> attemptPost(org.springframework.boot.test.web.client.TestRestTemplate http,
            Fixture fixture, HttpHeaders session, String key, String body) {
        var headers = new HttpHeaders();
        headers.putAll(session);
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        if (key != null) headers.add("Idempotency-Key", key);
        return http.exchange("/api/v1/orders/" + fixture.orderId() + "/payment-attempts", HttpMethod.POST,
                new HttpEntity<>(body, headers), ObjectNode.class);
    }

    @Autowired OrderService orderService;

    private ControlledForwardTestDriver driver(ForwardRunner runner, JdbcTemplate statusReads) {
        return new ControlledForwardTestDriver(runner, sagas, statusReads, transactions, Duration.ofMinutes(2));
    }

    private ForwardRunner runnerAt(com.sun.net.httpserver.HttpsServer server) {
        var client = new com.example.orderworkflow.order.orchestration.ForwardHttpClient(
                URI.create("https://localhost:" + server.getAddress().getPort()), INVENTORY_TOKEN,
                Duration.ofSeconds(5), HTTP.sslContext(), json);
        return new ForwardRunner(sagas, new com.example.orderworkflow.order.orchestration.ForwardSagaOrchestrator(
                sagas, persistence, client, client), forwardProgress);
    }

    // Each JUnit invocation owns its orders, but claimNext scans the entire test database.
    private final Set<String> fixtureOrders = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @AfterEach
    void retireForwardCandidates() {
        for (String id : fixtureOrders) {
            jdbc.update("UPDATE sagas SET forward_dispatch_open=false WHERE order_id=? AND forward_dispatch_open", id);
        }
    }

    private Fixture createForwardOrder() {
        var owner = "owner-" + UUID.randomUUID();
        var store = "store-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO users(principal_id,username,password_hash,roles,status)
                VALUES (?,?,?,ARRAY['CUSTOMER'],'ACTIVE')
                """, owner, owner, "fixture-only");
        jdbc.update("""
                INSERT INTO product_catalog(store_id,sku,product_name,unit_price,currency,active)
                VALUES (?,'SKU-1','Fixture',100,'VND',true)
                """, store);
        var principal = org.mockito.Mockito.mock(OrderPrincipal.class);
        org.mockito.Mockito.when(principal.principalId()).thenReturn(owner);
        org.mockito.Mockito.when(principal.roles()).thenReturn(java.util.List.of("CUSTOMER"));
        var result = orderService.create(new CreateOrderRequest(store,
                java.util.List.of(new ItemRequest("SKU-1", 1)), "MOCK_BALANCE", true), principal,
                UUID.randomUUID().toString(), "forward-fixture");
        assertThat(result.status()).isEqualTo(202);
        String orderId = result.body().path("orderId").asText();
        String reservation = jdbc.queryForObject("SELECT reservation_id FROM orders WHERE order_id=?", String.class, orderId);
        fixtureOrders.add(orderId);
        return new Fixture(orderId, reservation, owner, null);
    }

    @Test
    void controlledDriverDiscoversOnlyCommittedCreateAcrossRestart() {
        var runner = runnerAt(OWNER);
        var driver = driver(runner, jdbc);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var tx = new TransactionTemplate(transactions);
            tx.executeWithoutResult(status -> {
                createForwardOrder();
                assertTickFromAnotherThread(worker, driver, Slot.EMPTY);
                status.setRollbackOnly();
            });
            assertThat(driver.tick().slot()).isEqualTo(Slot.EMPTY);
            var order = tx.execute(status -> {
                var created = createForwardOrder();
                assertTickFromAnotherThread(worker, driver, Slot.EMPTY);
                return created;
            });
            var restarted = driver(runnerAt(OWNER), jdbc);
            assertThat(restarted.tick().slot()).isEqualTo(Slot.CLAIMED);
            assertThat(restarted.held().orderId()).isEqualTo(order.orderId());
            assertThat(driver(runnerAt(OWNER), jdbc).tick().slot()).isEqualTo(Slot.EMPTY);
            assertThat(restarted.tick().slot()).isEqualTo(Slot.UNRESOLVED);
            var intent = forwardIntent(order, "RESERVE");
            assertThat(sagas.findAttempts(step(intent))).hasSize(1);
            assertThat(driver(runnerAt(OWNER), jdbc).tick().slot()).isEqualTo(Slot.EMPTY);
            assertThat(sagas.findAttempts(step(intent))).hasSize(1);
            assertThat(forwardIntent(order, "RESERVE")).isEqualTo(intent);
            assertThat(persistence.findCurrentAttempt(order.orderId()).orElseThrow().attemptId()).isNull();
        } finally {
            worker.shutdownNow();
        }
    }

    private void assertTickFromAnotherThread(java.util.concurrent.ExecutorService worker,
            ControlledForwardTestDriver driver, Slot expected) {
        try {
            assertThat(worker.submit(driver::tick).get(5, TimeUnit.SECONDS).slot()).isEqualTo(expected);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new AssertionError(failure);
        }
    }

    @Test
    void waitingOrderOccupiesOnlySlotUntilPersistedLeaseExpires() {
        var a = createForwardOrder();
        var server = proofServer();
        server.createContext("/internal/v1/reservations", exchange -> {
            try (exchange) {
                var request = json.readTree(exchange.getRequestBody());
                var bytes = json.writeValueAsBytes(json.createObjectNode()
                        .put("orderId", request.path("orderId").asText())
                        .put("reservationId", request.path("reservationId").asText())
                        .put("status", "RESERVED").put("reservedAt", Instant.now().toString()).putNull("reasonCode"));
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var driver = driver(runnerAt(server), jdbc);
            assertThat(driver.tick().slot()).isEqualTo(Slot.CLAIMED);
            var first = driver.held();
            assertThat(first.orderId()).isEqualTo(a.orderId());
            assertThat(driver.tick().slot()).isEqualTo(Slot.WAITING_EVIDENCE);
            var b = createForwardOrder();
            assertThat(driver.tick().slot()).isEqualTo(Slot.WAITING_EVIDENCE);
            assertThat(driver.tick().slot()).isEqualTo(Slot.WAITING_EVIDENCE);
            assertThat(driver.held()).isEqualTo(first);
            assertThat(sagas.findAttempts(step(forwardIntent(b, "RESERVE")))).isEmpty();
            assertThat(jdbc.queryForObject("SELECT claim_token FROM sagas WHERE order_id=?", UUID.class, b.orderId()))
                    .isNull();
            jdbc.update("""
                    UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                     lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                    """, a.orderId());
            assertThat(driver.tick().slot()).isEqualTo(Slot.LEASE_EXPIRED);
            assertThat(driver.held()).isNull();
            assertThat(driver.tick().slot()).isEqualTo(Slot.CLAIMED);
            assertThat(driver.held().orderId()).isEqualTo(b.orderId());
            assertThat(driver.tick().slot()).isEqualTo(Slot.WAITING_EVIDENCE);
            assertThat(sagas.findAttempts(step(forwardIntent(a, "RESERVE")))).hasSize(1);
            assertThat(jdbc.queryForMap("SELECT generation,claim_token FROM sagas WHERE order_id=?", a.orderId()))
                    .containsEntry("generation", first.claim().generation()).containsEntry("claim_token", first.claim().token());
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @CsvSource({"generation,STALE", "displaced,DISPLACED", "read-failure,READ_FAILED"})
    void manualTickFailsClosedWhenPersistedAuthorityCannotBeUsed(String fault, Slot expected) {
        var order = createForwardOrder();
        var failRead = new java.util.concurrent.atomic.AtomicBoolean();
        var statusReads = new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            public <T> java.util.List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> mapper,
                    Object... arguments) {
                if (failRead.get()) execute("SELECT 1 / 0");
                return super.query(sql, mapper, arguments);
            }
        };
        var driver = driver(runnerAt(OWNER), statusReads);
        assertThat(driver.tick().slot()).isEqualTo(Slot.CLAIMED);
        var held = driver.held();
        switch (fault) {
            case "generation" -> jdbc.update("UPDATE sagas SET generation=generation+1 WHERE order_id=?", order.orderId());
            case "displaced" -> jdbc.update("UPDATE sagas SET forward_dispatch_open=false WHERE order_id=?", order.orderId());
            case "read-failure" -> failRead.set(true);
            default -> throw new IllegalArgumentException(fault);
        }
        assertThat(driver.tick().slot()).isEqualTo(expected);
        assertThat(driver.held()).isEqualTo(failRead.get() ? held : null);
        assertThat(sagas.findAttempts(step(forwardIntent(order, "RESERVE")))).isEmpty();
        if (failRead.get()) {
            failRead.set(false);
            assertThat(driver.tick().action()).isEqualTo(Outcome.UNRESOLVED);
            assertThat(driver.held()).isEqualTo(held);
        }
    }

    @Test
    void captureAuthorityAuthenticatesBeforeValidatingRequest() throws Exception {
        String path = "/internal/v1/saga/capture-attempt-authorities/not-a-uuid?unexpected=true";
        assertThat(authorityRequest(path, null, null).statusCode()).isEqualTo(401);
        assertThat(authorityRequest(path, INVENTORY_TOKEN, null).statusCode()).isEqualTo(403);
        assertThat(authorityRequest(path, PAYMENT_TOKEN, null).statusCode()).isEqualTo(400);
        var duplicateBearer = HttpRequest.newBuilder(uri(path)).GET()
                .header("Authorization", "Bearer " + PAYMENT_TOKEN)
                .header("Authorization", "Bearer " + PAYMENT_TOKEN).build();
        assertThat(HTTP.send(duplicateBearer, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
        String validPath = authorityPath(UUID.randomUUID());
        String command = UUID.randomUUID().toString();
        assertThat(authorityRequest(validPath, PAYMENT_TOKEN, command).statusCode()).isEqualTo(404);
        assertThat(authorityRequest(validPath + "?unexpected=true", PAYMENT_TOKEN, command).statusCode()).isEqualTo(400);
        for (String duplicate : java.util.List.of("X-Command-Id", "X-Correlation-Id", "Idempotency-Key")) {
            var invalid = authorityBuilder(validPath, PAYMENT_TOKEN, command)
                    .header(duplicate, command).GET().build();
            assertThat(HTTP.send(invalid, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);
        }
        var noCorrelation = HttpRequest.newBuilder(uri(validPath)).GET().header("Authorization", "Bearer " + PAYMENT_TOKEN)
                .header("X-Command-Id", command).build();
        assertThat(HTTP.send(noCorrelation, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);
        var body = authorityBuilder(validPath, PAYMENT_TOKEN, command)
                .method("GET", HttpRequest.BodyPublishers.ofString("{}")).build();
        assertThat(HTTP.send(body, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);
    }

    @Test
    void captureAuthorityReadsOnlyCommittedCurrentSendAndExactBinding() throws Exception {
        var f = authorityFixture();
        var capture = forwardIntent(f, "CAPTURE");
        var command = capture.commandId().toString();
        String path = authorityPath(capture.id());
        assertError(authorityRequest(path, PAYMENT_TOKEN, command), 409, "CAPTURE_AUTHORITY_DENIED");
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("""
                    UPDATE saga_intents SET status='DISPATCH_AUTHORIZED', dispatch_generation=?, dispatch_authorized_at=now()
                    WHERE intent_id=?
                    """, f.claim().generation(), capture.id());
            assertThat(uncheckedAuthorityRequest(path, command).statusCode()).isEqualTo(409);
            tx.setRollbackOnly();
        });

        send(step(capture), f.claim());
        var current = persistence.findCurrentAttempt(f.orderId()).orElseThrow();
        var before = authorityFootprint(capture.id());
        var accepted = authorityRequest(path, PAYMENT_TOKEN, command);
        assertThat(accepted.statusCode()).isEqualTo(200);
        var expected = json.createObjectNode().put("intentId", capture.id().toString()).put("commandId", command)
                .put("obligationId", current.obligationId().toString()).put("attemptId", current.attemptId().toString())
                .put("orderId", f.orderId()).put("ownerPrincipalId", f.owner()).put("ordinal", 1)
                .put("payloadHash", capture.hash());
        assertThat(json.readTree(accepted.body())).isEqualTo(expected);
        assertError(authorityRequest(path, PAYMENT_TOKEN, UUID.randomUUID().toString()), 409, "CAPTURE_AUTHORITY_DENIED");
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("UPDATE sagas SET forward_dispatch_open=false WHERE order_id=?", f.orderId());
            var stillCommitted = uncheckedAuthorityRequest(path, command);
            assertThat(stillCommitted.statusCode()).isEqualTo(200);
            tx.setRollbackOnly();
        });
        assertThat(authorityFootprint(capture.id())).isEqualTo(before);
        jdbc.update("UPDATE sagas SET forward_dispatch_open=false WHERE order_id=?", f.orderId());
        assertError(authorityRequest(path, PAYMENT_TOKEN, command), 409, "CAPTURE_AUTHORITY_DENIED");
    }

    @Test
    void captureAuthorityFailsClosedOnInconsistentRowsAndDatabaseTimeout() throws Exception {
        var f = authorityFixture();
        var capture = forwardIntent(f, "CAPTURE");
        String path = authorityPath(capture.id());
        String command = capture.commandId().toString();
        send(step(capture), f.claim());
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.execute("LOCK TABLE saga_intents IN ACCESS EXCLUSIVE MODE");
            // The lock is released only after this request returns, so success requires a bounded DB failure.
            assertThat(uncheckedAuthorityRequest(path, command).statusCode()).isEqualTo(503);
        });
        assertThat(authorityRequest(path, PAYMENT_TOKEN, command).statusCode()).isEqualTo(200);
        jdbc.update("UPDATE payment_attempts SET amount=amount+1 WHERE intent_id=?", capture.id());
        assertError(authorityRequest(path, PAYMENT_TOKEN, command), 503, "SERVICE_UNAVAILABLE");
        jdbc.update("UPDATE payment_attempts SET amount=amount-1 WHERE intent_id=?", capture.id());
        jdbc.update("DELETE FROM saga_attempts WHERE step_id=?", step(capture));
        assertError(authorityRequest(path, PAYMENT_TOKEN, command), 503, "SERVICE_UNAVAILABLE");
    }

    private Fixture authorityFixture() throws Exception {
        var created = createForwardOrder();
        var claim = persistence.initialClaim(created.orderId(), Duration.ofMinutes(2)).orElseThrow();
        var f = new Fixture(created.orderId(), created.reservation(), created.owner(), claim);
        var reserve = forwardIntent(f, "RESERVE");
        send(step(reserve), claim);
        UUID proof = acceptForwardEvidence(f, reserve, INVENTORY, null, f.reservation(), "RESERVED",
                json.createObjectNode().put("orderId", f.orderId()).put("reservationId", f.reservation())
                        .put("status", "RESERVED").put("reservedAt", Instant.now().toString()).putNull("reasonCode"));
        assertThat(forwardProgress.advance(f.orderId(), claim.token(), claim.generation(), proof)).isTrue();
        return f;
    }

    private Map<String, Object> authorityFootprint(UUID intent) {
        return jdbc.queryForMap("""
                SELECT to_jsonb(i)::text AS binding, to_jsonb(s)::text AS saga, to_jsonb(a)::text AS attempt,
                  (SELECT count(*) FROM saga_audit WHERE saga_id=s.saga_id) AS audit_count,
                  (SELECT count(*) FROM gate_invocations WHERE intent_id=i.intent_id) AS gate_count,
                  (SELECT count(*) FROM saga_attempts sa JOIN saga_steps st USING(step_id)
                    WHERE st.intent_id=i.intent_id) AS send_count
                FROM saga_intents i JOIN sagas s USING(saga_id) JOIN payment_attempts a ON a.intent_id=i.intent_id
                WHERE i.intent_id=?
                """, intent);
    }

    private String authorityPath(UUID intent) {
        return "/internal/v1/saga/capture-attempt-authorities/" + intent;
    }

    private HttpRequest.Builder authorityBuilder(String path, String token, String command) {
        var request = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(5))
                .header("X-Correlation-Id", "capture-authority-fixture");
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (command != null) request.header("X-Command-Id", command);
        return request;
    }

    private HttpResponse<String> authorityRequest(String path, String token, String command) throws Exception {
        return HTTP.send(authorityBuilder(path, token, command).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> uncheckedAuthorityRequest(String path, String command) {
        try {
            return authorityRequest(path, PAYMENT_TOKEN, command);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private record Fixture(String orderId, String reservation, String owner, Claim claim) {}
    private record Capture(Intent intent, UUID attempt, UUID obligation) {}

    private Fixture order() {
        String id = "ord-" + UUID.randomUUID();
        String owner = "user-" + UUID.randomUUID();
        String reservation = "res-" + UUID.randomUUID();
        jdbc.update("INSERT INTO users(principal_id,username,password_hash,status) VALUES (?,?,?,'ACTIVE')",
                owner, owner, "unused-fixture-hash");
        jdbc.update("""
                INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
                    correlation_id,created_at,updated_at,expire_at,owner_principal_id,consent_status,
                    payment_method,payment_consent_at,payment_consent_reference)
                VALUES (?,?,?,'store',100,'VND',?,'corr',clock_timestamp(),clock_timestamp(),
                    clock_timestamp()+interval '5 minutes',?,'VERIFIED','MOCK_ACCOUNT',clock_timestamp(),'consent')
                """, id, owner, owner, reservation, owner);
        jdbc.update("""
                INSERT INTO sagas(saga_id,order_id,status,branch,current_operation,generation,forward_dispatch_open)
                VALUES (?,?,'RUNNING','SUCCESS','RESERVE',6,true)
                """, UUID.randomUUID(), id);
        fixtureOrders.add(id);
        return new Fixture(id, reservation, owner, persistence.initialClaim(id, Duration.ofSeconds(30)).orElseThrow());
    }

    private Capture capture(Fixture f) throws Exception {
        return capture(f, false);
    }

    @Test
    void committedCaptureDiscovery() throws Exception {
        var f = order();
        var c = capture(f, true, true);
        var id = step(c.intent());
        assertThat(ClosureDiscoveryProbe.lane(jdbc, id)).isNull();
        send(id, f.claim());
        assertThat(ClosureDiscoveryProbe.lane(jdbc, id)).isNull();
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
        assertThat(jdbc.queryForObject("SELECT status FROM payment_attempts WHERE attempt_id=?",
                String.class, c.attempt())).isEqualTo("NOT_STARTED");
        assertThat(ClosureDiscoveryProbe.lane(jdbc, id)).isEqualTo("ADMIT");
        assertThat(machine.claimExpired(f.orderId(), f.claim().token(), f.claim().generation())).isNull();
        for (var status : java.util.List.of("IN_PROGRESS", "UNKNOWN")) {
            jdbc.update("UPDATE payment_attempts SET status=? WHERE attempt_id=?", status, c.attempt());
            assertThat(ClosureDiscoveryProbe.lane(jdbc, id)).isEqualTo(status.equals("UNKNOWN") ? "ADMIT" : null);
        }
        assertThat(sagas.findAttempts(id)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id=?",
                Integer.class, f.orderId())).isZero();
    }

    @Test
    void pristineCaptureExcluded() throws Exception {
        var f = order();
        var id = step(capture(f, true, true).intent());
        jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?", f.orderId());
        assertThat(ClosureDiscoveryProbe.lane(jdbc, id)).isNull();
        assertThat(sagas.findAttempts(id)).isEmpty();
    }

    private Capture capture(Fixture f, boolean canonical) throws Exception {
        return capture(f, canonical, false);
    }

    private Capture capture(Fixture f, boolean canonical, boolean paymentKey) throws Exception {
        var reserve = intent(f, f.claim(), "RESERVE", Map.of("reservationId", f.reservation()));
        assertThat(persistence.recordVerifiedEvidence(f.orderId(), new Evidence(UUID.randomUUID(), reserve.id(),
                reserve.commandId(), null, f.reservation(), INVENTORY, "RESERVE", f.reservation(), "1", "RESERVED",
                "{}", HASH, "c".repeat(64), "canonical-v1", null, null, null, Instant.now()))).isTrue();
        UUID attempt = UUID.randomUUID();
        UUID obligation = persistence.findCurrentAttempt(f.orderId()).orElseThrow().obligationId();
        var payload = Map.of("attemptId", attempt.toString(), "obligationId", obligation.toString(),
                "ownerPrincipalId", f.owner(), "amount", "100.00", "currency", "VND");
        var capture = canonical ? canonicalIntent(f, "CAPTURE", payload) : newIntent(f, "CAPTURE", payload);
        if (paymentKey) capture = new Intent(capture.id(), "CAPTURE", capture.commandId(),
                "payment:capture:" + obligation + ":" + attempt + ":v1", capture.payload(), capture.hash(), "canonical-v1");
        assertThat(persistence.insertCaptureAttempt(f.orderId(), f.claim().token(), f.claim().generation(),
                obligation, null, attempt, capture)).isTrue();
        return new Capture(capture, attempt, obligation);
    }

    private Intent intent(Fixture f, Claim claim, String operation, Map<String, String> fields) throws Exception {
        var intent = newIntent(f, operation, fields);
        assertThat(persistence.insertIntent(f.orderId(), claim.token(), claim.generation(), intent)).isTrue();
        return intent;
    }

    private Intent newIntent(Fixture f, String operation, Map<String, String> fields) throws Exception {
        var payload = new HashMap<>(fields);
        payload.put("orderId", f.orderId());
        return new Intent(UUID.randomUUID(), operation, UUID.randomUUID(), "key-" + UUID.randomUUID(),
                json.writeValueAsString(payload), HASH, "canonical-v1");
    }

    private Claim takeover(Fixture f) {
        jdbc.update("""
                UPDATE sagas SET claimed_at=clock_timestamp()-interval '2 seconds',
                    lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                """, f.orderId());
        return persistence.takeoverExpiredLease(f.orderId(), f.claim().generation(), Duration.ofSeconds(30)).orElseThrow();
    }

    private void scheduleRetry(UUID step, Claim claim) {
        assertThat(sagas.updateStep(step, "NOT_STARTED", "IN_PROGRESS", "TRANSIENT", "{}",
                Instant.now().minusSeconds(2), null, null, "retry", claim.token(), claim.generation())).isOne();
    }

    private UUID step(Intent intent) {
        return jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?", UUID.class, intent.id());
    }

    private UUID send(UUID step, Claim claim) {
        return sagas.insertAttempt(step, "SEND", claim.token(), claim.generation());
    }

    private boolean trySend(CountDownLatch start, UUID step, Claim claim) throws InterruptedException {
        start.await();
        try {
            send(step, claim);
            return true;
        } catch (IllegalStateException denied) {
            assertThat(denied).hasMessageContaining("no current dispatch right");
            return false;
        }
    }

    private int sendCount(UUID step) {
        return jdbc.queryForObject("SELECT attempt_count FROM saga_steps WHERE step_id=?", Integer.class, step);
    }

    private Invocation invocation(Fixture f, Intent intent, Claim claim, String transaction, String caller, UUID attempt) {
        return new Invocation(UUID.randomUUID(), f.orderId(), intent.id(), intent.operation(), intent.commandId(),
                transaction, attempt, intent.hash(), claim.token(), claim.generation(), caller);
    }

    private OrderGateAuthority.Decision decide(Invocation invocation) {
        return gate.decide(invocation.destinationService(), key(invocation), "order:123/Trace+!", invocation);
    }

    private static String key(Invocation invocation) {
        return "gate:" + invocation.intentId() + ":" + invocation.targetTransactionId() + ":v1";
    }
}
