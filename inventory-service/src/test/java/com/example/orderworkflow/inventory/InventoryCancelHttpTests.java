package com.example.orderworkflow.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.example.orderworkflow.inventory.repository.InventoryJournalProofs;
import com.example.orderworkflow.inventory.repository.InventoryOperations;
import com.example.orderworkflow.inventory.service.ForwardInventoryEnvelope;
import com.example.orderworkflow.inventory.service.OrderGateClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@AutoConfigureMockMvc
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.sql.init.mode=never",
        "management.health.rabbit.enabled=false"})
class InventoryCancelHttpTests {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16");
    private static final String TOKEN = "x".repeat(48);
    private static final ObjectMapper JSON = new ObjectMapper();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", DB::getJdbcUrl);
        p.add("spring.datasource.username", DB::getUsername);
        p.add("spring.datasource.password", DB::getPassword);
        p.add("INVENTORY_INTERNAL_ORDER_TOKEN", () -> TOKEN);
    }

    @Autowired MockMvc http;
    @Autowired JdbcTemplate jdbc;
    @Autowired InventoryOperations operations;
    @Autowired PlatformTransactionManager manager;
    @MockitoBean OrderGateClient gate;

    private static String key(String order) { return "inventory:cancel:" + order + ":v1"; }

    private static String hash(List<String> fields) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(fields)));
    }

    private ObjectNode request(String order) throws Exception {
        return sign(JSON.createObjectNode().put("orderId", order).put("reason", "ORDER_EXPIRED")
                .put("commandId", UUID.randomUUID().toString()).put("intentId", UUID.randomUUID().toString())
                .put("claimToken", UUID.randomUUID().toString()).put("generation", 4).put("correlationId", "corr"));
    }

    private ObjectNode sign(ObjectNode b) throws Exception {
        return b.put("payloadHash", hash(List.of("CANCEL", b.get("orderId").asText(), b.get("reason").asText(),
                b.get("intentId").asText(), b.get("commandId").asText())));
    }

    private MockHttpServletRequestBuilder send(ObjectNode b) {
        String order = b.path("orderId").asText();
        return post("/internal/v1/orders/{order}/cancel", order).contentType("application/json")
                .header("Authorization", "Bearer " + TOKEN).header("X-Command-Id", b.path("commandId").asText())
                .header("X-Correlation-Id", "corr").header("Idempotency-Key", key(order)).content(b.toString());
    }

    private List<String> snapshot() {
        return List.of("inventory_operations", "inventory_proof_versions", "inventory_journal_proof_history",
                "inventory_evidence_delivery", "inventory_order_guards", "reservations", "inventory").stream()
                .map(table -> jdbc.queryForObject("SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t))::text FROM "
                        + table + " t", String.class)).toList();
    }

    @Test
    void contractVectorIsOffAndStrict() throws Exception {
        var b = request("ORD-003").put("commandId", "00000002-0000-4000-8000-000000000003")
                .put("intentId", "00000001-0000-4000-8000-000000000003")
                .put("payloadHash", "e48641f466f86bbd74ddd18fd520197729bc434ec59d254fb9602ce1396ce6d1");
        var before = snapshot();
        http.perform(send(b)).andExpect(status().isConflict()).andExpect(content().string(
                org.hamcrest.Matchers.containsString("GATE_DENIED")));
        // API14 JCS preserves supplementary characters and whitespace without escaping '/'.
        String reason = " " + Character.toString(0x1f680) + "/e\u0301 ";
        String preimage = "[\"CANCEL\",\"ORD-003\",\"" + reason + "\",\"" + b.get("intentId").asText()
                + "\",\"" + b.get("commandId").asText() + "\"]";
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(preimage.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        http.perform(send(b.deepCopy().put("reason",reason).put("payloadHash",digest)))
                .andExpect(status().isConflict()).andExpect(content().string(org.hamcrest.Matchers.containsString("GATE_DENIED")));
        for (var field : List.of("reason","commandId","correlationId","intentId","claimToken","generation","payloadHash")) {
            var missing = b.deepCopy();
            missing.remove(field);
            http.perform(send(b).content(missing.toString())).andExpect(status().isBadRequest());
        }
        for (var bad : List.of(b.deepCopy().put("operation","RELEASE"), b.deepCopy().put("generation",1.5),
                b.deepCopy().put("generation",0), b.deepCopy().put("claimToken","bad"), b.deepCopy().put("reason"," "),
                b.deepCopy().put("reason","z".repeat(256)), b.deepCopy().put("payloadHash","f".repeat(64)),
                b.deepCopy().put("orderId","other"), b.deepCopy().put("commandId",UUID.randomUUID().toString()),
                b.deepCopy().putNull("reservationId"), b.deepCopy().put("correlationId","different"))) {
            http.perform(send(b).content(bad.toString())).andExpect(status().isBadRequest());
        }
        http.perform(post("/internal/v1/orders/ORD-003/cancel").contentType("application/json")
                .header("Authorization","Bearer " + TOKEN).header("X-Correlation-Id","corr")
                .header("X-Command-Id",b.get("commandId").asText()).header("Idempotency-Key","inventory:release:ORD-003:v1")
                .content(b.toString())).andExpect(status().isBadRequest());
        http.perform(send(b).header("Idempotency-Key","other")).andExpect(status().isBadRequest());
        http.perform(send(b).content(b.toString().replace("ORDER_EXPIRED", "\\uD800"))).andExpect(status().isBadRequest());
        http.perform(send(b).content(b + " {}")).andExpect(status().isBadRequest());
        http.perform(send(b).content("{\"reason\":\"x\"," + b.toString().substring(1))).andExpect(status().isBadRequest());
        http.perform(send(b).content(new byte[]{(byte) 0xff})).andExpect(status().isBadRequest());
        assertThat(snapshot()).isEqualTo(before);
        verifyNoInteractions(gate);
    }

    private ObjectNode seed(ObjectNode b, String reservation, boolean proof) {
        String order = b.get("orderId").asText();
        var id = ForwardInventoryEnvelope.validateCancel(b, b.get("commandId").asText(), "corr", key(order), order).identity();
        var observed = new InventoryOperations.CommandIdentity("CANCEL", order, reservation, id.commandId(),
                id.intentId(), id.key(), id.hash(), id.hashVersion());
        return new TransactionTemplate(manager).execute(t -> {
            var time = jdbc.queryForObject("""
                    INSERT INTO inventory_order_guards(order_id,cancellation_recorded,cancelled_at)
                    VALUES(?,true,now()) RETURNING cancelled_at
                    """, Timestamp.class, order);
            var status = reservation == null ? "NOT_CREATED" : "RELEASED";
            var result = JSON.createObjectNode().put("orderId", order).put("idempotencyKey", key(order))
                    .put("status", "CANCELLATION_RECORDED").put("reservationId", reservation)
                    .put("reservationStatus", status).put("cancelledAt", time.toInstant().toString());
            operations.save(observed, 4, null, null, "CANCELLATION_RECORDED", result);
            if (proof) new InventoryJournalProofs(jdbc, true).saveNormal(observed,
                    JSON.createObjectNode().put("reservationStatus", status), "corr");
            return result;
        });
    }

    @Test
    void authenticatedTakeoverReplaysOnlyTheExactSnapshot() throws Exception {
        for (String order : List.of("Absent","Observed")) {
            var b = request(order);
            var result = seed(b, order.equals("Absent") ? null : "R1", true);
            var initial = http.perform(send(b)).andExpect(status().isOk()).andReturn().getResponse();
            assertThat(JSON.readTree(initial.getContentAsByteArray())).isEqualTo(result);
            if (order.equals("Absent")) jdbc.execute("""
                    INSERT INTO reservations(reservation_id,order_id,reserve_key,payload_hash,status,rejection_reason)
                    VALUES('late','Absent','reserve:Absent:v1',repeat('a',64),'REJECTED','CANCELLED')
                    """);
            var before = snapshot();
            http.perform(post("/internal/v1/orders/{order}/cancel",order).contentType("application/json")
                    .content(b.toString())).andExpect(status().isUnauthorized());
            http.perform(send(b).header("Authorization","Bearer wrong").content("{")).andExpect(status().isUnauthorized());
            b.put("generation",5).put("claimToken", UUID.randomUUID().toString());
            for (int retry = 0; retry < 10; retry++) {
                var response = http.perform(send(b)).andExpect(status().isOk()).andReturn().getResponse();
                assertThat(JSON.readTree(response.getContentAsByteArray())).isEqualTo(result);
            }
            for (var conflict : List.of(sign(b.deepCopy().put("reason","another")), request(order),
                    sign(b.deepCopy().put("orderId","cross")))) {
                http.perform(send(conflict)).andExpect(status().isConflict())
                        .andExpect(content().string(org.hamcrest.Matchers.containsString("IDEMPOTENCY_KEY_CONFLICT")));
            }
            http.perform(send(b).content("{\"orderId\":\"" + order + "\",\"reason\":\"ORDER_EXPIRED\"}"))
                    .andExpect(status().isConflict());
            assertThat(snapshot()).isEqualTo(before);
        }
        verifyNoInteractions(gate);
    }

    @Test
    void incompleteAndLegacyCannotBecomeCanonicalSuccess() throws Exception {
        var b = request("Incomplete");
        seed(b, null, false);
        http.perform(send(b)).andExpect(status().isServiceUnavailable());
        var legacy = request("Legacy");
        jdbc.execute("INSERT INTO inventory_order_guards(order_id) VALUES('Legacy')");
        operations.save("Legacy", key("Legacy"), "CANCEL", hash(List.of("CANCEL","Legacy","ORDER_EXPIRED")),
                JSON.createObjectNode().put("orderId","Legacy").put("idempotencyKey",key("Legacy"))
                        .put("status","CANCELLATION_RECORDED").putNull("reservationId")
                        .put("reservationStatus","NOT_CREATED").put("cancelledAt","2026-12-01T00:00:00Z"));
        var before = snapshot();
        http.perform(send(legacy)).andExpect(status().isConflict());
        var publicPath = "/api/v1/inventory/orders/Legacy/cancel";
        http.perform(post(publicPath).contentType("application/json").header("Authorization","Bearer " + TOKEN)
                .header("X-Correlation-Id","corr").header("Idempotency-Key",key("Legacy"))
                .content(legacy.toString())).andExpect(status().isBadRequest());
        http.perform(post(publicPath).contentType("application/json").header("Authorization","Bearer " + TOKEN)
                .header("X-Correlation-Id","corr").header("Idempotency-Key",key("Legacy"))
                .content("{\"orderId\":\"Legacy\",\"reason\":\"ORDER_EXPIRED\"}")).andExpect(status().isOk());
        http.perform(send(legacy).content("{\"orderId\":\"Legacy\",\"reason\":\"ORDER_EXPIRED\"}"))
                .andExpect(status().isOk());
        assertThat(snapshot()).isEqualTo(before);
        verifyNoInteractions(gate);
    }
}
