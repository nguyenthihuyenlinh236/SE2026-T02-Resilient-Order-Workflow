package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.orderworkflow.payment.PaymentServiceApplication;
import com.example.orderworkflow.payment.repository.PaymentWriteModeRepository;
import com.example.orderworkflow.payment.service.EvidenceHttpsFixture.Reply;
import com.example.orderworkflow.payment.service.EvidenceHttpsFixture.Request;
import com.example.orderworkflow.payment.service.PaymentEvidenceSchedulerConfiguration.DynamicFixtureDatabase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/** Actual Payment processes, disposable PostgreSQL, scripted Order HTTPS peer. */
class PaymentDynamicRestartTests {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DB = "gate_payment_0123456789abcdef0123456789abcdef";
    private static final String LOGIN = "fixture_0123456789abcdef";
    private static final String OWNER = "OWNER-1";
    private static final String INBOUND = "i".repeat(48);
    private static final String OUTBOUND = "o".repeat(48);
    private static final String RECEIVED = "2026-12-23T00:00:00Z";
    private static final String EVIDENCE = "/internal/v1/saga/evidence";
    private final UUID session = UUID.randomUUID();
    @TempDir Path temp;
    private JdbcTemplate jdbc;
    private HttpClient client;
    private String endpoint;
    private final AtomicReference<Throwable> peerFailure = new AtomicReference<>();

    // Run only in the child. Identity is pinned by the parent before either launch.
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String origin = args[5];
        String store = args[6];
        char[] password = EvidenceHttpsFixture.STORE_PASSWORD.toCharArray();
        var keys = java.security.KeyStore.getInstance(Path.of(store).toFile(), password);
        var trust = java.security.KeyStore.getInstance("PKCS12");
        trust.load(null,password);
        trust.setCertificateEntry("peer",keys.getCertificate(keys.aliases().nextElement()));
        var trustPath = Path.of(args[7] + ".p12");
        try (var out = Files.newOutputStream(trustPath)) { trust.store(out,password); }
        System.setProperty("javax.net.ssl.trustStore", trustPath.toString());
        System.setProperty("javax.net.ssl.trustStorePassword", EvidenceHttpsFixture.STORE_PASSWORD);
        var database = new DynamicFixtureDatabase(port, DB, LOGIN, System.getenv("FIXTURE_DB_PASSWORD"),
                args[1], Long.parseLong(args[2]), Long.parseLong(args[3]), UUID.fromString(args[4]), OWNER, 2);
        var app = new SpringApplication(PaymentServiceApplication.class);
        app.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("dataSource", database));
        var context = (ServletWebServerApplicationContext) app.run(
                "--spring.profiles.active=payment-evidence-it", "--server.address=127.0.0.1", "--server.port=0",
                "--server.ssl.enabled=true", "--server.ssl.key-store=" + Path.of(store).toUri(),
                "--server.ssl.key-store-password=" + EvidenceHttpsFixture.STORE_PASSWORD,
                "--server.ssl.key-store-type=PKCS12",
                "--spring.flyway.enabled=false", "--spring.sql.init.mode=never",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + port + "/" + DB,
                "--spring.datasource.username=" + LOGIN,
                "--payment.capture.http.demo-admission-enabled=true", "--payment.capture.http.fixture-cohort=",
                "--payment.capture.http.authority-origin=" + origin, "--PAYMENT_ORDER_GATE_ORIGIN=" + origin,
                "--payment.evidence-delivery.scheduler.enabled=true",
                "--payment.evidence-delivery.fixture-sender-enabled=true",
                "--payment.evidence-delivery.fixture-enqueue-enabled=true",
                "--payment.evidence-delivery.fixture-capture-cohort=",
                "--payment.evidence-delivery.order-origin=" + origin,
                "--payment.evidence-delivery.ssl-bundle=fixture",
                "--spring.ssl.bundle.jks.fixture.truststore.location=" + trustPath.toUri(),
                "--spring.ssl.bundle.jks.fixture.truststore.password=" + EvidenceHttpsFixture.STORE_PASSWORD,
                "--spring.ssl.bundle.jks.fixture.truststore.type=PKCS12",
                "--ORDER_INTERNAL_PAYMENT_TOKEN=" + OUTBOUND, "--PAYMENT_INTERNAL_ORDER_TOKEN=" + INBOUND);
        if (context.getBean(javax.sql.DataSource.class) != database) throw new IllegalStateException("Wrong datasource");
        try (context) {
            Files.writeString(Path.of(args[7]), Integer.toString(context.getWebServer().getPort()));
            System.in.read();
        }
        System.out.println("D01 graceful Spring shutdown complete");
    }

    private Process launch(PostgreSQLContainer<?> pg, EvidenceHttpsFixture peer, String name) throws Exception {
        var ready = temp.resolve(name);
        var pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                getClass().getName(), pg.getFirstMappedPort().toString(),
                jdbc.queryForObject("SELECT system_identifier::text FROM pg_control_system()",String.class),
                jdbc.queryForObject("SELECT oid::text FROM pg_database WHERE datname=current_database()",String.class),
                jdbc.queryForObject("SELECT oid::text FROM pg_roles WHERE rolname=current_user",String.class),
                session.toString(),peer.origin(),peer.keyStore.toString(),ready.toString());
        pb.environment().put("FIXTURE_DB_PASSWORD",pg.getPassword());
        var child = pb.redirectErrorStream(true).redirectOutput(temp.resolve(name + ".log").toFile()).start();
        try {
            await().atMost(Duration.ofSeconds(120)).failFast(() -> !child.isAlive())
                    .until(() -> Files.exists(ready) && Files.size(ready)>0);
            endpoint = "https://127.0.0.1:" + Files.readString(ready) + "/internal/v1/payments/captures";
            System.out.println("D01 " + name + " pid=" + child.pid() + " session=" + session);
            return child;
        } catch (Throwable failure) {
            child.destroyForcibly().waitFor();
            checkLog(name);
            throw failure;
        }
    }

    private ObjectNode command(String order, String owner) throws Exception {
        var fields = new TreeMap<>(Map.of("operation","CAPTURE","orderId",order,
                "obligationId",UUID.randomUUID().toString(),"attemptId",UUID.randomUUID().toString(),
                "ownerPrincipalId",owner,"amount","100.00","currency","VND",
                "intentId",UUID.randomUUID().toString(),"commandId",UUID.randomUUID().toString()));
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(fields)));
        fields.remove("operation");
        return JSON.<ObjectNode>valueToTree(fields).put("payloadHash",hash).put("correlationId","trace")
                .put("claimToken",UUID.randomUUID().toString()).put("generation",1);
    }

    private JsonNode post(ObjectNode body, int status) throws Exception {
        String key = "payment:capture:" + body.get("obligationId").asText() + ":" + body.get("attemptId").asText() + ":v1";
        var request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(15))
                .header("Content-Type","application/json").header("Authorization","Bearer " + INBOUND)
                .header("X-Command-Id",body.get("commandId").asText()).header("X-Correlation-Id","trace")
                .header("Idempotency-Key",key).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        var response = client.send(request,HttpResponse.BodyHandlers.ofByteArray());
        assertThat(peerFailure.get()).isNull();
        var result = JSON.readTree(response.body());
        assertThat(response.statusCode()).as("Capture %s code=%s", body.get("orderId"),result.path("code")).isEqualTo(status);
        if (status == 200) assertThat(result.required("status").asText()).isEqualTo("SUCCEEDED");
        return result;
    }

    private void expect(EvidenceHttpsFixture peer, String method, String path,
            java.util.function.Function<Request,Reply> answer) {
        peer.replies.add(r -> {
            try {
                assertThat(r.method()).isEqualTo(method);
                assertThat(r.path()).isEqualTo(path);
                assertThat(("Bearer " + OUTBOUND).equals(r.headers().getFirst("Authorization"))).isTrue();
                assertThat(r.headers().getFirst("X-Correlation-Id")).isEqualTo("trace");
                return answer.apply(r);
            } catch (Throwable failure) {
                peerFailure.compareAndSet(null,failure);
                return new Reply(500,"{}");
            }
        });
    }

    private void authority(EvidenceHttpsFixture peer, ObjectNode b, boolean mismatch) {
        expect(peer,"GET","/internal/v1/saga/capture-attempt-authorities/" + b.get("intentId").asText(),r -> {
            assertThat(r.headers().getFirst("X-Command-Id")).isEqualTo(b.get("commandId").asText());
            var grant = b.deepCopy().retain("intentId","commandId","obligationId","attemptId","orderId",
                    "ownerPrincipalId","payloadHash").put("ordinal",1);
            if (mismatch) grant.put("attemptId",UUID.randomUUID().toString());
            return new Reply(200,grant.toString());
        });
    }

    private void admit(EvidenceHttpsFixture peer, ObjectNode b) {
        authority(peer,b,false);
        expect(peer,"POST","/internal/v1/saga/gate-invocations",r -> {
            var gate = r.body();
            for (String k : List.of("orderId","commandId","intentId","attemptId","claimToken","generation","payloadHash"))
                assertThat(gate.required(k)).isEqualTo(b.required(k));
            assertThat(gate.required("operation").asText()).isEqualTo("CAPTURE");
            assertThat(gate.required("destinationService").asText()).isEqualTo("payment-service");
            assertThat(r.headers().getFirst("Idempotency-Key")).isEqualTo(
                    "gate:" + b.get("intentId").asText() + ":" + gate.get("targetTransactionId").asText() + ":v1");
            return new Reply(200,JSON.createObjectNode().put("decision","ACCEPTED").putNull("reasonCode")
                    .put("invocationId",gate.get("invocationId").asText()).put("generation",1)
                    .put("decisionId",UUID.randomUUID().toString()).put("decidedAt",java.time.Instant.now().toString()).toString());
        });
    }

    private Map<String,Object> claim(ObjectNode b) {
        return jdbc.queryForMap("""
                SELECT d.delivery_id,d.claim_token,d.lease_until,d.attempt_count,d.last_attempt_at,
                       p.evidence_id,p.evidence_hash,p.resource_version
                FROM payment_evidence_delivery d
                JOIN payment_journal_proof_history p USING(journal_id)
                JOIN payment_demo_capture_admissions a USING(journal_id)
                JOIN operation_journal j USING(journal_id)
                WHERE d.delivery_id=d.journal_id AND d.state='IN_FLIGHT' AND d.next_action='POST'
                  AND d.lease_until>clock_timestamp() AND d.correlation_id='trace'
                  AND a.session_id=? AND a.principal_id=? AND a.max_attempts=2 AND a.order_id=?
                  AND a.operation='CAPTURE' AND a.attempt_id=? AND a.obligation_id=?
                  AND a.intent_id=? AND a.command_id=? AND a.payload_hash=? AND a.ordinal=1
                  AND p.intent_id=a.intent_id AND p.command_id=a.command_id AND p.attempt_id=a.attempt_id
                  AND p.operation=a.operation AND j.request_hash=a.payload_hash
                """,session,OWNER,b.get("orderId").asText(),uuid(b,"attemptId"),uuid(b,"obligationId"),
                uuid(b,"intentId"),uuid(b,"commandId"),b.get("payloadHash").asText());
    }

    private static UUID uuid(JsonNode b,String key) { return UUID.fromString(b.required(key).asText()); }

    private void evidence(Request r,ObjectNode b,Map<String,Object> row) {
        var body = r.body();
        for (String field : List.of("orderId","attemptId","commandId","intentId"))
            assertThat(body.required(field)).isEqualTo(b.required(field));
        assertThat(body.required("operation").asText()).isEqualTo("CAPTURE");
        assertThat(body.required("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(body.required("evidenceId").asText()).isEqualTo(row.get("evidence_id").toString());
        assertThat(body.required("evidenceHash").asText()).isEqualTo(row.get("evidence_hash"));
        assertThat(body.required("resourceVersion").asText()).isEqualTo(row.get("resource_version").toString());
        assertThat(r.headers().getFirst("X-Command-Id")).isEqualTo(b.required("commandId").asText());
        assertThat(r.headers().getFirst("Idempotency-Key")).isEqualTo("evidence:payment-service:CAPTURE:" + row.get("evidence_id") + ":v1");
        assertThat(row.get("claim_token")).isNotNull();
    }

    private Reply receipt(Request r,String disposition) {
        return new Reply(202,JSON.createObjectNode().put("evidenceId",r.body().get("evidenceId").asText())
                .put("disposition",disposition).put("receivedAt",RECEIVED).toString());
    }

    private List<String> financialState(int n) {
        assertThat(jdbc.queryForObject("SELECT balance FROM mock_accounts WHERE account_id='ACCT-1' AND principal_id=?",
                java.math.BigDecimal.class,OWNER)).isEqualByComparingTo(Integer.toString(250-100*n));
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM payment_ledger l JOIN payment_demo_capture_admissions a
                  ON l.attempt_id=a.attempt_id AND l.obligation_id=a.obligation_id
                WHERE l.account_id='ACCT-1' AND l.direction='DEBIT' AND l.amount=100 AND a.session_id=?
                """,Integer.class,session)).isEqualTo(n);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_evidence_delivery",Integer.class)).isEqualTo(n);
        return List.of("mock_accounts","payment_demo_sessions","payment_obligations","payment_attempts",
                "payment_ledger","operation_journal","payment_journal_proof_history","payment_demo_capture_admissions")
                .stream().map(table -> {
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table,Integer.class))
                            .as(table).isEqualTo(table.equals("mock_accounts") || table.equals("payment_demo_sessions") ? 1 : n);
                    return jdbc.queryForObject("SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t))::text FROM "
                            + table + " t",String.class);
                }).toList();
    }

    private void delivered(ObjectNode b,String disposition,int count) {
        await().atMost(Duration.ofSeconds(40)).failFast(() -> { if (peerFailure.get()!=null) throw new AssertionError(peerFailure.get()); }).until(() ->
                jdbc.queryForObject("""
                        SELECT count(*) FROM payment_evidence_delivery d JOIN payment_demo_capture_admissions a USING(journal_id)
                        WHERE a.session_id=? AND a.attempt_id=? AND d.delivery_id=a.journal_id
                          AND d.state='DELIVERED' AND d.next_action IS NULL AND d.claim_token IS NULL
                          AND d.lease_until IS NULL AND d.attempt_count=? AND d.confirmation_source='POST'
                          AND d.receipt_disposition=? AND d.receipt_received_at=?::timestamptz
                        """,Integer.class,session,uuid(b,"attemptId"),count,disposition,RECEIVED)==1);
    }

    @Test
    void dynamicHttpsReclaimsCommittedCaptureInAnotherJvm() throws Exception {
        try (var pg = new PostgreSQLContainer<>("postgres:16").withDatabaseName(DB).withUsername(LOGIN);
             var peer = new EvidenceHttpsFixture()) {
            pg.start();
            var ds = new DriverManagerDataSource(pg.getJdbcUrl(),LOGIN,pg.getPassword());
            jdbc = new JdbcTemplate(ds);
            jdbc.execute("REVOKE CONNECT ON DATABASE " + DB + " FROM PUBLIC");
            Flyway.configure().dataSource(ds).load().migrate();
            new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(t -> {
                new PaymentWriteModeRepository(jdbc).cutOverToCanonical();
                jdbc.update("INSERT INTO payment_demo_sessions(session_id,principal_id,max_attempts) VALUES(?,?,2)",session,OWNER);
                jdbc.update("""
                        INSERT INTO mock_accounts(account_id,principal_id,currency,balance,version)
                        VALUES('ACCT-1',?,'VND',250,0)
                        """,OWNER);
            });
            client = HttpClient.newBuilder().sslContext(peer.clientTls).build();
            var one = command("ORD-1",OWNER);
            var received = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var original = new AtomicReference<JsonNode>();
            var first = launch(pg,peer,"original");
            JsonNode result;
            Map<String,Object> old;
            List<String> committed;
            try {
                post(command("WRONG","OWNER-2"),409);
                assertThat(peer.requests).isEmpty();
                var bad = command("BAD",OWNER);
                authority(peer,bad,true);
                post(bad,503);
                assertThat(peer.requests).hasSize(1);
                financialState(0);
                admit(peer,one);
                expect(peer,"POST",EVIDENCE,r -> {
                    original.set(r.body());
                    received.countDown();
                    try { release.await(20,TimeUnit.SECONDS); }
                    catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                    return null;
                });
                result = post(one,200);
                assertThat(received.await(12,TimeUnit.SECONDS)).isTrue();
                old = claim(one);
                assertThat(((Number)old.get("attempt_count")).intValue()).isOne();
                evidence(peer.requests.stream().skip(3).findFirst().orElseThrow(),one,old);
                committed = financialState(1);
                System.out.println("D01 committed slot=1 delivery=" + old.get("delivery_id")
                        + " leaseUntil=" + old.get("lease_until") + " POST in flight");
            } finally {
                first.destroyForcibly();
                release.countDown();
                assertThat(first.waitFor(20,TimeUnit.SECONDS)).isTrue();
                checkLog("original");
            }
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM payment_evidence_delivery WHERE delivery_id=? AND state='IN_FLIGHT'
                    AND claim_token=? AND lease_until=? AND next_action='POST' AND attempt_count=1
                    """,Integer.class,old.get("delivery_id"),old.get("claim_token"),old.get("lease_until"))).isOne();
            expect(peer,"POST",EVIDENCE,r -> {
                var fresh = claim(one);
                evidence(r,one,fresh);
                assertThat(r.body()).isEqualTo(original.get());
                assertThat(fresh.get("delivery_id")).isEqualTo(old.get("delivery_id"));
                assertThat(fresh.get("claim_token")).isNotEqualTo(old.get("claim_token"));
                assertThat((java.sql.Timestamp)fresh.get("last_attempt_at"))
                        .isAfterOrEqualTo((java.sql.Timestamp)old.get("lease_until"));
                System.out.println("D01 recovered delivery=" + fresh.get("delivery_id")
                        + " newToken=true reclaimedAt=" + fresh.get("last_attempt_at"));
                return receipt(r,"DUPLICATE");
            });
            var second = launch(pg,peer,"replacement");
            try {
                assertThat(second.pid()).isNotEqualTo(first.pid());
                delivered(one,"DUPLICATE",2);
                assertThat(peer.requests).hasSize(5);
                assertThat(post(one,200)).isEqualTo(result);
                assertThat(peer.requests).hasSize(5);
                assertThat(financialState(1)).isEqualTo(committed);
                var two = command("ORD-2",OWNER);
                admit(peer,two);
                expect(peer,"POST",EVIDENCE,r -> {
                    evidence(r,two,claim(two));
                    return receipt(r,"ACCEPTED");
                });
                var next = post(two,200);
                delivered(two,"ACCEPTED",1);
                var full = financialState(2);
                var extra = command("OVER",OWNER);
                authority(peer,extra,false);
                post(extra,409);
                assertThat(post(two,200)).isEqualTo(next);
                assertThat(financialState(2)).isEqualTo(full);
                assertThat(peer.requests).hasSize(9);
                assertThat(peer.replies).isEmpty();
                System.out.println("D01 POST reclaim attempt=2 DUPLICATE, exact replay, two debits 250->150->50, cap=2");
            } finally {
                second.getOutputStream().close();
                if (!second.waitFor(30,TimeUnit.SECONDS)) {
                    second.destroyForcibly().waitFor();
                    throw new AssertionError("Payment shutdown timed out");
                }
                checkLog("replacement");
                assertThat(second.exitValue()).isZero();
                assertThat(peerFailure.get()).isNull();
            }
        }
    }

    private void checkLog(String name) throws Exception {
        var log = Files.readString(temp.resolve(name + ".log"));
        log.lines().filter(line -> line.contains(" WARN ") || line.contains(" ERROR ")
                || line.startsWith("Caused by:") || line.contains("D01 graceful")).forEach(System.out::println);
        assertThat(log.contains("Payment Evidence worker has not terminated")).isFalse();
        assertThat(log.contains("Payment Evidence poll failed")).isFalse();
        if (name.equals("replacement")) assertThat(log.contains("D01 graceful Spring shutdown complete")).isTrue();
    }
}
