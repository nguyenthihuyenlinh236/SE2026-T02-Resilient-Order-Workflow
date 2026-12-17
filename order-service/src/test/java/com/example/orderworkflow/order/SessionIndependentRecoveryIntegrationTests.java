package com.example.orderworkflow.order;

import static com.example.orderworkflow.order.SecurityChecks.rotated;
import static com.example.orderworkflow.order.SecurityChecks.same;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig;
import com.example.orderworkflow.order.repository.CanonicalJson;
import com.example.orderworkflow.order.repository.DurableRetryRepository;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.repository.DurableRetryRepository.RecoveryDisposition;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository;
import com.example.orderworkflow.order.service.RecoveryCoordinator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.util.DefaultUriBuilderFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.health.rabbit.enabled=false", "order.auth.absolute-timeout=30s", "order.ttl=15m"})
class SessionIndependentRecoveryIntegrationTests {
    private static final Instant START = Instant.parse("2026-12-15T00:00:00Z");
    private static final Duration LEASE = Duration.ofSeconds(30);
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        OrderAuthIntegrationTests.httpsSettings(registry);
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl()
                + "&currentSchema=public,recovery_test_clock,pg_catalog&prepareThreshold=0");
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper json;
    @Autowired SagaPersistenceRepository claims;
    @Autowired DurableRetryRepository retry;
    @Autowired RecoveryCoordinator coordinator;
    @MockitoBean(name = "orderAuthClock") Clock authClock;

    @Test
    void expiredCustomerCannotReplayButSuccessorRecoversTheCommittedReserve(CapturedOutput logs) throws Exception {
        // Same isolated DB clock as RecoveryCoordinatorIntegrationTests. Never edit a lease or retry row.
        jdbc.execute("CREATE SCHEMA recovery_test_clock");
        jdbc.execute("CREATE TABLE recovery_test_clock.instant (value timestamptz NOT NULL)");
        jdbc.update("INSERT INTO recovery_test_clock.instant VALUES (?)", Timestamp.from(START));
        jdbc.execute("""
                CREATE FUNCTION recovery_test_clock.clock_timestamp() RETURNS timestamptz
                LANGUAGE sql VOLATILE AS $$ SELECT value FROM recovery_test_clock.instant $$
                """);
        when(authClock.instant()).thenReturn(START);
        String password = UUID.randomUUID().toString();
        String hash = encoder.encode(password);
        jdbc.update("""
                INSERT INTO users(principal_id,username,password_hash,status,roles)
                VALUES ('OWNER-48','customer',?,'ACTIVE',ARRAY['CUSTOMER'])
                """, hash);
        jdbc.update("""
                INSERT INTO product_catalog(store_id,sku,product_name,unit_price,currency,active)
                VALUES ('STORE','SKU','Product',100,'VND',true)
                """);
        http.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory(OrderAuthIntegrationTests.HTTP));
        http.getRestTemplate().setUriTemplateHandler(new DefaultUriBuilderFactory("https://localhost:" + port));
        var headers = OrderIntegrationTests.login(http, "customer", password);
        String cookie = headers.getFirst(HttpHeaders.COOKIE);
        var credentials = List.of(password, hash, cookie.substring(cookie.indexOf('=') + 1),
                headers.getFirst("X-CSRF-TOKEN"));
        String key = UUID.randomUUID().toString();
        headers.set("Idempotency-Key", key);
        var create = new HttpEntity<>(Map.of("storeId", "STORE", "items", List.of(Map.of("sku", "SKU", "quantity", 1)),
                "paymentMethod", "MOCK_BALANCE", "paymentConsent", true), headers);
        var accepted = http.postForEntity("/api/v1/orders", create, JsonNode.class);
        same(accepted.getStatusCode().value(), 202);
        checkSecrets(credentials, accepted.toString());
        var body = accepted.getBody();
        String order = body.required("orderId").asText();
        same(Instant.parse(body.required("expireAt").asText()), START.plusSeconds(900));
        String path = "/api/v1/orders/" + order;
        var authorized = http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
        checkSecrets(credentials, authorized.toString());
        same(authorized.getStatusCode().value(), 200);
        var original = identity(order);
        same("OWNER-48", original.get("owner_principal_id"));
        same("VERIFIED", original.get("consent_status"));
        same("MOCK_ACCOUNT", original.get("payment_method"));
        same(key, original.get("create_key"));
        same("RESERVE", original.get("operation"));
        same("reserve:" + order + ":v1", original.get("idempotency_key"));
        same(Timestamp.from(START), original.get("created_at"));
        same(Timestamp.from(START.plusSeconds(900)), original.get("expire_at"));
        same(original.get("payment_consent_at"), Timestamp.from(START));
        same(authorized.getBody().required("consentReference").asText(), original.get("payment_consent_reference"));
        assertThat(((String) original.get("payment_consent_reference")).startsWith("CONSENT-"))
                .as("Consent reference prefix").isTrue();
        same(original.get("payload_hash"), CanonicalJson.sha256(json.readTree((String) original.get("payload"))));
        UUID saga = (UUID) original.get("saga_id");
        UUID step = (UUID) original.get("step_id");
        assertThat(retry.scanRecovery(null, 2).isEmpty()).as("Recovery authority state").isTrue();
        var committed = durableRows();
        checkSecrets(credentials, committed.toString());

        advanceClock(START.plusSeconds(30));
        var denied = http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
        var replay = http.postForEntity("/api/v1/orders", create, JsonNode.class);
        for (var response : List.of(denied, replay)) {
            same(response.getStatusCode().value(), 401);
            same(response.getBody().at("/error/code").asText(), "UNAUTHENTICATED");
            checkSecrets(credentials, response.toString());
        }
        same(durableRows(), committed);

        // All trusted calls use only committed identifiers and worker authority.
        assertThat(SecurityContextHolder.getContext().getAuthentication() == null).as("No browser identity").isTrue();
        var claim = claims.initialClaim(order, LEASE).orElseThrow();
        var old = new Owner(claim.token(), claim.generation());
        assertThat(retry.enroll(step, old, OrderRetryPolicyConfig.demo())).isTrue();
        var waiter = retry.await(step, old).orElseThrow();
        var live = coordinator.runPage(null, 2, 1, LEASE, Map.of(), Map.of());
        assertThat(live.outcomes().size()).isOne();
        same(RecoveryDisposition.OWNERSHIP_REQUIRED, live.outcomes().get(0).disposition());
        assertThat(live.acquiredClaims().isEmpty()).as("Recovery authority state").isTrue();
        checkSecrets(credentials, durableRows().toString());

        advanceClock(claim.leaseUntil());
        var recovered = coordinator.runPage(null, 2, 1, LEASE, Map.of(), Map.of());
        assertThat(recovered.outcomes().size()).isOne();
        recovered.outcomes().forEach(outcome -> {
            same(outcome.disposition(), RecoveryDisposition.RECOVERED);
            same(outcome.candidate().cursor().stepId(), step);
            same(outcome.candidate().intentId(), original.get("intent_id"));
        });
        var successor = recovered.acquiredClaims().get(saga);
        same(successor.generation(), old.generation() + 1);
        rotated(successor.token(), old.token());
        assertThat(claims.continueWithCurrentClaim(order, successor.token(), successor.generation()).isPresent()).as("Recovery authority state").isTrue();
        var retryState = jdbc.queryForMap("""
                SELECT retry_revision,retry_generation,retry_waiter,retry_in_flight,next_attempt_at
                FROM saga_steps WHERE step_id=?
                """, step);
        same(waiter.revision() + 1, retryState.get("retry_revision"));
        same(successor.generation(), retryState.get("retry_generation"));
        for (String keyName : List.of("retry_waiter", "retry_in_flight")) {
            assertThat(retryState.containsKey(keyName) && retryState.get(keyName) == null)
                    .as("Retry marker present and cleared").isTrue();
        }
        same(Timestamp.from(waiter.dueAt()), retryState.get("next_attempt_at"));
        var after = durableRows();
        checkSecrets(credentials, after.toString(), recovered.toString(), logs.getAll());
        assertThat(claims.renewLease(order, old.token(), old.generation(), LEASE).isEmpty()).as("Recovery authority state").isTrue();
        assertThat(retry.recover(step, old)).isFalse();
        assertThat(retry.await(step, old).isEmpty()).as("Recovery authority state").isTrue();
        same(durableRows(), after);
        same(identity(order), original);
        for (String table : List.of("payment_attempts", "order_payment_attempt_requests", "saga_attempts",
                "gate_invocations", "verified_evidence", "outbox_events")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
        }
        for (String table : List.of("orders", "order_idempotency", "sagas", "saga_intents", "saga_steps", "payment_obligations")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isOne();
        }
        String audit = "orderId=" + order + " principalId=OWNER-48 role=CUSTOMER outcome=";
        checkSecrets(credentials, logs.getAll());
        assertThat(logs.getAll().contains(audit + "200")).isTrue();
        assertThat(logs.getAll().contains(audit + "401")).isTrue();
    }

    private void advanceClock(Instant instant) {
        jdbc.update("UPDATE recovery_test_clock.instant SET value=?", Timestamp.from(instant));
        when(authClock.instant()).thenReturn(instant);
    }

    private Map<String, Object> identity(String order) {
        return jdbc.queryForMap("""
                SELECT o.owner_principal_id,o.consent_status,o.payment_method,o.payment_consent_at,
                       o.payment_consent_reference,o.created_at,o.expire_at,r.idempotency_key AS create_key,
                       r.payload_hash AS create_hash,s.saga_id,i.intent_id,i.command_id,i.operation,i.issued_generation,
                       i.idempotency_key,i.payload_hash,i.request_payload::text AS payload,st.step_id,
                       st.attempt_count,st.query_count,st.background_query_count,st.fast_query_count,
                       st.slow_query_count,st.payment_lookup_count
                FROM orders o JOIN order_idempotency r USING(order_id,owner_principal_id)
                JOIN payment_obligations p USING(order_id,owner_principal_id)
                JOIN sagas s USING(order_id) JOIN saga_intents i USING(saga_id) JOIN saga_steps st USING(intent_id)
                WHERE o.order_id=? AND o.status='PENDING' AND o.terminal_at IS NULL AND s.branch='SUCCESS'
                    AND i.status='AUTHORIZED' AND i.dispatch_generation IS NULL AND i.dispatch_authorized_at IS NULL
                    AND st.saga_id=s.saga_id AND st.operation=i.operation AND st.command_id=i.command_id
                    AND st.idempotency_key=i.idempotency_key AND st.payload_hash=i.payload_hash
                    AND st.request_payload=i.request_payload AND st.status='NOT_STARTED'
                """, order);
    }

    private List<String> durableRows() {
        return jdbc.queryForList("""
                SELECT to_jsonb(t)::text FROM orders t
                UNION ALL SELECT to_jsonb(t)::text FROM order_items t
                UNION ALL SELECT to_jsonb(t)::text FROM order_idempotency t
                UNION ALL SELECT to_jsonb(t)::text FROM payment_obligations t
                UNION ALL SELECT to_jsonb(t)::text FROM sagas t
                UNION ALL SELECT to_jsonb(t)::text FROM saga_intents t
                UNION ALL SELECT to_jsonb(t)::text FROM saga_steps t
                UNION ALL SELECT to_jsonb(t)::text FROM saga_audit t ORDER BY 1
                """, String.class);
    }

    private static void checkSecrets(List<String> credentials, String... samples) {
        for (var sample : samples) {
            for (var secret : credentials) {
                assertThat(sample.contains(secret)).as("customer credential leaked").isFalse();
            }
        }
    }
}
