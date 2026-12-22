package com.example.orderworkflow.order.repository;

import static com.example.orderworkflow.order.repository.ClosureTestTls.*;
import static org.junit.jupiter.api.Assertions.*;

import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
class RealPaymentClosureIntegrationTests {
    @Container static final PostgreSQLContainer<?> ORDER = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final PostgreSQLContainer<?> PAYMENT = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("closure_payment").withPassword(randomBearer());
    private static final String TO_PAYMENT = randomBearer();
    private static final String TO_ORDER = randomBearer();
    private static final int PORT = freePort();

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

    private Process launch(Path temp) throws IOException {
        var jar = Path.of(System.getProperty("test.closure.payment.jar")).toRealPath();
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1", "-Djavax.net.ssl.trustStore=" + KEYSTORE,
                "-Djavax.net.ssl.trustStorePassword=" + TLS_PASSWORD, "-jar", jar.toString())
                .directory(temp.toFile()).redirectErrorStream(true).redirectOutput(temp.resolve("payment.log").toFile());
        var env = builder.environment();
        env.clear();
        env.put("SPRING_FLYWAY_ENABLED","true");
        env.put("SPRING_SQL_INIT_MODE","never");
        env.put("SPRING_SECURITY_USER_PASSWORD",randomBearer());
        env.put("SPRING_DATASOURCE_URL", PAYMENT.getJdbcUrl());
        env.put("SPRING_DATASOURCE_USERNAME", PAYMENT.getUsername());
        env.put("SPRING_DATASOURCE_PASSWORD", PAYMENT.getPassword());
        env.put("SERVER_ADDRESS","127.0.0.1");
        env.put("SERVER_PORT", Integer.toString(PORT));
        env.put("SERVER_SSL_ENABLED","true");
        env.put("SERVER_SSL_KEY_STORE",KEYSTORE.toUri().toString());
        env.put("SERVER_SSL_KEY_STORE_PASSWORD",TLS_PASSWORD);
        env.put("SERVER_SSL_KEY_STORE_TYPE","PKCS12");
        env.put("MANAGEMENT_HEALTH_RABBIT_ENABLED","false");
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
    void exactPaymentProofAfterCommittedClosureSend(@TempDir Path temp) throws Exception {
        var process = launch(temp);
        try (AutoCloseable cleanup = () -> {
            process.destroy();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            }
        }) {
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            var health = HttpRequest.newBuilder(URI.create("https://localhost:" + PORT + "/actuator/health"))
                    .timeout(Duration.ofSeconds(3)).GET().build();
            while (true) {
                assertTrue(process.isAlive() && System.nanoTime() < deadline, "Payment failed to start");
                try {
                    if (HTTP.send(health,HttpResponse.BodyHandlers.discarding()).statusCode()==200) break;
                } catch (IOException starting) {
                    // TLS connector is not listening yet.
                }
                Thread.sleep(200);
            }
            var payment = new JdbcTemplate(new DriverManagerDataSource(PAYMENT.getJdbcUrl(),
                    PAYMENT.getUsername(), PAYMENT.getPassword()));
            assertEquals("closure_payment",payment.queryForObject("SELECT current_database()",String.class));
            assertEquals(1,payment.update("UPDATE payment_write_mode SET mode='CANONICAL' WHERE singleton"));
            exercise(payment);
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
        var current = request(PORT,"/internal/v1/operation-closures/" + c.closureId(),TO_PAYMENT).GET().build();
        var response = call(current,200);
        ObjectNode wire = json.valueToTree(c);
        wire.put("claimToken",fixture.token.toString()).put("generation",7);
        var replay = request(PORT,"/internal/v1/operation-closures",TO_PAYMENT)
                .header("Content-Type","application/json").header("Idempotency-Key",b.closureKey())
                .header("X-Command-Id",c.commandId().toString())
                .header("X-Closure-Intent-Id",b.closureIntentId().toString())
                .header("X-Closure-Command-Id",b.closureCommandId().toString())
                .header("X-Closure-Request-Hash",b.closureRequestHash())
                .POST(HttpRequest.BodyPublishers.ofString(wire.toString())).build();
        assertTrue(response.equals(call(replay,200)));
        assertTrue(proof.equals(call(read,200)));
        var envelope = (ObjectNode) proof.deepCopy();
        envelope.remove(List.of("result","commandKey","closure","tombstone"));
        var submit = request(port,"/internal/v1/saga/evidence",TO_ORDER)
                .header("Content-Type","application/json").header("X-Command-Id",c.commandId().toString())
                .header("Idempotency-Key","evidence:payment-service:CAPTURE:" + proof.required("evidenceId").asText()+":v1")
                .POST(HttpRequest.BodyPublishers.ofString(envelope.toString())).build();
        var first = call(submit,202);
        assertEquals("ACCEPTED", first.required("disposition").asText());
        var duplicate = call(submit,202);
        assertEquals("DUPLICATE",duplicate.required("disposition").asText());
        assertEquals(first.required("receivedAt"),duplicate.required("receivedAt"));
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
}
