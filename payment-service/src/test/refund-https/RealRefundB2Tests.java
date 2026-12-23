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
class RealRefundB2Tests {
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
    @Autowired com.example.orderworkflow.order.service.OrderStateMachine machine;
    @Autowired org.springframework.beans.factory.config.AutowireCapableBeanFactory beans;
    private Process ownerJvm;
    private final boolean failed = Boolean.getBoolean("fixture.failed");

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
        env.put("TEMP",temp.toString());
        env.put("TMP",temp.toString());
        if (!inventory) {
            var args = builder.command();
            args.remove("-jar");
            args.remove(jar.toString());
            args.addAll(List.of("-Dloader.path=" + System.getProperty("refund.classes"),
                    "-Dloader.main=com.example.orderworkflow.refundfixture.RefundFixtureLauncher",
                    "-cp",jar.toString(),"org.springframework.boot.loader.launch.PropertiesLauncher"));
            env.put("SPRING_PROFILES_ACTIVE","integration");
            env.put("PAYMENT_REFUND_HTTP_FIXTURE_COHORT",cohort);
            env.put("PAYMENT_EVIDENCE_DELIVERY_FIXTURE_SENDER_ENABLED","true");
            env.put("PAYMENT_EVIDENCE_DELIVERY_ORDER_ORIGIN","https://localhost:" + port);
        }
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
        ownerJvm = builder.start();
        signal(failed ? "FAILED" : "SUCCEEDED");
        return ownerJvm;
    }

    private void signal(String command) throws IOException {
        ownerJvm.getOutputStream().write((command + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ownerJvm.getOutputStream().flush();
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

    @Test
    @EnabledIfSystemProperty(named="test.closure.inventory.jar", matches=".+")
    void realRefund(@TempDir Path temp) throws Exception {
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
                    signal("SEND");
                    waitEvidence(order,"CAPTURE");
                    UUID evidence = jdbc.queryForObject("SELECT evidence_id FROM verified_evidence WHERE order_id=? AND operation='CAPTURE'",UUID.class,order);
                    assertTrue(persistence.applyCaptureEvidence(order, owner.token(), owner.generation(), evidence));
                    jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?",order);
                    var expiry = machine.claimExpired(order,owner.token(),owner.generation());
                    assertNotNull(expiry);
                    var probe = new RefundProbe(beans,order);
                    probe.admit(expiry);
                    probe.admit(expiry);
                    var before = proof(payment,"CAPTURE");
                    probe.send();
                    verifyRefund(temp,payment,order,attempt,expiry,probe,before);
                });
            });
        }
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

    private void waitEvidence(String order,String operation) {
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(12)).until(() ->
                jdbc.queryForObject("SELECT count(*) FROM verified_evidence WHERE order_id=? AND operation=?",
                        Integer.class,order,operation)==1);
    }

    private JsonNode proof(JdbcTemplate payment,String op) throws Exception {
        String path=payment.queryForObject("""
                SELECT '/internal/v1/journal-proofs/'||intent_id||'/versions/'||resource_version||
                       '?operation='||operation||'&commandId='||command_id
                FROM payment_journal_proof_history WHERE operation=?
                """,String.class,op);
        return call(request(PORT,path,TO_PAYMENT).GET().build(),200);
    }

    private UUID journalId(JdbcTemplate payment, String operation, UUID attempt, JsonNode proof) {
        return payment.queryForObject("""
                SELECT journal_id FROM payment_journal_proof_history
                WHERE operation=? AND intent_id=? AND command_id=? AND attempt_id=? AND resource_version=?
                """, UUID.class, operation, UUID.fromString(proof.required("intentId").asText()),
                UUID.fromString(proof.required("commandId").asText()), attempt, proof.required("resourceVersion").asInt());
    }

    private boolean reclaimedDuplicate(JdbcTemplate payment, UUID journalId) {
        return payment.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM payment_evidence_delivery
                    WHERE journal_id=? AND state='DELIVERED' AND attempt_count=2 AND receipt_disposition='DUPLICATE')
                """, Boolean.class, journalId);
    }

    private void verifyRefund(Path temp, JdbcTemplate payment,String order,UUID attempt,SagaPersistenceRepository.Claim expiry,
            RefundProbe probe, JsonNode before) throws Exception {
        String expected=failed ? "FAILED" : "SUCCEEDED";
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                payment.queryForObject("SELECT count(*) FROM refund_obligations WHERE status=?",Integer.class,expected)==1);
        var historical=proof(payment,"REFUND");
        assertEquals(2,historical.required("resourceVersion").asInt());
        assertEquals(expected,historical.required("status").asText());
        assertEquals(attempt.toString(),historical.required("attemptId").asText());
        String paymentId=historical.required("resourceId").asText();
        String rid=historical.at("/result/refundId").asText();
        String key=historical.required("commandKey").asText();
        String path="/internal/v1/payments/";
        UUID refundJournal = journalId(payment, "REFUND", attempt, historical);
        UUID captureJournal = journalId(payment, "CAPTURE", attempt, before);
        assertNotEquals(captureJournal, refundJournal);
        // Leave a real claim outstanding. Submit the proof independently after restart.
        signal("CLAIM_AND_EXIT");
        assertTrue(ownerJvm.waitFor(20, TimeUnit.SECONDS));
        assertEquals(0, ownerJvm.exitValue());
        withOwner(java.nio.file.Files.createDirectory(temp.resolve("restart")), PAYMENT, PORT,
                order + ":" + attempt, () -> {
            accept(historical, TO_ORDER);
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(25)).until(() ->
                    payment.queryForObject("""
                            SELECT count(*) FROM payment_evidence_delivery
                            WHERE journal_id=? AND state='IN_FLIGHT' AND lease_until<=clock_timestamp()
                            """, Integer.class, refundJournal)==1);
            var snapshot=call(request(PORT,path+"refunds/"+rid,TO_PAYMENT).GET().build(),200);
            assertEquals(10,snapshot.size());
            assertEquals(expected,snapshot.required("status").asText());
            assertEquals(failed,snapshot.required("refundedAt").isNull());
            assertEquals(snapshot,call(request(PORT,path+"refunds/by-idempotency-key/"+key.replace(":","%3A"),TO_PAYMENT).GET().build(),200));
            var wire=json.createObjectNode().put("orderId",order).put("commandId",historical.required("commandId").asText())
                    .put("intentId",historical.required("intentId").asText()).put("reason","ORDER_EXPIRED")
                    .put("claimToken",expiry.token().toString()).put("generation",expiry.generation())
                    .put("correlationId","trace").put("payloadHash",historical.required("commandPayloadHash").asText());
            var post=request(PORT,path+paymentId+"/refunds",TO_PAYMENT).header("Content-Type","application/json")
                    .header("Idempotency-Key",key).header("X-Command-Id",wire.required("commandId").asText())
                    .POST(HttpRequest.BodyPublishers.ofString(wire.toString())).build();
            assertEquals(snapshot,call(post,200));
            call(HttpRequest.newBuilder(post, (name, value) -> !name.equalsIgnoreCase("Authorization"))
                    .header("Authorization","Bearer " + randomBearer()).build(),401);
            var changed = new java.util.TreeMap<String,String>();
            changed.put("operation","REFUND");
            changed.put("paymentId",paymentId);
            wire.put("reason","ORDER_FAILED");
            for (String field : List.of("orderId","commandId","intentId","reason")) {
                changed.put(field,wire.required(field).asText());
            }
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            wire.put("payloadHash",java.util.HexFormat.of().formatHex(digest.digest(json.writeValueAsBytes(changed))));
            call(HttpRequest.newBuilder(post,(name,value) -> true)
                    .POST(HttpRequest.BodyPublishers.ofString(wire.toString())).build(),409);
            call(request(PORT,path+"refunds/"+rid,randomBearer()).GET().build(),401);
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM gate_invocations WHERE intent_id=? AND decision='ACCEPTED'",
                    Integer.class,UUID.fromString(historical.required("intentId").asText())));
            signal("SEND");
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(15)).until(() ->
                    reclaimedDuplicate(payment, refundJournal));
            // A table-wide predicate would also match when given the unrelated Capture journal.
            assertFalse(reclaimedDuplicate(payment, captureJournal));
            waitEvidence(order,"REFUND");
            probe.admit(expiry);
            assertEquals(failed ? "OPEN":"CLOSED",jdbc.queryForObject(
                    "SELECT status FROM saga_obligations WHERE order_id=? AND type='PAYMENT_REFUND'",String.class,order));
            assertEquals(failed ? 1 : 0,jdbc.queryForObject(
                    "SELECT count(*) FROM saga_audit WHERE order_id=? AND action='REFUND_MANUAL'",Integer.class,order));
            assertEquals(failed ? "MANUAL_INTERVENTION":"FINAL_OUTCOME",jdbc.queryForObject(
                    "SELECT retry_reason FROM saga_steps WHERE operation='REFUND' AND intent_id=? AND attempt_count=1 AND next_attempt_at IS NULL AND next_query_at IS NULL",
                    String.class, UUID.fromString(historical.required("intentId").asText())));
            assertEquals(failed ? 0 : 1,payment.queryForObject("SELECT count(*) FROM payment_ledger WHERE direction='CREDIT'",Integer.class));
            assertEquals(1,payment.queryForObject("SELECT count(*) FROM payment_ledger WHERE direction='DEBIT'",Integer.class));
            assertEquals(failed ? 400 : 500,payment.queryForObject("SELECT balance FROM mock_accounts",Integer.class));
            assertEquals(before,proof(payment,"CAPTURE"));
            assertEquals(historical,proof(payment,"REFUND"));
            assertEquals(2, payment.queryForObject("""
                    SELECT count(*) FROM payment_evidence_delivery
                    WHERE journal_id IN (?, ?) AND state='DELIVERED'
                    """, Integer.class, captureJournal, refundJournal));
        });
        System.out.println("Refund B2 verified "+expected+" debit=1 credit="+(failed?0:1)+" delivery=2");
    }
}
