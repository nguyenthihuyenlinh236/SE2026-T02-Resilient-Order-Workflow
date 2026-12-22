package com.example.orderworkflow.order.repository;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.orderworkflow.order.ClosureDiscoveryProbe;
import com.example.orderworkflow.order.repository.ClosureBindingLookup.Binding;
import com.example.orderworkflow.order.repository.ClosureBindingLookup.Target;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.*;
import static com.example.orderworkflow.order.repository.ClosureTestTls.*;
import javax.net.ssl.*;
import com.sun.net.httpserver.HttpsServer;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import org.springframework.boot.test.web.server.LocalServerPort;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties={"spring.flyway.enabled=true","spring.sql.init.mode=never","order.closure.enabled=true"})
class ClosureRuntimeIntegrationTests {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final String HASH = "a".repeat(64);
    private static final String INVENTORY = "inventory-service";
    private static final String PAYMENT = "payment-service";
    private static final String INVENTORY_TOKEN = randomBearer();
    private static final String PAYMENT_TOKEN = randomBearer();
    private static final com.sun.net.httpserver.HttpsServer OWNER = proofServer();
    private static final java.util.concurrent.ExecutorService OWNER_THREADS = java.util.concurrent.Executors.newCachedThreadPool();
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
            server.createContext("/", exchange -> {
                try (exchange) {
                    if (exchange.getRequestMethod().equals("POST")) {
                        var headers=exchange.getRequestHeaders();
                        var wire=new ObjectMapper().readTree(exchange.getRequestBody());
                        String c=headers.getFirst("X-Closure-Intent-Id");
                        boolean payment="CAPTURE".equals(wire.path("operation").asText());
                        boolean valid=exchange.getRequestURI().getPath().equals("/internal/v1/operation-closures")
                                && headers.getFirst("Authorization").equals("Bearer "+(payment?"payment":"inventory")+"-owner-fixture")
                                && headers.getFirst("Cookie")==null && wire.size()==12
                                && headers.getFirst("X-Command-Id").equals(wire.get("commandId").asText())
                                && "trace".equals(headers.getFirst("X-Correlation-Id"))
                                && db.queryForObject("""
                                    SELECT EXISTS(SELECT FROM closure_dispatch_sends JOIN closure_dispatch_bindings USING(c_intent_id)
                                    WHERE c_intent_id=? AND c_command_id=? AND closure_request_hash=? AND closure_key=?
                                      AND o_intent_id=? AND original_payload_hash=? AND generation=7)
                                    """,Boolean.class,UUID.fromString(c),UUID.fromString(headers.getFirst("X-Closure-Command-Id")),
                                    headers.getFirst("X-Closure-Request-Hash"),headers.getFirst("Idempotency-Key"),
                                    UUID.fromString(wire.get("intentId").asText()),wire.get("payloadHash").asText());
                        exchange.sendResponseHeaders(valid?200:400,-1);
                    } else {
                        byte[] reply=proof;
                        if (reply!=null && reply.length==0) {
                            try { Thread.sleep(2600); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                            return;
                        }
                        if (reply==null) exchange.sendResponseHeaders(404,-1);
                        else {
                            exchange.sendResponseHeaders(200,reply.length);
                            exchange.getResponseBody().write(reply);
                        }
                    }
                }
            });
            return server;
        } catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }
    static volatile JdbcTemplate db;
    static volatile byte[] proof;
    @ParameterizedTest
    @CsvSource({"SUCCESS,PENDING,DRAIN", "EXPIRY,EXPIRING,", "FAILURE,COMPENSATING,"})
    void existingClosureDiscovery(String branch, String status, String expectedLane) throws Exception {
        db = jdbc;
        proof = null;
        var fixture = new ClosureBindingLookupIntegrationTests();
        fixture.jdbc = jdbc;
        fixture.json = json;
        fixture.originalOnly = true;
        var original = fixture.seed("CAPTURE", null, null).original();
        if (!branch.equals("SUCCESS")) {
            jdbc.update("UPDATE orders SET status=? WHERE order_id=?", status, original.orderId());
            jdbc.update("UPDATE sagas SET branch=?,forward_dispatch_open=false WHERE order_id=?",
                    branch, original.orderId());
        }
        var owner = new Owner(fixture.token, 7);
        var step = runtime.prepare(original.orderId(), original.intentId(), owner);
        assertDiscovery(step, expectedLane);
        assertEquals(branch, jdbc.queryForObject("SELECT retry_branch FROM saga_steps WHERE step_id=?",
                String.class, step));
        if (expectedLane == null) assertExcluded(step, owner);
        var slot = retry.await(step, owner).orElseThrow();
        if (expectedLane == null) assertExcluded(step, owner);
        assertDiscovery(step, expectedLane);
        var sent = runtime.execute(slot, owner).orElseThrow();
        assertEquals(200, sent.httpStatus());
        assertDiscovery(step, expectedLane);
        // Simulate a branch change before recording the receipt. Discovery must remain read-only.
        String changed = branch.equals("SUCCESS") ? "FAILURE" : "SUCCESS";
        jdbc.update("UPDATE sagas SET branch=?,forward_dispatch_open=false WHERE order_id=?",
                changed, original.orderId());
        var before = jdbc.queryForMap("SELECT * FROM saga_steps WHERE step_id=?", step);
        assertEquals(sent.attemptId(), before.get("retry_in_flight"));
        assertDiscovery(step, expectedLane);
        assertDiscovery(step, expectedLane);
        assertEquals(before, jdbc.queryForMap("SELECT * FROM saga_steps WHERE step_id=?", step));
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM closure_dispatch_sends d JOIN closure_dispatch_bindings b USING(c_intent_id)
                WHERE b.o_intent_id=?
                """, Integer.class, original.intentId()));
        if (expectedLane == null) {
            assertExcluded(step, owner);
            jdbc.update("""
                    UPDATE sagas SET claimed_at=clock_timestamp()-interval '31 seconds',
                        lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                    """, original.orderId());
            assertExcluded(step, null);
        } else {
            var row = caller.read(step);
            var started = new DurableRetryRepository.Started(sent.attemptId(), row.intent(), null, null, null, null);
            var work = new CaptureClosureCaller.Work(row, owner, started);
            assertTrue(caller.complete(work));
            assertFalse(caller.complete(work));
            assertTrue(jdbc.queryForObject("""
                    SELECT retry_branch='SUCCESS' AND retry_in_flight IS NULL AND attempt_count=1
                        AND query_count=0 AND retry_revision=? FROM saga_steps WHERE step_id=?
                    """, Boolean.class, ((Number) before.get("retry_revision")).longValue()+1, step));
        }
    }

    private void assertExcluded(UUID step, Owner owner) {
        var row = caller.read(step);
        var forced = new CaptureClosureCaller.Row(row.id(),row.order(),row.saga(),row.generation(),
                row.intent(),row.original(),row.status(),row.sends(),row.snapshot(),"DRAIN");
        String snapshot = """
                SELECT to_jsonb(st)::text AS step_state, to_jsonb(s)::text AS saga_state,
                    (SELECT count(*) FROM saga_audit WHERE saga_id=s.saga_id) AS audit_count,
                    (SELECT jsonb_agg(a ORDER BY attempt_id)::text FROM saga_attempts a WHERE step_id=st.step_id) AS journal,
                    (SELECT count(*) FROM closure_dispatch_sends WHERE c_intent_id=st.intent_id) AS sends
                FROM saga_steps st JOIN sagas s USING(saga_id) WHERE st.step_id=?
                """;
        var before = jdbc.queryForMap(snapshot, step);
        assertEquals(null, caller.admit(forced, owner));
        assertEquals(before, jdbc.queryForMap(snapshot, step));
    }

    private void assertDiscovery(UUID step, String expectedLane) throws Exception {
        String snapshot = """
                SELECT to_jsonb(st)::text AS step_state, to_jsonb(s)::text AS saga_state,
                       (SELECT count(*) FROM saga_attempts a WHERE a.step_id=st.step_id)
                FROM saga_steps st JOIN sagas s USING(saga_id) WHERE st.step_id=?
                """;
        var before = jdbc.queryForList(snapshot, step);
        assertEquals(expectedLane, ClosureDiscoveryProbe.lane(jdbc, step));
        assertEquals(before, jdbc.queryForList(snapshot, step));
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired CaptureClosureCaller caller;
    @Autowired ClosureRuntime runtime;
    @Autowired com.example.orderworkflow.order.service.OrderStateMachine machine;
    @Autowired DurableRetryRepository retry;
    @Autowired ObjectMapper json;
    @LocalServerPort int port;

    private HttpResponse<String> post(ObjectNode body, String key, String token, String... headers) throws Exception {
        return postCommand(body,key,token,body.get("commandId").asText(),headers);
    }

    private HttpResponse<String> postCommand(ObjectNode body,String key,String token,String command,
            String... headers) throws Exception {
        return HTTP.send(commandRequest(body,key,token,command,headers), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest commandRequest(ObjectNode body,String key,String token,String command,String... headers) {
        String path=body.has("invocationId")?"gate-invocations":"evidence";
        var req=HttpRequest.newBuilder(URI.create("https://localhost:"+port+"/internal/v1/saga/"+path))
                .timeout(java.time.Duration.ofSeconds(6)).header("Content-Type","application/json")
                .header("Authorization","Bearer "+token).header("X-Correlation-Id","trace")
                .header("X-Command-Id",command).header("Idempotency-Key",key);
        if (headers.length>0) req.headers(headers);
        return req.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
    }

    @ParameterizedTest
    @ValueSource(strings={"RESERVE","COMMIT","CANCEL","CAPTURE"})
    void committedSendGateAndHistoricalProof(String operation) throws Exception {
        exercise(operation,null);
    }

    @ParameterizedTest
    @CsvSource({"COMMIT,complete","COMMIT,restart","COMMIT,queued","COMMIT,scan","COMMIT,late",
            "COMMIT,mismatch","RESERVE,complete","CANCEL,complete","CAPTURE,complete","CAPTURE,queued","CAPTURE,crash","CAPTURE,mismatch","CAPTURE,originalFirst"})
    void effectFoundRequiresVerifiedOriginal(String operation,String mode) throws Exception {
        exercise(operation,mode);
    }

    private void verifyEffect(String mode,UUID step,Owner owner,UUID attempt,ClosureBindingLookup.Binding b,
            ObjectNode env,ObjectNode journal,String receipt,String caller) throws Exception {
        var t=b.original();
        String operation=t.operation();
        if ("queued".equals(mode)) assertTrue(retry.complete(step,owner,attempt,Observation.UNKNOWN,null,null));
        String effect=switch(operation) {
            case "CAPTURE" -> "P-"+randomUUID();
            case "COMMIT" -> jdbc.queryForObject("SELECT request_payload->>'commitId' FROM saga_intents WHERE intent_id=?",
                        String.class,t.intentId());
            default -> t.resourceId();
        };
        env.put("status","EFFECT_FOUND").remove("evidenceHash");
        env.put("evidenceHash",CanonicalJson.sha256(env));
        var found=env.deepCopy().putNull("result").putNull("tombstone").put("commandKey",journal.get("commandKey").asText());
        found.set("closure",((ObjectNode)journal.get("closure")).put("effectId","mismatch".equals(mode)?"different":effect));
        UUID cId;
        boolean originalFirst = "originalFirst".equals(mode);
        if (originalFirst) {
            cId = null;
            assertTrue(retry.complete(step,owner,attempt,Observation.UNKNOWN,null,null));
        } else {
            proof=json.writeValueAsBytes(found);
            assertEquals(202,post(env,receipt,caller).statusCode());
            cId=jdbc.queryForObject("SELECT evidence_id FROM closure_evidence_bindings WHERE c_intent_id=?",
                    UUID.class,b.closureIntentId());
            assertFalse(retry.complete(step,owner,attempt,Observation.SUCCEEDED,cId,null));
            assertFalse(new ClosureHistory(jdbc,json).canSend(b.closureIntentId(),7));
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE intent_id=?",
                    Integer.class,t.intentId()));
        }
        String oid="E-"+randomUUID();
        var o=env.deepCopy().put("status","COMMITTED").put("resourceVersion",2).put("evidenceId",oid);
        switch (operation) {
            case "CAPTURE" -> o.put("status","SUCCEEDED").put("amount","100.00").put("currency","VND");
            case "RESERVE" -> o.put("status","RESERVED");
            case "CANCEL" -> o.put("status","CANCELLATION_RECORDED");
        }
        o.remove("evidenceHash");
        o.put("evidenceHash",CanonicalJson.sha256(o));
        var result=o.deepCopy().put("commandKey",found.get("commandKey").asText()).putNull("closure").putNull("tombstone");
        var details=result.putObject("result");
        switch (operation) {
            case "COMMIT" -> details.put("commitId",effect);
            case "CAPTURE" -> details.put("paymentId",effect).put("debitEvidence","POSTED").put("retryable",false);
            case "CANCEL" -> details.put("reservationStatus","NOT_CREATED");
            case "RESERVE" -> details.put("reservationId",effect).put("orderId",t.orderId()).put("status","RESERVED")
                    .put("reservedAt","2026-12-03T08:10:00Z").putNull("reasonCode");
        }
        proof=json.writeValueAsBytes(result);
        assertEquals(202,post(o,"evidence:"+b.destination()+":"+operation+":"+oid+":v1",caller).statusCode());
        var originalId=jdbc.queryForObject("SELECT evidence_id FROM verified_evidence WHERE intent_id=? AND status=?",
                UUID.class,t.intentId(),o.get("status").asText());
        assertFalse(retry.complete(step,owner,attempt,Observation.SUCCEEDED,originalId,null));
        if (originalFirst) {
            var single = this.caller.admit(this.caller.read(step), owner);
            assertNull(single.started());
            assertEquals("DRAIN", this.caller.read(step).lane());
            assertEquals(0,jdbc.queryForObject("SELECT query_count FROM saga_steps WHERE step_id=?",Integer.class,step));
            proof=json.writeValueAsBytes(found);
            assertEquals(202,post(env,receipt,caller).statusCode());
        } else if (!"queued".equals(mode)) assertFalse(retry.recover(step,owner));
        if ("mismatch".equals(mode)) {
            assertFalse(retry.complete(step,owner,attempt,Observation.SUCCEEDED,cId,null));
            return;
        }
        if ("CAPTURE".equals(operation) && (originalFirst || "queued".equals(mode) || "crash".equals(mode))) {
            var row = this.caller.read(step);
            boolean crash = "crash".equals(mode);
            if (crash) {
                jdbc.update("""
                        UPDATE sagas SET claimed_at=clock_timestamp()-interval '31 seconds',
                            lease_until=clock_timestamp()-interval '1 second' WHERE order_id=?
                        """,t.orderId());
            }
            var work = this.caller.admit(row, crash ? null : owner);
            assertNotNull(work);
            assertNull(work.started());
            assertEquals(crash ? 8 : 7, work.owner().generation());
            assertNull(this.caller.admit(row, owner));
            assertFalse(retry.complete(step,owner,attempt,Observation.UNKNOWN,null,null));
            owner = work.owner();
        } else if ("late".equals(mode)) {
            assertTrue(retry.complete(step,owner,attempt,Observation.UNKNOWN,null,null));
        } else if ("complete".equals(mode)) {
            assertTrue(retry.complete(step,owner,attempt,Observation.SUCCEEDED,cId,null));
        } else {
            var successor=new Owner(randomUUID(),8);
            jdbc.update("UPDATE sagas SET generation=8,claim_token=? WHERE order_id=?",successor.token(),t.orderId());
            assertFalse(retry.complete(step,owner,attempt,Observation.SUCCEEDED,cId,null));
            assertFalse(retry.recover(step,owner));
            if ("scan".equals(mode)) {
                var candidate=retry.scanRecovery(null,50).stream()
                        .filter(row -> row.cursor().stepId().equals(step)).findFirst().orElseThrow();
                assertEquals(DurableRetryRepository.RecoveryDisposition.RECOVERED,
                        retry.recoverCandidate(candidate,successor,null,java.time.Duration.ofSeconds(30)).disposition());
            } else {
                assertTrue(retry.recover(step,successor));
            }
            owner=successor;
        }
        assertTrue(jdbc.queryForObject("""
                SELECT retry_reason='FINAL_OUTCOME' AND retry_phase IS NULL AND retry_in_flight IS NULL
                   AND retry_waiter IS NULL AND next_attempt_at IS NULL AND next_query_at IS NULL AND attempt_count=1
                FROM saga_steps WHERE step_id=?
                """,Boolean.class,step));
        if (!originalFirst && !"queued".equals(mode) && !"late".equals(mode)) assertEquals(cId,jdbc.queryForObject(
                "SELECT retry_evidence_id FROM saga_attempts WHERE attempt_id=? AND outcome='SUCCEEDED'",
                UUID.class,attempt));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM closure_dispatch_sends WHERE c_intent_id=?",
                Integer.class,b.closureIntentId()));
        assertFalse(retry.recover(step,owner));
        assertTrue(retry.await(step,owner).isEmpty());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM outbox_events",Integer.class));
    }

    @ParameterizedTest
    @ValueSource(strings={"missingHeaders","mismatchedIntent","schema","tracing","hash","authentication","replay"})
    void closureValidationPrecedence(String scenario) throws Exception {
        exercise("COMMIT","validation-"+scenario);
    }

    private void assertGateError(HttpResponse<String> response,int status,String code) throws Exception {
        assertEquals(status,response.statusCode());
        assertEquals(code,json.readTree(response.body()).at("/error/code").asText());
    }

    private List<Long> gateCounts() {
        return List.of("gate_invocations","closure_gate_bindings","closure_dispatch_bindings",
                "closure_dispatch_sends","saga_attempts","saga_audit").stream()
                .map(table -> jdbc.queryForObject("SELECT count(*) FROM "+table,Long.class)).toList();
    }

    private void verifyPrecedence(String scenario,ObjectNode gate,String key,String caller,String[] h) throws Exception {
        var badH=gate.deepCopy().put("payloadHash","bad");
        var mismatch=h.clone();
        mismatch[1]=randomUUID().toString();
        var before=gateCounts();
        switch (scenario) {
            case "validation-missingHeaders" -> assertGateError(post(badH,key,caller),400,"VALIDATION_ERROR");
            case "validation-mismatchedIntent" ->
                    assertGateError(post(badH,key,caller,mismatch),400,"HEADER_BODY_MISMATCH");
            case "validation-schema" -> {
                assertGateError(post(badH.deepCopy().put("generation",0),key,caller,mismatch),400,"VALIDATION_ERROR");
                assertGateError(post(gate.deepCopy().putNull("payloadHash"),key,caller,mismatch),400,"VALIDATION_ERROR");
                assertGateError(post(badH.deepCopy().put("claimToken","bad"),key,caller,mismatch),400,"VALIDATION_ERROR");
                for (int i=0;i<h.length;i+=2) {
                    var duplicate=java.util.Arrays.copyOf(mismatch,8);
                    duplicate[6]=h[i];
                    duplicate[7]=h[i+1];
                    assertGateError(post(badH,key,caller,duplicate),400,"VALIDATION_ERROR");
                }
                mismatch[3]="bad";
                assertGateError(post(badH,key,caller,mismatch),400,"VALIDATION_ERROR");
            }
            case "validation-tracing" -> {
                String wrong=randomUUID().toString();
                assertGateError(postCommand(badH,key,caller,"bad",h),400,"VALIDATION_ERROR");
                assertGateError(postCommand(badH.deepCopy().put("extra",true),key,caller,wrong,h),400,"VALIDATION_ERROR");
                assertGateError(postCommand(badH,key,caller,wrong),400,"VALIDATION_ERROR");
                assertGateError(postCommand(badH,key,caller,wrong,h),400,"HEADER_BODY_MISMATCH");
                mismatch[5]="bad";
                assertGateError(post(gate,key,caller,mismatch),400,"HEADER_BODY_MISMATCH");
            }
            case "validation-hash" -> {
                assertGateError(post(badH,key,caller,h),400,"INVALID_PAYLOAD_HASH");
                assertGateError(post(gate.deepCopy().put("payloadHash","0".repeat(64)),key,caller,h),
                        400,"INVALID_PAYLOAD_HASH");
                for (String k : List.of("bad","0".repeat(64))) {
                    var invalid=h.clone();
                    invalid[5]=k;
                    assertGateError(post(gate,key,caller,invalid),400,"INVALID_PAYLOAD_HASH");
                }
            }
            case "validation-authentication" -> {
                assertGateError(post(badH,key,randomBearer()),401,"UNAUTHENTICATED");
                assertGateError(post(badH,key,PAYMENT_TOKEN),403,"FORBIDDEN");
            }
            case "validation-replay" -> {
                var accepted=post(gate,key,caller,h);
                assertEquals(200,accepted.statusCode());
                assertEquals("ACCEPTED",json.readTree(accepted.body()).path("decision").asText());
                var committed=gateCounts();
                assertEquals(before.get(0)+1,committed.get(0));
                assertEquals(before.get(1)+1,committed.get(1));
                assertGateError(post(badH,key,caller,mismatch),400,"HEADER_BODY_MISMATCH");
                assertEquals(accepted.body(),post(gate,key,caller,h).body());
                assertEquals(committed,gateCounts());
                return;
            }
            default -> throw new AssertionError("Unknown validation scenario");
        }
        assertEquals(before,gateCounts());
    }

    @ParameterizedTest
    @ValueSource(strings={"RESERVE","COMMIT","CANCEL","CAPTURE"})
    void lostClosureDecisionBodyCanBeRecoveredWhileExactAndConflictingRequestsRace(String operation)
            throws Exception {
        exercise(operation, "lost-decision");
    }

    private void recoverLostDecision(ObjectNode gate, String key, String caller, String[] headers) throws Exception {
        // Model a caller without the first decision body. No target transaction is committed here.
        var request = commandRequest(gate, key, caller, gate.required("commandId").asText(), headers);
        assertEquals(200, HTTP.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        var invocation = UUID.fromString(gate.required("invocationId").asText());
        var persisted = jdbc.queryForObject("""
                SELECT g.decision_id FROM gate_invocations g JOIN closure_gate_bindings b USING(invocation_id)
                WHERE g.invocation_id=? AND g.decision='ACCEPTED' AND b.c_intent_id=?
                """, UUID.class, invocation, UUID.fromString(headers[1]));
        org.junit.jupiter.api.Assertions.assertNotNull(persisted);
        var before = gateCounts();
        var lookup = HttpRequest.newBuilder(URI.create("https://localhost:" + port
                + "/internal/v1/saga/gate-invocations/" + invocation))
                .timeout(java.time.Duration.ofSeconds(6)).header("Authorization","Bearer " + caller)
                .header("X-Correlation-Id","trace").GET().build();
        var conflict = commandRequest(gate.deepCopy().put("invocationId", randomUUID().toString()),
                key, caller, gate.required("commandId").asText(), headers);
        var handler = HttpResponse.BodyHandlers.ofString();
        var recovered = HTTP.sendAsync(lookup, handler);
        var replay = HTTP.sendAsync(request, handler);
        var rejected = HTTP.sendAsync(conflict, handler);
        java.util.concurrent.CompletableFuture.allOf(recovered, replay, rejected)
                .get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(409, rejected.join().statusCode());
        for (var response : List.of(recovered.join(), replay.join())) {
            assertEquals(200, response.statusCode());
            var decision = json.readTree(response.body());
            assertEquals(invocation.toString(), decision.required("invocationId").asText());
            assertEquals(persisted.toString(), decision.required("decisionId").asText());
            assertEquals("ACCEPTED", decision.required("decision").asText());
        }
        assertEquals(before, gateCounts());
    }

    private void exercise(String operation,String mode) throws Exception {
        db=jdbc;
        proof=null;
        var fixture=new ClosureBindingLookupIntegrationTests();
        fixture.jdbc=jdbc;
        fixture.json=json;
        fixture.originalOnly=true;
        var t=fixture.seed(operation,null,null).original();
        boolean payment=operation.equals("CAPTURE");
        if (!payment) {
            jdbc.update("UPDATE orders SET status='EXPIRING' WHERE order_id=?",t.orderId());
            jdbc.update("UPDATE sagas SET branch='EXPIRY',forward_dispatch_open=false WHERE order_id=?",t.orderId());
        }
        var owner=new Owner(fixture.token,7);
        var step=runtime.prepare(t.orderId(),t.intentId(),owner);
        assertEquals(step,runtime.prepare(t.orderId(),t.intentId(),owner));
        var slot=retry.await(step,owner).orElseThrow();
        var sent=runtime.execute(slot,owner).orElseThrow();
        assertEquals(200,sent.httpStatus());
        assertTrue(runtime.execute(slot,owner).isEmpty());
        var b=new ClosureHistory(jdbc,json).load(t.intentId(),true,false);
        String caller=payment?PAYMENT_TOKEN:INVENTORY_TOKEN;
        String target=randomUUID().toString();
        String key="gate:"+b.closureIntentId()+":"+target+":v1";
        ObjectNode gate=json.valueToTree(new OrderGateAuthority.Invocation(randomUUID(),t.orderId(),
                b.closureIntentId(),"CLOSURE",b.closureCommandId(),target,t.attemptId(),t.payloadHash(),
                owner.token(),7,b.destination()));
        String[] h={"X-Closure-Intent-Id",b.closureIntentId().toString(),"X-Closure-Command-Id",
                b.closureCommandId().toString(),"X-Closure-Request-Hash",b.closureRequestHash()};
        if ("lost-decision".equals(mode)) {
            recoverLostDecision(gate, key, caller, h);
            return;
        }
        if (mode!=null && mode.startsWith("validation-")) {
            verifyPrecedence(mode,gate,key,caller,h);
            return;
        }
        assertEquals(400,post(gate,key,caller).statusCode());
        assertEquals(403,post(gate,key,payment?INVENTORY_TOKEN:PAYMENT_TOKEN,h).statusCode());
        var duplicate=java.util.Arrays.copyOf(h,8);
        duplicate[6]=h[0]; duplicate[7]=h[1];
        assertEquals(400,post(gate,key,caller,duplicate).statusCode());
        for (String bad : List.of("bad",t.intentId().toString())) {
            var altered=h.clone();
            altered[1]=bad;
            assertEquals(400,post(gate,key,caller,altered).statusCode());
        }
        var wrongCommand=h.clone();
        wrongCommand[3]=t.commandId().toString();
        assertEquals(400,post(gate,key,caller,wrongCommand).statusCode());
        var accepted=post(gate,key,caller,h);
        assertEquals(200,accepted.statusCode());
        assertEquals("ACCEPTED",json.readTree(accepted.body()).path("decision").asText());
        var query=HttpRequest.newBuilder(URI.create("https://localhost:"+port+
                "/internal/v1/saga/gate-invocations/"+gate.get("invocationId").asText()))
                .timeout(java.time.Duration.ofSeconds(5)).header("Authorization","Bearer "+caller)
                .header("X-Correlation-Id","trace");
        assertEquals(json.readTree(accepted.body()),json.readTree(HTTP.send(query.GET().build(),
                HttpResponse.BodyHandlers.ofString()).body()));
        assertEquals(400,HTTP.send(query.headers(h).GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(accepted.body(),post(gate,key,caller,h).body());
        var wrong=h.clone();
        wrong[5]="0".repeat(64);
        assertEquals(400,post(gate,key,caller,wrong).statusCode());
        assertEquals(400,post(gate.deepCopy().put("payloadHash","0".repeat(64)),key,caller,h).statusCode());
        var next=gate.deepCopy().put("invocationId",randomUUID().toString());
        assertEquals(409,post(next,key,caller,h).statusCode());
        target=randomUUID().toString();
        next.put("targetTransactionId",target);
        assertEquals("ACCEPTED",json.readTree(post(next,"gate:"+h[1]+":"+target+":v1",caller,h).body())
                .path("decision").asText());
        String id="E-"+randomUUID();
        String receipt="evidence:"+b.destination()+":"+operation+":"+id+":v1";
        var env=json.createObjectNode().put("evidenceId",id).put("sourceService",b.destination())
                .put("orderId",t.orderId()).put("intentId",t.intentId().toString()).put("operation",operation)
                .put("commandId",t.commandId().toString()).put("attemptId",payment?t.attemptId().toString():null)
                .put("resourceId",t.resourceId()).put("status","NO_EFFECT").putNull("reasonCode")
                .putNull("amount").putNull("currency").put("resourceVersion",1)
                .put("observedAt","2026-12-03T08:10:00Z").put("commandPayloadHash",t.payloadHash());
        env.put("evidenceHash",CanonicalJson.sha256(env));
        var journal=env.deepCopy().putNull("result").put("commandKey",jdbc.queryForObject(
                "SELECT original_key FROM closure_dispatch_bindings WHERE c_intent_id=?",String.class,b.closureIntentId()));
        journal.putObject("closure").put("closureId",b.original().closureId()).put("closureKey",b.closureKey())
                .put("closureRequestHash",h[5]).put("generation",7).put("closedAt","2026-12-03T08:10:00Z").putNull("effectId");
        if (mode!=null) {
            verifyEffect(mode,step,owner,sent.attemptId(),b,env,journal,receipt,caller);
            return;
        }
        jdbc.update("UPDATE sagas SET generation=8,claim_token=gen_random_uuid() WHERE order_id=?",t.orderId());
        assertEquals(accepted.body(),post(gate,key,caller,h).body());
        target=randomUUID().toString();
        next.put("invocationId",randomUUID().toString()).put("targetTransactionId",target);
        assertEquals("DENIED",json.readTree(post(next,"gate:"+h[1]+":"+target+":v1",caller,h).body())
                .path("decision").asText());
        var tomb=journal.putObject("tombstone").put("closedGeneration",7);
        for (String field:List.of("intentId","commandId","attemptId","resourceId","commandPayloadHash"))
            tomb.set(field,env.get(field));
        assertEquals(400,post(env,receipt,caller,h).statusCode());
        assertEquals(503,post(env,receipt,caller).statusCode());
        if (payment) {
            proof=new byte[0];
            assertEquals(503,post(env,receipt,caller).statusCode());
        }
        proof=json.writeValueAsBytes(journal.deepCopy().putNull("tombstone"));
        assertEquals(400,post(env,receipt,caller).statusCode());
        var bad=journal.deepCopy();
        ((ObjectNode)bad.get("closure")).put("closureRequestHash","0".repeat(64));
        proof=json.writeValueAsBytes(bad);
        assertEquals(400,post(env,receipt,caller).statusCode());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE intent_id=?",Integer.class,t.intentId()));
        bad=journal.deepCopy();
        ((ObjectNode)bad.get("closure")).put("generation",8);
        ((ObjectNode)bad.get("tombstone")).put("closedGeneration",8);
        proof=json.writeValueAsBytes(bad);
        assertEquals(503,post(env,receipt,caller).statusCode());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE intent_id=?",Integer.class,t.intentId()));
        proof=json.writeValueAsBytes(journal);
        if (operation.equals("CANCEL")) {
            jdbc.update("UPDATE saga_intents SET dispatch_generation=8 WHERE intent_id=?",t.intentId());
            assertEquals(400,post(env,receipt,caller).statusCode());
            assertEquals(0,countCovered(t));
            return;
        }
        assertEquals(202,post(env,receipt,caller).statusCode());
        proof=null;
        assertEquals(202,post(env,receipt,caller).statusCode());
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM closure_evidence_bindings WHERE c_intent_id=?",
                Integer.class,b.closureIntentId()));
        assertEquals(1,countCovered(t));
        if (payment) {
            UUID current=jdbc.queryForObject("SELECT claim_token FROM sagas WHERE order_id=?",UUID.class,t.orderId());
            var expiry=machine.claimExpired(t.orderId(),current,8);
            assertNotNull(expiry);
            assertEquals(9,expiry.generation());
            var row = this.caller.read(step);
            var drained = this.caller.admit(row, new Owner(expiry.token(),expiry.generation()));
            assertNotNull(drained);
            assertNull(drained.started());
            assertNull(this.caller.admit(row, owner));
            assertTrue(jdbc.queryForObject("""
                    SELECT retry_reason='FINAL_OUTCOME' AND retry_branch='SUCCESS' AND attempt_count=1
                      AND retry_in_flight IS NULL AND retry_waiter IS NULL AND retry_phase IS NULL
                      AND query_count=0 AND retry_generation=9 FROM saga_steps WHERE step_id=?
                    """,Boolean.class,step));
        }
        jdbc.update("UPDATE saga_intents SET dispatch_generation=8 WHERE intent_id=?",t.intentId());
        assertEquals(0,countCovered(t));
        assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc.update(
                "UPDATE closure_dispatch_bindings SET closure_id='other' WHERE c_intent_id=?",b.closureIntentId()));
    }

    private int countCovered(Target t) {
        return jdbc.queryForObject("SELECT count(*) FROM covered_order_evidence WHERE intent_id=?",Integer.class,t.intentId());
    }

    @Test
    void incoherentOriginalRollsBackStepIntentAndBinding() {
        var fixture=new ClosureBindingLookupIntegrationTests();
        fixture.jdbc=jdbc;
        fixture.json=json;
        fixture.originalOnly=true;
        var t=fixture.seed("CAPTURE",null,null).original();
        jdbc.update("UPDATE saga_intents SET request_payload=jsonb_set(request_payload,'{amount}','null') WHERE intent_id=?",
                t.intentId());
        assertThrows(com.example.orderworkflow.order.service.OrderException.class,
                ()->runtime.prepare(t.orderId(),t.intentId(),new Owner(fixture.token,7)));
        assertEquals(0,jdbc.queryForObject("""
                SELECT count(*) FROM saga_intents i JOIN sagas USING(saga_id)
                WHERE order_id=? AND i.operation='CLOSURE'
                """,Integer.class,t.orderId()));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM closure_dispatch_bindings WHERE o_intent_id=?",
                Integer.class,t.intentId()));
    }

    @Test
    void competingPreparationAndExpiredWaiter() throws Exception {
        var fixture=new ClosureBindingLookupIntegrationTests();
        fixture.jdbc=jdbc;
        fixture.json=json;
        fixture.originalOnly=true;
        var t=fixture.seed("CAPTURE",null,null).original();
        var owner=new Owner(fixture.token,7);
        var workers=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var start=new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.Callable<UUID> task=()->{
                start.await(3,java.util.concurrent.TimeUnit.SECONDS);
                return runtime.prepare(t.orderId(),t.intentId(),owner);
            };
            var a=workers.submit(task);
            var b=workers.submit(task);
            var step=a.get(8,java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(step,b.get(8,java.util.concurrent.TimeUnit.SECONDS));
            var slot=retry.await(step,owner).orElseThrow();
            jdbc.update("UPDATE sagas SET claimed_at=now()-interval '1 minute', lease_until=now()-interval '1 second' WHERE order_id=?",t.orderId());
            assertTrue(runtime.execute(slot,owner).isEmpty());
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=?",Integer.class,step));
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS));
        }
    }
}
