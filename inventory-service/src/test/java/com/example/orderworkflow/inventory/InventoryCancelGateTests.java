package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.*;

import com.example.orderworkflow.inventory.EvidenceHttpsFixture.Reply;
import com.example.orderworkflow.inventory.EvidenceHttpsFixture.Request;
import com.example.orderworkflow.inventory.service.*;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Cancel;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope.Fence;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Real TLS and PostgreSQL, simulated Gate decisions. No Order authority or CANCEL effect. */
@Testcontainers
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class InventoryCancelGateTests {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
    }

    @TestConfiguration
    static class Transport {
        @Bean(destroyMethod = "close")
        EvidenceHttpsFixture https() throws Exception { return new EvidenceHttpsFixture(); }

        @Bean @Primary
        OrderGateClient tlsClient(EvidenceHttpsFixture https) throws Exception {
            return GateTlsClient.create(https.origin(), https.keyStore, EvidenceHttpsFixture.STORE_PASSWORD);
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired InventoryCancelGate gate;
    @Autowired EvidenceHttpsFixture https;
    @Autowired PlatformTransactionManager manager;
    private TransactionTemplate tx;
    private static final String ORDER = "ORD-003";
    private static final String COMMAND = "00000002-0000-4000-8000-000000000003";
    private static final String INTENT = "00000001-0000-4000-8000-000000000003";
    private static final String CLAIM = "00000005-0000-4000-8000-000000000006";
    private static final String HASH = "e48641f466f86bbd74ddd18fd520197729bc434ec59d254fb9602ce1396ce6d1";
    private static final String TRACE = "corr-ord-003";
    private final Cancel cancel = ForwardInventoryEnvelope.validateCancel(JsonNodeFactory.instance.objectNode()
            .put("orderId", ORDER).put("commandId", COMMAND).put("correlationId", TRACE)
            .put("intentId", INTENT).put("claimToken", CLAIM).put("generation", 4)
            .put("payloadHash", HASH).put("reason", "ORDER_EXPIRED"),
            COMMAND, TRACE, "inventory:cancel:ORD-003:v1", ORDER);

    @BeforeEach
    void reset() {
        tx = new TransactionTemplate(manager);
        https.requests.clear();
        https.replies.clear();
        jdbc.execute("INSERT INTO inventory_order_guards(order_id) VALUES ('ORD-003') ON CONFLICT DO NOTHING");
    }

    private Reply decision(Request request, boolean accepted) {
        var body = request.body();
        var response = JsonNodeFactory.instance.objectNode().put("invocationId", body.get("invocationId").asText())
                .put("decisionId", UUID.randomUUID().toString()).put("generation", body.get("generation").asLong())
                .put("decision", accepted ? "ACCEPTED" : "DENIED").put("decidedAt","2026-12-23T00:00:00Z");
        if (accepted) response.putNull("reasonCode");
        else response.put("reasonCode", "STALE_GENERATION");
        return new Reply(200, response.toString());
    }

    private boolean matches(Request request) {
        var body = request.body();
        return body.size() == 11 && body.required("orderId").asText().equals(ORDER)
                && body.required("operation").asText().equals("CANCEL")
                && body.required("commandId").asText().equals(COMMAND)
                && body.required("intentId").asText().equals(INTENT)
                && body.required("payloadHash").asText().equals(HASH)
                && body.required("claimToken").asText().equals(CLAIM)
                && body.required("generation").asLong() == 4
                && body.required("destinationService").asText().equals("inventory-service")
                && body.required("attemptId").isNull();
    }

    @Test
    void exactWireAndFreshIdsAcrossOwnerRollback() {
        assertThatThrownBy(() -> gate.authorize(cancel)).isInstanceOf(IllegalTransactionStateException.class);
        assertThat(https.requests).isEmpty();
        var invocations = new java.util.HashSet<UUID>();
        var targets = new java.util.HashSet<String>();
        for (int i = 0; i < 2; i++) {
            var locked = new AtomicReference<Boolean>(false);
            https.replies.add(r -> {
                // The HTTPS thread has its own DB connection, outside the calling transaction.
                locked.set(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
                    try (var probe = connection.prepareStatement(
                            "SELECT order_id FROM inventory_order_guards WHERE order_id=? FOR UPDATE NOWAIT")) {
                        probe.setString(1, ORDER);
                        probe.executeQuery().close();
                        return false;
                    } catch (java.sql.SQLException e) {
                        return "55P03".equals(e.getSQLState());
                    }
                }));
                return decision(r, matches(r));
            });
            var accepted = tx.execute(t -> {
                var result = gate.authorize(cancel);
                t.setRollbackOnly();
                return result;
            });
            assertThat(locked.get()).isTrue();
            var r = https.requests.remove();
            assertThat(matches(r)).isTrue();
            assertThat(r.method()).isEqualTo("POST");
            assertThat(r.path()).isEqualTo("/internal/v1/saga/gate-invocations");
            assertThat(r.headers().getFirst("X-Correlation-Id")).isEqualTo(TRACE);
            assertThat(r.headers().getFirst("X-Command-Id")).isEqualTo(COMMAND);
            assertThat(r.headers().getFirst("Idempotency-Key")).isEqualTo(
                    "gate:" + INTENT + ":" + accepted.targetTransactionId() + ":v1");
            assertThat(r.body().required("targetTransactionId").asText()).isEqualTo(accepted.targetTransactionId());
            assertThat(r.body().required("invocationId").asText()).isEqualTo(accepted.invocationId().toString());
            assertThat(invocations.add(accepted.invocationId())).isTrue();
            assertThat(targets.add(accepted.targetTransactionId())).isTrue();
        }
    }

    private void rejected(Cancel command, int status) {
        assertThatThrownBy(() -> tx.executeWithoutResult(t -> {
            jdbc.update("INSERT INTO inventory_order_guards(order_id) VALUES('RollbackProbe')");
            gate.authorize(command);
        })).isInstanceOfSatisfying(InventoryException.class, e -> assertThat(e.status()).isEqualTo(status));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_order_guards WHERE order_id='RollbackProbe'",
                Integer.class)).isZero();
    }

    @Test
    void fixtureFencesChangedAuthorityAndIdentity() {
        for (String field : java.util.List.of("claimToken","generation","intentId","commandId","payloadHash")) {
            var id = cancel.identity();
            var changed = new com.example.orderworkflow.inventory.repository.InventoryOperations.CommandIdentity(
                    id.operation(), ORDER, null, field.equals("commandId") ? UUID.randomUUID().toString() : COMMAND,
                    field.equals("intentId") ? UUID.randomUUID().toString() : INTENT, id.key(),
                    field.equals("payloadHash") ? "0".repeat(64) : HASH, id.hashVersion());
            var fence = new Fence(TRACE, field.equals("claimToken") ? UUID.randomUUID() : UUID.fromString(CLAIM),
                    field.equals("generation") ? 3 : 4);
            https.replies.add(r -> decision(r, matches(r)));
            rejected(new Cancel(changed, cancel.reason(), fence), 409);
            assertThat(matches(https.requests.remove())).isFalse();
        }
    }

    @Test
    void malformedStaleOrLostReplyCannotAuthorizeANewTransaction() {
        var recorded = new AtomicReference<Reply>();
        https.replies.add(r -> {
            recorded.set(decision(r, true));
            return null;
        });
        rejected(cancel, 503);
        assertThat(recorded.get()).isNotNull();
        https.replies.add(r -> recorded.get());
        rejected(cancel, 503);
        https.replies.add(r -> new Reply(200, "{"));
        rejected(cancel, 503);
        https.replies.add(r -> new Reply(200, decision(r,true).body().replace("\"generation\":4", "\"generation\":5")));
        rejected(cancel, 503);
        assertThat(https.requests).hasSize(4);
    }

    @Test
    void stalledReplyTimesOutAndRollsBack() throws Exception {
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        https.replies.add(r -> {
            try {
                release.await(12, TimeUnit.SECONDS);
                return decision(r, true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } finally {
                finished.countDown();
            }
        });
        try {
            rejected(cancel, 503);
            assertThat(https.requests).hasSize(1);
            assertThat(finished.getCount()).isOne();
        } finally {
            release.countDown();
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }
}
