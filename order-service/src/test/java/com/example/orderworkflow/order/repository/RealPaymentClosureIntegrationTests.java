package com.example.orderworkflow.order.repository;

import static com.example.orderworkflow.order.repository.ClosureTestTls.*;
import static org.junit.jupiter.api.Assertions.*;

import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.example.orderworkflow.order.api.OrderDtos.CreateOrderRequest;
import com.example.orderworkflow.order.api.OrderDtos.ItemRequest;
import com.example.orderworkflow.order.orchestration.ForwardHttpClient;
import com.example.orderworkflow.order.orchestration.ForwardRunner;
import com.example.orderworkflow.order.orchestration.ForwardSagaOrchestrator;
import com.example.orderworkflow.order.recovery.OrderRetryPolicy.Observation;
import com.example.orderworkflow.order.security.OrderPrincipal;
import com.example.orderworkflow.order.service.OrderService;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Explicit caller and contract submission. No scheduler, seeded owner result or synthetic proof. */
@EnabledIfSystemProperty(named="test.closure.payment.jar", matches=".+")
@Testcontainers
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties={"spring.flyway.enabled=true","spring.sql.init.mode=never","order.closure.enabled=true",
                "server.address=127.0.0.1","management.health.rabbit.enabled=false"})
@org.junit.jupiter.api.TestMethodOrder(org.junit.jupiter.api.MethodOrderer.OrderAnnotation.class)
class RealPaymentClosureIntegrationTests {
    @Container static final PostgreSQLContainer<?> ORDER = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final PostgreSQLContainer<?> PAYMENT = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("closure_payment").withPassword(randomBearer());
    private static final String TO_PAYMENT = randomBearer();
    private static final String TO_ORDER = randomBearer();
    private static final int PORT = freePort();
    private static final int INVENTORY_PORT = inventoryPort();

    private static int inventoryPort() {
        int port = freePort();
        if (port == PORT) throw new IllegalStateException("Fixture ports must be distinct");
        return port;
    }
    private static final String TO_INVENTORY = randomBearer();
    private static final String FROM_INVENTORY = randomBearer();

    private static int freePort() {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", ORDER::getJdbcUrl);
        p.add("spring.datasource.username", ORDER::getUsername);
        p.add("spring.datasource.password", ORDER::getPassword);
        p.add("ORDER_INTERNAL_PAYMENT_TOKEN", () -> TO_ORDER);
        p.add("ORDER_INTERNAL_INVENTORY_TOKEN", () -> FROM_INVENTORY);
        p.add("order.evidence.proof.inventory.base-url", () -> "https://localhost:" + INVENTORY_PORT);
        p.add("order.evidence.proof.inventory.bearer-token", () -> TO_INVENTORY);
        p.add("server.ssl.enabled", () -> true);
        p.add("server.ssl.key-store", KEYSTORE::toUri);
        p.add("server.ssl.key-store-password", () -> TLS_PASSWORD);
        p.add("server.ssl.key-store-type", () -> "PKCS12");
        p.add("order.evidence.proof.payment.base-url", () -> "https://localhost:" + PORT);
        p.add("order.evidence.proof.payment.bearer-token", () -> TO_PAYMENT);
        p.add("order.evidence.proof.ssl-bundle", () -> "payment");
        p.add("spring.ssl.bundle.jks.payment.truststore.location", KEYSTORE::toUri);
        p.add("spring.ssl.bundle.jks.payment.truststore.password", () -> TLS_PASSWORD);
        p.add("spring.ssl.bundle.jks.payment.truststore.type", () -> "PKCS12");
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired ClosureRuntime runtime;
    @Autowired DurableRetryRepository retry;

    @Autowired OrderService orders;
    @Autowired SagaRepository sagas;
    @Autowired SagaPersistenceRepository persistence;
    @Autowired ForwardProgress progress;

    private Process launch(Path temp, PostgreSQLContainer<?> database, int target, String cohort) throws IOException {
        boolean inventory = target == INVENTORY_PORT;
        var jar = Path.of(System.getProperty(inventory ? "test.closure.inventory.jar" : "test.closure.payment.jar")).toRealPath();
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1", "-Djavax.net.ssl.trustStore=" + KEYSTORE,
                "-Djavax.net.ssl.trustStorePassword=" + TLS_PASSWORD, "-jar", jar.toString())
                .directory(temp.toFile()).redirectErrorStream(true).redirectOutput(temp.resolve("payment.log").toFile());
        var env = builder.environment();
        env.clear();
        env.put("SPRING_FLYWAY_ENABLED","true");
        env.put("SPRING_SQL_INIT_MODE","never");
        env.put("SPRING_SECURITY_USER_PASSWORD",randomBearer());
        env.put("SPRING_DATASOURCE_URL", database.getJdbcUrl());
        env.put("SPRING_DATASOURCE_USERNAME", database.getUsername());
        env.put("SPRING_DATASOURCE_PASSWORD", database.getPassword());
        env.put("SERVER_ADDRESS","127.0.0.1");
        env.put("SERVER_PORT", Integer.toString(target));
        env.put("SERVER_SSL_ENABLED","true");
        env.put("SERVER_SSL_KEY_STORE",KEYSTORE.toUri().toString());
        env.put("SERVER_SSL_KEY_STORE_PASSWORD",TLS_PASSWORD);
        env.put("SERVER_SSL_KEY_STORE_TYPE","PKCS12");
        env.put("MANAGEMENT_HEALTH_RABBIT_ENABLED","false");
        if (inventory) {
            if ("reserve-closure".equals(cohort)) env.put("INVENTORY_CLOSURE_OWNER_ENABLED","true");
            env.put("INVENTORY_INTERNAL_ORDER_TOKEN", TO_INVENTORY);
            env.put("ORDER_INTERNAL_INVENTORY_TOKEN", FROM_INVENTORY);
            env.put("INVENTORY_ORDER_GATE_ORIGIN", "https://localhost:" + port);
            return builder.start();
        }
        if (cohort != null) {
            env.put("PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT", cohort);
            env.put("PAYMENT_ATTEMPT_AUTHORITY_ORIGIN", "https://localhost:" + port);
            env.put("PAYMENT_EVIDENCE_DELIVERY_FIXTURE_ENQUEUE_ENABLED", "true");
            env.put("PAYMENT_EVIDENCE_DELIVERY_FIXTURE_CAPTURE_COHORT", cohort);
            env.put("SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT", "250");
        }
        env.put("PAYMENT_INTERNAL_ORDER_TOKEN",TO_PAYMENT);
        env.put("ORDER_INTERNAL_PAYMENT_TOKEN",TO_ORDER);
        env.put("PAYMENT_CAPTURE_CLOSURE_ENABLED","true");
        env.put("PAYMENT_ORDER_GATE_ORIGIN","https://localhost:" + port);
        env.put("PAYMENT_ORDER_GATE_CONNECT_TIMEOUT_MS","1000");
        env.put("PAYMENT_ORDER_GATE_TIMEOUT_MS","4000");
        return builder.start();
    }

    private HttpRequest.Builder request(int target, String path, String token) {
        return HttpRequest.newBuilder(URI.create("https://localhost:" + target + path))
                .timeout(Duration.ofSeconds(6)).header("Authorization","Bearer " + token)
                .header("X-Correlation-Id","trace");
    }

    private JsonNode call(HttpRequest req, int expected) throws Exception {
        var reply = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(expected,reply.statusCode(),req.method() + " " + req.uri().getPath());
        return json.readTree(reply.body());
    }

    @Test
    @org.junit.jupiter.api.Order(1)
    void exactPaymentProofAfterCommittedClosureSend(@TempDir Path temp) throws Exception {
        withOwner(temp, PAYMENT, PORT, null, () -> {
            var payment = new JdbcTemplate(new DriverManagerDataSource(PAYMENT.getJdbcUrl(),
                    PAYMENT.getUsername(), PAYMENT.getPassword()));
            assertEquals("closure_payment",payment.queryForObject("SELECT current_database()",String.class));
            assertEquals(1,payment.update("UPDATE payment_write_mode SET mode='CANONICAL' WHERE singleton"));
            exercise(payment);
        });
    }

    interface Scenario { void run() throws Exception; }

    private void withOwner(Path temp, PostgreSQLContainer<?> database, int target, String cohort,
            Scenario scenario) throws Exception {
        var process = launch(temp, database, target, cohort);
        try (AutoCloseable cleanup = () -> {
            process.destroy();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            }
        }) {
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            var health = HttpRequest.newBuilder(URI.create("https://localhost:" + target + "/actuator/health"))
                    .timeout(Duration.ofSeconds(3)).GET().build();
            while (true) {
                assertTrue(process.isAlive() && System.nanoTime() < deadline, "Owner failed to start");
                try {
                    if (HTTP.send(health,HttpResponse.BodyHandlers.discarding()).statusCode()==200) break;
                } catch (IOException starting) {
                    // TLS connector is not listening yet.
                }
                Thread.sleep(200);
            }
            scenario.run();
        }
    }

    private void exercise(JdbcTemplate payment) throws Exception {
        var fixture = new ClosureBindingLookupIntegrationTests();
        fixture.jdbc=jdbc;
        fixture.json=json;
        fixture.originalOnly=true;
        var target = fixture.seed("CAPTURE",null,null).original();
        var owner = new Owner(fixture.token,7);
        UUID step = runtime.prepare(target.orderId(),target.intentId(),owner);
        var slot = retry.await(step,owner).orElseThrow();
        var sent = runtime.execute(slot,owner).orElseThrow();
        assertEquals(200,sent.httpStatus());
        assertTrue(runtime.execute(slot,owner).isEmpty());
        var b = new ClosureHistory(jdbc,json).load(target.intentId(),true,false);
        var c = b.original();
        var path = "/internal/v1/journal-proofs/" + c.intentId() + "/versions/1?operation=CAPTURE&commandId=";
        var read = request(PORT,path + c.commandId(),TO_PAYMENT).GET().build();
        call(request(PORT,path + UUID.randomUUID(),TO_PAYMENT).GET().build(),404);
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM verified_evidence",Integer.class));
        var proof = call(read,200);
        assertEquals("NO_EFFECT",proof.required("status").asText());
        assertEquals(1,proof.required("resourceVersion").asInt());
        assertTrue(b.closureRequestHash().equals(proof.at("/closure/closureRequestHash").asText()));
        assertEquals(7,proof.at("/tombstone/closedGeneration").asInt());
        verifyReplay(b,owner);
        assertTrue(proof.equals(call(read,200)));
        accept(proof,TO_ORDER);
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM covered_order_evidence WHERE intent_id=?",
                Integer.class,c.intentId()));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM saga_attempts WHERE kind='SEND'",Integer.class));
        var decision = payment.queryForMap("SELECT invocation_id,target_transaction_id,decision_id FROM payment_closure_decisions");
        assertTrue(decision.equals(jdbc.queryForMap("""
                SELECT invocation_id,target_transaction_id,decision_id FROM gate_invocations WHERE decision='ACCEPTED'
                """)));
        assertEquals(1,payment.queryForObject("SELECT count(*) FROM closure_tombstones",Integer.class));
        assertEquals(0,payment.queryForObject("SELECT count(*) FROM payment_ledger",Integer.class));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM outbox_events",Integer.class));
    }

    private void verifyReplay(ClosureBindingLookup.Binding b, Owner owner) throws Exception {
        var c = b.original();
        boolean inventory = "inventory-service".equals(b.destination());
        int target = inventory ? INVENTORY_PORT : PORT;
        String token = inventory ? TO_INVENTORY : TO_PAYMENT;
        var current = request(target,"/internal/v1/operation-closures/" + c.closureId(),token).GET().build();
        var response = call(current,200);
        ObjectNode wire = json.valueToTree(c);
        wire.put("claimToken",owner.token().toString()).put("generation",owner.generation());
        var replay = request(target,"/internal/v1/operation-closures",token)
                .header("Content-Type","application/json").header("Idempotency-Key",b.closureKey())
                .header("X-Command-Id",c.commandId().toString())
                .header("X-Closure-Intent-Id",b.closureIntentId().toString())
                .header("X-Closure-Command-Id",b.closureCommandId().toString())
                .header("X-Closure-Request-Hash",b.closureRequestHash())
                .POST(HttpRequest.BodyPublishers.ofString(wire.toString())).build();
        assertTrue(response.equals(call(replay,200)));
    }

    private void accept(JsonNode proof, String token) throws Exception {
        ObjectNode envelope = proof.deepCopy();
        envelope.remove(List.of("result","commandKey","closure","tombstone"));
        String key = "evidence:" + proof.required("sourceService").asText() + ":"
                + proof.required("operation").asText() + ":" + proof.required("evidenceId").asText() + ":v1";
        var post = request(port,"/internal/v1/saga/evidence",token)
                .header("Content-Type","application/json").header("Idempotency-Key",key)
                .header("X-Command-Id",proof.required("commandId").asText())
                .POST(HttpRequest.BodyPublishers.ofString(envelope.toString())).build();
        var first = call(post,202);
        assertEquals("ACCEPTED",first.required("disposition").asText());
        var second = call(post,202);
        assertEquals("DUPLICATE",second.required("disposition").asText());
        assertEquals(first.required("receivedAt"),second.required("receivedAt"));
    }

    private ForwardHttpClient client(int target, String token) {
        return new ForwardHttpClient(URI.create("https://localhost:" + target),token,
                Duration.ofSeconds(5),HTTP.sslContext(),json);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    @EnabledIfSystemProperty(named="test.closure.inventory.jar", matches=".+")
    void realEffectFoundNeedsIndependentCaptureProof(boolean originalFirst, @TempDir Path temp) throws Exception {
        try (var stock = new PostgreSQLContainer<>("postgres:16-alpine").withPassword(randomBearer())) {
            stock.start();
            withOwner(temp,stock,INVENTORY_PORT,null,() -> {
                String id = UUID.randomUUID().toString();
                var inventory = new JdbcTemplate(new DriverManagerDataSource(stock.getJdbcUrl(),
                        stock.getUsername(),stock.getPassword()));
                inventory.update("""
                        INSERT INTO inventory(product_id,sku,store_id,product_name,on_hand_quantity)
                        VALUES (?, 'SKU-1', ?, 'Fixture', 10)
                        """,UUID.randomUUID(),id);
                String order = createOrder(id);
                var runner = new ForwardRunner(sagas,new ForwardSagaOrchestrator(sagas,persistence,
                        client(INVENTORY_PORT,TO_INVENTORY),client(PORT,TO_PAYMENT)),progress);
                var handle = runner.claimNext(Duration.ofMinutes(2)).orElseThrow();
                assertEquals(order,handle.orderId());
                assertEquals(ForwardRunner.Outcome.OBSERVED,runner.runOnce(handle));
                var saga = sagas.findByOrderId(order).orElseThrow().sagaId();
                var reserve = sagas.findSteps(saga).get(0);
                var rid = json.readTree(reserve.requestPayload()).required("intentId").asText();
                accept(call(request(INVENTORY_PORT,"/internal/v1/journal-proofs/" + rid
                        + "/versions/1?operation=RESERVE&commandId=" + reserve.commandId(),TO_INVENTORY)
                        .GET().build(),200),FROM_INVENTORY);
                assertEquals(ForwardRunner.Outcome.ADVANCED,runner.runOnce(handle));
                var attempt = persistence.findCurrentAttempt(order).orElseThrow().attemptId();
                var payment = new JdbcTemplate(new DriverManagerDataSource(PAYMENT.getJdbcUrl(),
                        PAYMENT.getUsername(),PAYMENT.getPassword()));
                withOwner(java.nio.file.Files.createDirectory(temp.resolve("payment")),PAYMENT,PORT,
                        order + ":" + attempt,() -> {
                    payment.update("UPDATE payment_write_mode SET mode='CANONICAL' WHERE mode<>'CANONICAL'");
                    payment.update("""
                            INSERT INTO mock_accounts(account_id,principal_id,currency,balance)
                            VALUES (?,?,'VND',500)
                            """,id,id);
                    assertEquals(ForwardRunner.Outcome.OBSERVED,runner.runOnce(handle));
                    var owner = new Owner(handle.claim().token(),handle.claim().generation());
                    // Simulate the TTL boundary with the actual committed SEND still missing its receipt.
                    jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?",order);
                    verifyFound(payment,owner,order,attempt,originalFirst);
                });
            });
        }
    }

    private void verifyFound(JdbcTemplate payment,Owner owner,String order,UUID attempt,boolean originalFirst)
            throws Exception {
        UUID original = jdbc.queryForObject("SELECT intent_id FROM payment_attempts WHERE attempt_id=?",UUID.class,attempt);
        UUID step = runtime.prepare(order,original,owner);
        var slot = retry.await(step,owner).orElseThrow();
        var sent = runtime.execute(slot,owner).orElseThrow();
        assertEquals(200,sent.httpStatus());
        assertTrue(runtime.execute(slot,owner).isEmpty());
        var b = new ClosureHistory(jdbc,json).load(original,true,false);
        var c = b.original();
        String base = "/internal/v1/journal-proofs/" + original + "/versions/";
        String suffix = "?operation=CAPTURE&commandId=" + c.commandId();
        var readO = request(PORT,base + "1" + suffix,TO_PAYMENT).GET().build();
        var readC = request(PORT,base + "2" + suffix,TO_PAYMENT).GET().build();
        var o = call(readO,200);
        var closure = call(readC,200);
        assertEquals("SUCCEEDED",o.required("status").asText());
        assertEquals("EFFECT_FOUND",closure.required("status").asText());
        assertEquals(1,o.required("resourceVersion").asInt());
        assertEquals(2,closure.required("resourceVersion").asInt());
        assertTrue(c.payloadHash().equals(o.required("commandPayloadHash").asText()));
        assertTrue(b.closureRequestHash().equals(closure.at("/closure/closureRequestHash").asText()));
        assertEquals(attempt.toString(),o.required("attemptId").asText());
        assertTrue(o.required("result").required("paymentId").equals(closure.required("closure").required("effectId")));
        call(request(PORT,base + "1?operation=CAPTURE&commandId=" + UUID.randomUUID(),TO_PAYMENT).GET().build(),404);
        verifyReplay(b,owner);
        assertTrue(o.equals(call(readO,200)));
        assertTrue(closure.equals(call(readC,200)));
        accept(originalFirst ? o : closure,TO_ORDER);
        String evidence = "SELECT evidence_id FROM verified_evidence WHERE intent_id=? AND status=?";
        UUID first = jdbc.queryForObject(evidence,UUID.class,original,originalFirst ? "SUCCEEDED" : "EFFECT_FOUND");
        assertFalse(retry.complete(step,owner,sent.attemptId(),Observation.SUCCEEDED,first,null));
        accept(originalFirst ? closure : o,TO_ORDER);
        UUID decision = jdbc.queryForObject(evidence,UUID.class,original,"EFFECT_FOUND");
        var stale = new Owner(owner.token(),owner.generation()-1);
        assertFalse(retry.complete(step,stale,sent.attemptId(),Observation.SUCCEEDED,decision,null));
        assertFalse(retry.complete(step,owner,UUID.randomUUID(),Observation.SUCCEEDED,decision,null));
        assertTrue(retry.complete(step,owner,sent.attemptId(),Observation.SUCCEEDED,decision,null));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM saga_attempts WHERE step_id=? AND kind='SEND'",
                Integer.class,step));
        var accepted = jdbc.queryForMap("""
                SELECT invocation_id,target_transaction_id,decision_id,generation FROM gate_invocations
                WHERE intent_id=? AND decision='ACCEPTED'
                """,b.closureIntentId());
        assertTrue(accepted.equals(payment.queryForMap("""
                SELECT invocation_id,target_transaction_id,decision_id,generation FROM payment_closure_decisions
                WHERE original_intent_id=? AND resource_version=2
                """,original)), "Closure must reference the winning Gate transaction");
        assertEquals(0,payment.queryForObject("SELECT count(*) FROM closure_tombstones WHERE attempt_id=?",
                Integer.class,attempt));
        assertEquals(attempt,persistence.findCurrentAttempt(order).orElseThrow().attemptId());
        assertEquals(1,payment.queryForObject("SELECT count(*) FROM payment_ledger WHERE attempt_id=? AND direction='DEBIT'",Integer.class,attempt));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM payment_attempts WHERE obligation_id=?",Integer.class,c.obligationId()));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM gate_invocations WHERE intent_id=?",Integer.class,b.closureIntentId()));
        assertEquals("PENDING",jdbc.queryForObject("SELECT status FROM orders WHERE order_id=?",String.class,order));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM outbox_events",Integer.class));
    }

    private String createOrder(String id) {
        jdbc.update("""
                INSERT INTO users(principal_id,username,password_hash,roles,status)
                VALUES (?,?,?,ARRAY['CUSTOMER'],'ACTIVE')
                """,id,id,"fixture-only");
        jdbc.update("""
                INSERT INTO product_catalog(store_id,sku,product_name,unit_price,currency,active)
                VALUES (?,'SKU-1','Fixture',100,'VND',true)
                """,id);
        var principal = org.mockito.Mockito.mock(OrderPrincipal.class);
        org.mockito.Mockito.when(principal.principalId()).thenReturn(id);
        org.mockito.Mockito.when(principal.roles()).thenReturn(List.of("CUSTOMER"));
        var result = orders.create(new CreateOrderRequest(id,List.of(new ItemRequest("SKU-1",1)),
                "MOCK_BALANCE",true),principal,id,"trace");
        assertEquals(202,result.status());
        return result.body().required("orderId").asText();
    }

    @Test
    @EnabledIfSystemProperty(named="test.closure.inventory.jar", matches=".+")
    void reserveSendWithoutOwnerReceiptNeedsActualTombstone(@TempDir Path temp) throws Exception {
        try (var stock = new PostgreSQLContainer<>("postgres:16-alpine").withPassword(randomBearer())) {
            stock.start();
            withOwner(temp,stock,INVENTORY_PORT,"reserve-closure",() -> {
                String order = createOrder(UUID.randomUUID().toString());
                // Drop O before owner intake. Its durable SEND alone does not prove absence of an effect.
                var runner = new ForwardRunner(sagas,new ForwardSagaOrchestrator(sagas,persistence,
                        client(freePort(),TO_INVENTORY),null),progress);
                var handle = runner.claimNext(Duration.ofSeconds(30)).orElseThrow();
                assertEquals(order,handle.orderId());
                assertEquals(ForwardRunner.Outcome.UNRESOLVED,runner.runOnce(handle));
                var saga = sagas.findByOrderId(order).orElseThrow().sagaId();
                var reserve = sagas.findSteps(saga).get(0);
                UUID original = UUID.fromString(json.readTree(reserve.requestPayload()).required("intentId").asText());
                var read = request(INVENTORY_PORT,"/internal/v1/journal-proofs/" + original
                        + "/versions/1?operation=RESERVE&commandId=" + reserve.commandId(),TO_INVENTORY).GET().build();
                call(read,404);
                assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE order_id=?",Integer.class,order));
                jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?",order);
                var claim = machine.claimExpired(order,handle.claim().token(),handle.claim().generation());
                assertNotNull(claim);
                var owner = new Owner(claim.token(),claim.generation());
                var step = runtime.prepare(order,original,owner);
                var waiter = retry.await(step,owner).orElseThrow();
                var send = runtime.execute(waiter,owner).orElseThrow();
                assertEquals(200,send.httpStatus());
                assertTrue(runtime.execute(waiter,owner).isEmpty());
                var binding = new ClosureHistory(jdbc,json).load(original,true,false);
                verifyReplay(binding,owner);
                var proof = call(read,200);
                assertEquals("NO_EFFECT",proof.required("status").asText());
                assertEquals(1,proof.required("resourceVersion").asInt());
                assertTrue(binding.closureRequestHash().equals(proof.at("/closure/closureRequestHash").asText()));
                assertTrue(reserve.payloadHash().equals(proof.required("commandPayloadHash").asText()));
                assertEquals(claim.generation(),proof.at("/tombstone/closedGeneration").asLong());
                assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE order_id=?",Integer.class,order));
                accept(proof,FROM_INVENTORY);
                UUID verified = jdbc.queryForObject("SELECT evidence_id FROM covered_order_evidence WHERE intent_id=? AND status='NO_EFFECT'",
                        UUID.class,original);
                assertTrue(retry.complete(step,owner,send.attemptId(),Observation.SUCCEEDED,verified,null));
                var inventory = new JdbcTemplate(new DriverManagerDataSource(stock.getJdbcUrl(),stock.getUsername(),stock.getPassword()));
                assertEquals(1,inventory.queryForObject("SELECT count(*) FROM inventory_closure_tombstones",Integer.class));
                assertEquals(0,inventory.queryForObject("SELECT count(*) FROM reservations",Integer.class));
                assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM gate_invocations WHERE intent_id=? AND decision='ACCEPTED'",
                        Integer.class,binding.closureIntentId()));
                assertEquals("EXPIRING",jdbc.queryForObject("SELECT status FROM orders WHERE order_id=?",String.class,order));
                assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE order_id=?",Integer.class,order));
            });
        }
    }

    @Autowired com.example.orderworkflow.order.service.OrderStateMachine machine;
}
