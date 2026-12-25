package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orderworkflow.inventory.EvidenceHttpsFixture.Reply;
import com.example.orderworkflow.inventory.EvidenceHttpsFixture.Request;
import com.example.orderworkflow.inventory.api.InventoryDtos.Item;
import com.example.orderworkflow.inventory.api.InventoryDtos.ReserveRequest;
import com.example.orderworkflow.inventory.repository.InventoryClosureBindings;
import com.example.orderworkflow.inventory.repository.InventoryJournalProofs;
import com.example.orderworkflow.inventory.service.OrderGateClient.AcceptedDecision;
import com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.*;
import com.example.orderworkflow.inventory.service.InventoryCancelService;
import com.example.orderworkflow.inventory.service.InventoryException;
import com.example.orderworkflow.inventory.service.InventoryForwardService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** PG16 owner effects with a TLS decision fixture. No Order authority or scheduler. */
@Testcontainers
@AutoConfigureMockMvc
@ActiveProfiles("inventory-cancel-it")
@Import(InventoryCancelGateTests.Transport.class)
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false", "INVENTORY_CANONICAL_CANCEL_ENABLED=true",
        "inventory.evidence-delivery.fixture-enqueue-enabled=true", "INVENTORY_FORWARD_LOCK_TIMEOUT_MS=5000"})
class InventoryCancelOwnerTests {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16");
    private static final String TOKEN = "z".repeat(48);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> TABLES = List.of("inventory_order_guards","reservations","reservation_items",
            "inventory","inventory_operations","inventory_journal_proof_history","inventory_proof_versions",
            "inventory_evidence_delivery","inventory_closure_journal","inventory_closure_tombstones",
            "inventory_closure_proof_versions","inventory_closure_bindings");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
        p.add("INVENTORY_INTERNAL_ORDER_TOKEN", () -> TOKEN);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired InventoryCancelService cancels;
    @Autowired InventoryJournalProofs proofs;
    @Autowired InventoryForwardService forward;
    @Autowired EvidenceHttpsFixture https;
    @Autowired PlatformTransactionManager manager;
    @Autowired MockMvc http;

    @BeforeEach
    void reset() {
        https.requests.clear();
        https.replies.clear();
        /* Privileged reset of the disposable PG16 test container only. */
        jdbc.execute("""
                DO $$
                BEGIN
                    ALTER TABLE inventory_proof_versions
                        DISABLE TRIGGER inventory_proof_versions_immutable;
                    ALTER TABLE inventory_closure_proof_versions
                        DISABLE TRIGGER inventory_closure_proof_versions_immutable;
                    ALTER TABLE inventory_closure_bindings
                        DISABLE TRIGGER inventory_closure_binding_append_only;

                    TRUNCATE inventory_closure_tombstones,
                        inventory_closure_journal,
                        inventory_closure_proof_versions,
                        inventory_closure_bindings,
                        inventory_proof_versions,
                        inventory_evidence_delivery,
                        inventory_journal_proof_history,
                        inventory_operations,
                        reservation_items,
                        reservations,
                        inventory;

                    ALTER TABLE inventory_closure_bindings
                        ENABLE TRIGGER inventory_closure_binding_append_only;
                    ALTER TABLE inventory_closure_proof_versions
                        ENABLE TRIGGER inventory_closure_proof_versions_immutable;
                    ALTER TABLE inventory_proof_versions
                        ENABLE TRIGGER inventory_proof_versions_immutable;
                END;
                $$
                """);
        jdbc.update("DELETE FROM inventory_order_guards");
        jdbc.execute("""
                INSERT INTO inventory(product_id,sku,store_id,product_name,on_hand_quantity)
                VALUES(gen_random_uuid(),'SKU','STORE','Item',10)
                """);
    }

    private ObjectNode wire(String order) throws Exception {
        String command = UUID.randomUUID().toString();
        String intent = UUID.randomUUID().toString();
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                JSON.writeValueAsBytes(List.of("CANCEL",order,"EXPIRED",intent,command))));
        return JSON.createObjectNode().put("orderId",order).put("commandId",command).put("intentId",intent)
                .put("claimToken",UUID.randomUUID().toString()).put("generation",2).put("correlationId","trace")
                .put("reason","EXPIRED").put("payloadHash",hash);
    }

    private Cancel cancel(ObjectNode body) {
        String order = body.get("orderId").textValue();
        return ForwardInventoryEnvelope.validateCancel(body,body.get("commandId").textValue(),"trace",
                "inventory:cancel:" + order + ":v1",order);
    }

    private Reply reply(Request request, boolean accepted) {
        var body = request.body();
        var answer = JSON.createObjectNode().put("invocationId",body.required("invocationId").textValue())
                .put("decisionId",UUID.randomUUID().toString()).put("generation",body.required("generation").longValue())
                .put("decidedAt","2026-12-23T00:00:00Z").put("decision",accepted ? "ACCEPTED" : "DENIED");
        if (accepted) answer.putNull("reasonCode");
        else answer.put("reasonCode","STALE_GENERATION");
        return new Reply(200,answer.toString());
    }

    private void accept(String operation) {
        https.replies.add(r -> reply(r,operation.equals(r.body().required("operation").textValue())));
    }

    private CommandIdentity id(String op, String key) {
        return new CommandIdentity(op,"ORD","RES",UUID.randomUUID().toString(),UUID.randomUUID().toString(),
                key,"a".repeat(64),"canonical-v1");
    }

    private Fence fence() { return new Fence("trace",UUID.randomUUID(),1); }

    private JsonNode reserve(int quantity) {
        return forward.reserve(new Reserve(id("RESERVE","reserve:ORD:v1"),"b".repeat(64),
                new ReserveRequest("ORD","RES","STORE",List.of(new Item("SKU",quantity))),fence()));
    }

    private void reserved() {
        accept("RESERVE");
        reserve(3);
        stock(3,0);
    }

    private void stock(int reserved, int sold) {
        assertThat(jdbc.queryForObject("""
                SELECT on_hand_quantity=10 AND reserved_quantity=? AND sold_quantity=? AND other_commitments=0
                       AND on_hand_quantity-reserved_quantity-sold_quantity-other_commitments=10-?-? FROM inventory WHERE sku='SKU'
                """,Boolean.class,reserved,sold,reserved,sold)).isTrue();
    }

    private List<String> snapshot() {
        return TABLES.stream().map(table -> jdbc.queryForObject(
                "SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t))::text FROM " + table + " t",String.class)).toList();
    }

    private String history() {
        return jdbc.queryForObject("""
                SELECT jsonb_agg(to_jsonb(j)||jsonb_build_object('proof',to_jsonb(p),'version',to_jsonb(v))
                    ORDER BY j.operation)::text FROM inventory_operations j
                JOIN inventory_journal_proof_history p USING(operation_id)
                JOIN inventory_proof_versions v USING(evidence_id) WHERE j.operation<>'CANCEL'
                """,String.class);
    }

    private void exact(String order) {
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM inventory_operations j JOIN inventory_journal_proof_history p USING(operation_id)
                JOIN inventory_proof_versions v USING(evidence_id) JOIN inventory_evidence_delivery d USING(operation_id)
                WHERE j.order_id=? AND j.operation='CANCEL' AND p.cancel_order_id=j.order_id AND v.resource_id=j.order_id
                  AND j.reservation_id IS NOT DISTINCT FROM p.reservation_id AND p.observed_at=j.completed_at
                  AND p.resource_version=1 AND v.resource_version=1 AND d.state='PENDING' AND d.next_action='POST'
                """,Integer.class,order)).isOne();
    }

    @Test
    void authenticatedHttpCreatesTwoNullSnapshotsAndLateReserveCannotAllocate() throws Exception {
        for (String order : List.of("ORD","SECOND")) {
            var body = wire(order);
            accept("CANCEL");
            var response = http.perform(post("/internal/v1/orders/{id}/cancel",order).contentType("application/json")
                    .header("Authorization","Bearer " + TOKEN).header("X-Command-Id",body.get("commandId").asText())
                    .header("X-Correlation-Id","trace").header("Idempotency-Key","inventory:cancel:" + order + ":v1")
                    .content(body.toString())).andExpect(status().isOk()).andReturn().getResponse();
            var saved = JSON.readTree(response.getContentAsByteArray());
            assertThat(saved.required("reservationId").isNull()).isTrue();
            assertThat(saved.required("reservationStatus").asText()).isEqualTo("NOT_CREATED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations WHERE order_id=?",Integer.class,order)).isZero();
            exact(order);
            if (order.equals("ORD")) {
                accept("RESERVE");
                assertThat(reserve(3).required("reasonCode").asText()).isEqualTo("ORDER_ALREADY_RELEASED");
                stock(0,0);
            }
            var before = snapshot();
            assertThat(cancels.cancel(cancel(body))).isEqualTo(saved);
            assertThat(snapshot()).isEqualTo(before);
        }
        assertThat(https.requests).hasSize(3);
    }

    @Test
    void cancelWinsAndCommitCannotSellReleasedStock() throws Exception {
        reserved();

        var originalHistory = history();
        var cmd = cancel(wire("ORD"));

        var commit = new Commit(
                id("COMMIT","inventory:commit:ORD:RES:v1"),
                "COM",
                new Fence("trace",UUID.randomUUID(),2));

        race("CANCEL", () -> cancels.cancel(cmd), () ->
                assertThatThrownBy(() -> forward.commit(commit))
                        .isInstanceOfSatisfying(InventoryException.class,
                                e -> {
                                    assertThat(e.status()).isEqualTo(409);
                                    assertThat(e.code()).isEqualTo("RESERVATION_NOT_RESERVED");
                                }));

        stock(0,0);
        exact("ORD");

        assertThat(history()).isEqualTo(originalHistory);

        assertThat(jdbc.queryForObject("""
                SELECT cancellation_recorded
                FROM inventory_order_guards WHERE order_id='ORD'
                """,Boolean.class)).isTrue();

        assertThat(jdbc.queryForObject("""
                SELECT status FROM reservations
                WHERE reservation_id='RES'
                """,String.class)).isEqualTo("RELEASED");

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM inventory_operations
                WHERE operation='COMMIT'
                """,Integer.class)).isZero();

        assertThat(https.requests.stream()
                .map(r -> r.body().required("operation").asText()).toList())
                .containsExactly("RESERVE","CANCEL");

        var before = snapshot();

        assertThatThrownBy(() -> forward.commit(commit))
                .isInstanceOfSatisfying(InventoryException.class,
                        e -> assertThat(e.code()).isEqualTo("RESERVATION_NOT_RESERVED"));

        var replay = cancels.cancel(cmd);

        assertThat(replay.required("reservationStatus").asText())
                .isEqualTo("RELEASED");

        assertThat(replay.required("reservationId").asText())
                .isEqualTo("RES");

        assertThat(snapshot()).isEqualTo(before);
        assertThat(https.requests).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings={"RESERVE","RELEASE"})
    void cancelWinsAndDeniedContenderCannotMutate(String operation) throws Exception {
        boolean reserveRace = operation.equals("RESERVE");
        if (!reserveRace) reserved();

        var cmd = cancel(wire("ORD"));
        var originalHistory = history();

        var committed = new java.util.concurrent.atomic.AtomicReference<List<String>>();

        Supplier<?> contender = reserveRace
                ? () -> reserve(3)
                : () -> forward.release(new Release(
                        id("RELEASE","inventory:release:ORD:RES:v1"),fence()),true);

        race("CANCEL", () -> cancels.cancel(cmd), () -> {
            https.replies.add(r -> {
                assertThat(r.body().required("operation").asText())
                        .isEqualTo(operation);
                committed.set(snapshot());
                return reply(r,false);
            });

            assertThatThrownBy(() -> contender.get())
                    .isInstanceOfSatisfying(InventoryException.class,
                            e -> assertThat(e.code()).isEqualTo("GATE_DENIED"));
        });

        assertThat(committed.get()).isNotNull();
        assertThat(snapshot()).isEqualTo(committed.get());

        stock(0,0);
        exact("ORD");
        assertThat(history()).isEqualTo(originalHistory);

        assertThat(jdbc.queryForObject("""
                SELECT cancellation_recorded
                FROM inventory_order_guards WHERE order_id='ORD'
                """,Boolean.class)).isTrue();

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM inventory_operations
                WHERE operation=?
                """,Integer.class,operation)).isZero();

        var beforeReplay = snapshot();
        var result = cancels.cancel(cmd);

        assertThat(result.required("reservationStatus").asText())
                .isEqualTo(reserveRace ? "NOT_CREATED" : "RELEASED");

        if (reserveRace) {
            assertThat(result.required("reservationId").isNull()).isTrue();
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM reservations",Integer.class)).isZero();
        } else {
            assertThat(result.required("reservationId").asText()).isEqualTo("RES");
            assertThat(jdbc.queryForObject(
                    "SELECT status FROM reservations WHERE reservation_id='RES'",
                    String.class)).isEqualTo("RELEASED");
        }

        assertThat(snapshot()).isEqualTo(beforeReplay);

        assertThat(https.requests.stream()
                .map(r -> r.body().required("operation").asText()).toList())
                .containsExactlyElementsOf(reserveRace
                        ? List.of("CANCEL","RESERVE")
                        : List.of("RESERVE","CANCEL","RELEASE"));
    }

    @ParameterizedTest
    @ValueSource(strings={"REJECTED","RELEASED","COMMITTED"})
    void historicalOutcomesKeepStockAndOriginalProofs(String state) throws Exception {
        accept("RESERVE");
        reserve(state.equals("REJECTED") ? 11 : 3);
        if (state.equals("RELEASED")) {
            accept("RELEASE");
            forward.release(new Release(id("RELEASE","inventory:release:ORD:RES:v1"),fence()),true);
        }
        if (state.equals("COMMITTED")) {
            accept("COMMIT");
            forward.commit(new Commit(id("COMMIT","inventory:commit:ORD:RES:v1"),"COM",fence()));
        }
        var original = history();
        var cmd = cancel(wire("ORD"));
        if (state.equals("COMMITTED")) {
            var before = snapshot();
            int calls = https.requests.size();
            assertThatThrownBy(() -> cancels.cancel(cmd)).isInstanceOfSatisfying(InventoryException.class,
                    e -> assertThat(e.code()).isEqualTo("RESERVATION_COMMITTED"));
            assertThat(https.requests).hasSize(calls);
            assertThat(snapshot()).isEqualTo(before);
            stock(0,3);
        } else {
            var first = jdbc.queryForObject("SELECT cancelled_at FROM inventory_order_guards",Timestamp.class);
            accept("CANCEL");
            var result = cancels.cancel(cmd);
            assertThat(result.required("reservationStatus").asText()).isEqualTo(state);
            assertThat(result.required("reservationId").asText()).isEqualTo("RES");
            if (state.equals("RELEASED")) {
                assertThat(result.required("cancelledAt").asText()).isEqualTo(first.toInstant().toString());
                assertThat(jdbc.queryForObject("SELECT observed_at FROM inventory_journal_proof_history WHERE operation='CANCEL'",
                        Timestamp.class)).isAfter(first);
            }
            exact("ORD");
            stock(0,0);
        }
        assertThat(history()).isEqualTo(original);
    }

    private void race(String firstOperation, Supplier<?> first, Runnable second) throws Exception {
        var entered = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        https.replies.add(r -> {
            entered.countDown();
            try {
                if (!proceed.await(7, TimeUnit.SECONDS)) return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            return reply(r,firstOperation.equals(r.body().get("operation").asText()));
        });
        try {
            var winner = pool.submit(first::get);
            assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
            var waiter = pool.submit(second);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (!jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE datname=current_database()
                    AND cardinality(pg_blocking_pids(pid))>0 AND query LIKE '%inventory_order_guards%')
                    """,Boolean.class)) {
                if (System.nanoTime()>deadline || waiter.isDone()) fail("Expected a blocked Order guard contender");
            }
            proceed.countDown();
            winner.get(10,TimeUnit.SECONDS);
            waiter.get(10,TimeUnit.SECONDS);
        } finally {
            proceed.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void duplicateSerializesAndReturnsStockOnce() throws Exception {
        reserved();
        var old = history();
        var cmd = cancel(wire("ORD"));
        race("CANCEL", () -> cancels.cancel(cmd),
                () -> assertThat(cancels.cancel(cmd).get("reservationStatus").asText()).isEqualTo("RELEASED"));
        stock(0,0);
        exact("ORD");
        assertThat(history()).isEqualTo(old);
        var before = snapshot();
        var result = cancels.cancel(cmd);
        for (int i=0;i<10;i++) assertThat(cancels.cancel(cmd)).isEqualTo(result);
        var conflict = cancel(wire("ORD"));
        assertThatThrownBy(() -> cancels.cancel(conflict)).isInstanceOfSatisfying(InventoryException.class,
                e -> assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT"));
        assertThat(snapshot()).isEqualTo(before);
        assertThat(https.requests).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings={"RESERVE","COMMIT","RELEASE"})
    void firstOwnerWinsAndLosingCancelCannotMutate(String operation) throws Exception {
        if (!operation.equals("RESERVE")) reserved();
        var cmd = cancel(wire("ORD"));
        Supplier<?> first = switch (operation) {
            case "RESERVE" -> () -> reserve(3);
            case "COMMIT" -> () -> forward.commit(new Commit(id("COMMIT","inventory:commit:ORD:RES:v1"),"COM",fence()));
            default -> () -> forward.release(new Release(id("RELEASE","inventory:release:ORD:RES:v1"),fence()),true);
        };
        race(operation,first,() -> {
            if (!operation.equals("COMMIT")) https.replies.add(r -> reply(r,false));
            assertThatThrownBy(() -> cancels.cancel(cmd)).isInstanceOfSatisfying(InventoryException.class,
                    e -> assertThat(e.code()).isEqualTo(operation.equals("COMMIT") ? "RESERVATION_COMMITTED" : "GATE_DENIED"));
        });
        stock(operation.equals("RESERVE") ? 3 : 0,operation.equals("COMMIT") ? 3 : 0);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_operations WHERE operation='CANCEL'",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT cancellation_recorded FROM inventory_order_guards",Boolean.class))
                .isEqualTo(operation.equals("RELEASE"));
        assertThat(https.requests.stream().filter(r -> r.body().get("operation").asText().equals("CANCEL")).count())
                .isEqualTo(operation.equals("COMMIT") ? 0 : 1);
    }

    @ParameterizedTest
    @ValueSource(strings={"DENIED","LOST","MALFORMED","TIMEOUT"})
    void gateFailureRollsBackAndRetryGetsFreshAuthority(String fault) throws Exception {
        reserved();
        var cmd = cancel(wire("ORD"));
        var before = snapshot();
        var release = new CountDownLatch(1);
        https.replies.add(r -> switch (fault) {
            case "DENIED" -> reply(r,false);
            case "MALFORMED" -> new Reply(200,"{}");
            case "LOST" -> { reply(r,true); yield null; }
            default -> {
                try { release.await(15,TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                yield reply(r,true);
            }
        });
        try {
            assertThatThrownBy(() -> cancels.cancel(cmd)).isInstanceOfSatisfying(InventoryException.class,
                    e -> assertThat(e.status()).isEqualTo(fault.equals("DENIED") ? 409 : 503));
        } finally {
            release.countDown();
        }
        assertThat(snapshot()).isEqualTo(before);
        accept("CANCEL");
        cancels.cancel(cmd);
        var calls = https.requests.stream().skip(1).map(Request::body).toList();
        assertThat(calls).hasSize(2);
        for (String name : List.of("invocationId","targetTransactionId"))
            assertThat(calls.get(0).required(name)).isNotEqualTo(calls.get(1).required(name));
        stock(0,0);
        exact("ORD");
    }

    @ParameterizedTest
    @ValueSource(strings={"inventory_order_guards","inventory","reservations","inventory_operations",
            "inventory_journal_proof_history","inventory_proof_versions","inventory_evidence_delivery"})
    void faultAfterEachWriteLeavesNoPartialCommit(String table) throws Exception {
        reserved();
        var cmd = cancel(wire("ORD"));
        var before = snapshot();
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION fail_cancel_test() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'test-only C06 rollback' USING ERRCODE='23514'; END; $$
                """);
        String event = List.of("inventory_order_guards","inventory","reservations").contains(table) ? "UPDATE" : "INSERT";
        jdbc.execute("CREATE TRIGGER zz_cancel_fault AFTER " + event + " ON " + table
                + " FOR EACH ROW EXECUTE FUNCTION fail_cancel_test()");
        try {
            accept("CANCEL");
            assertThatThrownBy(() -> cancels.cancel(cmd)).isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("test-only C06 rollback");
            assertThat(https.requests).hasSize(2);
            assertThat(snapshot()).isEqualTo(before);
        } finally {
            jdbc.execute("DROP TRIGGER zz_cancel_fault ON " + table);
            jdbc.execute("DROP FUNCTION fail_cancel_test()");
        }
    }

    @Test
    void cancelTombstoneUsesOrderAndHigherGenerationStillNeedsGate() throws Exception {
        reserved();
        var cmd = cancel(wire("ORD"));
        var id = cmd.identity();
        String key = "closure:inventory-service:CANCEL:" + id.commandId() + ":ORD:v1";
        new TransactionTemplate(manager).executeWithoutResult(t -> {
            jdbc.queryForObject("SELECT order_id FROM inventory_order_guards WHERE order_id='ORD' FOR UPDATE",String.class);
            var binding = new InventoryClosureBindings.Binding("C1",UUID.randomUUID(),UUID.randomUUID(),
                    UUID.fromString(id.intentId()),UUID.fromString(id.commandId()),"ORD","CANCEL","ORD",id.key(),
                    key,id.hash(),"b".repeat(64),"canonical-v1");
            new InventoryClosureBindings(jdbc).bindAccepted(binding);
            jdbc.update("""
                    INSERT INTO inventory_closure_journal(closure_id,idempotency_key,order_id,operation,resource_id,
                        command_id,intent_id,command_payload_hash,closure_request_hash,generation,status,closed_at,hash_schema_version)
                    VALUES ('C1',?,'ORD','CANCEL','ORD',?::uuid,?::uuid,?,repeat('b',64),2,'NO_EFFECT',now(),'canonical-v1')
                    """,key,id.commandId(),id.intentId(),id.hash());
            jdbc.update("""
                    INSERT INTO inventory_closure_tombstones(closure_id,order_id,operation,command_id,resource_id,
                        closed_generation,intent_id,command_payload_hash,closure_request_hash)
                    VALUES ('C1','ORD','CANCEL',?::uuid,'ORD',2,?::uuid,?,repeat('b',64))
                    """,id.commandId(),id.intentId(),id.hash());
            proofs.saveClosureProof(binding,new AcceptedDecision(UUID.randomUUID(),"tx-closure",
                    UUID.randomUUID(),java.time.Instant.now(),2));
        });
        var before = snapshot();
        assertThatThrownBy(() -> cancels.cancel(cmd)).isInstanceOfSatisfying(InventoryException.class,
                e -> assertThat(e.code()).isEqualTo("STALE_GENERATION"));
        assertThat(https.requests).hasSize(1);
        https.replies.add(r -> reply(r,false));
        var takeover = new Cancel(id,cmd.reason(),new Fence("trace",UUID.randomUUID(),3));
        assertThatThrownBy(() -> cancels.cancel(takeover)).isInstanceOfSatisfying(InventoryException.class,
                e -> assertThat(e.code()).isEqualTo("GATE_DENIED"));
        assertThat(https.requests).hasSize(2);
        assertThat(snapshot()).isEqualTo(before);
        var closure = jdbc.queryForObject("SELECT to_jsonb(c)::text FROM inventory_closure_proof_versions c",String.class);
        accept("CANCEL");
        cancels.cancel(takeover);
        assertThat(jdbc.queryForList("""
                SELECT resource_version::int FROM inventory_proof_versions
                WHERE operation='CANCEL' AND resource_id='ORD' ORDER BY resource_version
                """,Integer.class)).containsExactly(1,2);
        assertThat(jdbc.queryForObject("SELECT to_jsonb(c)::text FROM inventory_closure_proof_versions c",String.class))
                .isEqualTo(closure);
        stock(0,0);
    }
}
