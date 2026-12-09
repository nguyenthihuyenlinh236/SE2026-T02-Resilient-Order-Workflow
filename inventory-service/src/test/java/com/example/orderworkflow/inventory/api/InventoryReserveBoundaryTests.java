package com.example.orderworkflow.inventory.api;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orderworkflow.inventory.service.InventoryService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@WebMvcTest(controllers = InventoryReserveController.class, properties =
        "INVENTORY_INTERNAL_ORDER_TOKEN=order_service_test_token_012345678901234567890")
class InventoryReserveBoundaryTests {
    private static final String COMMAND = "00000002-0000-4000-8000-000000000007";
    private static final String INTENT = "00000001-0000-4000-8000-000000000007";
    private static final String CLAIM = "00000003-0000-4000-8000-000000000007";
    private static final String RESERVE_KEY = "reserve:ORD-001:v1";
    private static final String COMMIT_KEY = "inventory:commit:ORD-001:RSV-001:v1";
    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private InventoryService service;

    @Test
    void canonicalReserveRejectsMissingAndWrongCredentialsBeforeInvokingService() throws Exception {
        mvc.perform(post("/internal/v1/reservations"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"));
        mvc.perform(post("/api/v1/inventory/reservations"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/v1/reservations")
                        .header("Authorization", "Bearer " + "x".repeat(45))
                        .header("X-Correlation-Id", "trace-1"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void authenticatedCanonicalReserveRemainsUnavailableBeforeGateWiring() throws Exception {
        var hash = hash("""
                {"intentId":"%s","items":[{"quantity":3,"sku":"A"},{"quantity":1,"sku":"B"}],"operation":"RESERVE","orderId":"ORD-001","reservationId":"RSV-001","storeId":"STORE-1"}""".formatted(INTENT));
        var body = body(hash, """
                "storeId":"STORE-1","items":[{"sku":"B","quantity":1},{"sku":"A","quantity":1},{"sku":"A","quantity":2}]""");
        send("/internal/v1/reservations", RESERVE_KEY, COMMAND, body)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SERVICE_UNAVAILABLE"));
        send("/internal/v1/reservations", RESERVE_KEY, COMMAND,
                body.replace(CLAIM, "00000003-0000-4000-8000-000000000008").replace("\"generation\":1", "\"generation\":2"))
                .andExpect(status().isServiceUnavailable());
        send("/internal/v1/reservations", RESERVE_KEY, COMMAND,
                body.replace(INTENT, "00000001-0000-4000-8000-000000000008"))
                .andExpect(jsonPath("$.error.code").value("INVALID_PAYLOAD_HASH"));
        send("/internal/v1/reservations", RESERVE_KEY, COMMAND, body.replace("\"quantity\":1", "\"quantity\":1.0"))
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        verifyNoInteractions(service);
    }

    @Test
    void commitValidatesStableIdentityAndHashBeforeFailingClosed() throws Exception {
        var path = "/internal/v1/reservations/RSV-001/commit";
        var hash = hash("""
                {"commitId":"COMMIT-001","intentId":"%s","operation":"COMMIT","orderId":"ORD-001","reservationId":"RSV-001"}""".formatted(INTENT));
        var body = body(hash, "\"commitId\":\"COMMIT-001\"");
        send(path, COMMIT_KEY, COMMAND, body).andExpect(status().isServiceUnavailable());
        send(path, COMMIT_KEY, COMMAND, body.replace("COMMIT-001", "COMMIT-002"))
                .andExpect(jsonPath("$.error.code").value("INVALID_PAYLOAD_HASH"));
        send(path, COMMIT_KEY, COMMAND, body.replace("trace-1", "trace-2"))
                .andExpect(jsonPath("$.error.code").value("HEADER_BODY_MISMATCH"));
        send(path, COMMIT_KEY, "00000002-0000-4000-8000-000000000008", body)
                .andExpect(jsonPath("$.error.code").value("HEADER_BODY_MISMATCH"));
        send(path, COMMIT_KEY, COMMAND, body.replace(CLAIM, "ABCDEF03-0000-4000-8000-000000000007"))
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        send(path, COMMIT_KEY, COMMAND, body.replace("\"generation\":1", "\"generation\":1.0"))
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        send(path, COMMIT_KEY, COMMAND, body.replace("\"generation\":1", "\"generation\":1,\"generation\":2"))
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        send(path, RESERVE_KEY, COMMAND, body).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        send(path.replace("RSV-001", "RSV-002"), COMMIT_KEY, COMMAND, body)
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        verifyNoInteractions(service);
    }

    private ResultActions send(String path, String key, String command, String body) throws Exception {
        return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("Authorization", "Bearer order_service_test_token_012345678901234567890")
                .header("X-Correlation-Id", "trace-1").header("X-Command-Id", command)
                .header("Idempotency-Key", key));
    }

    private static String body(String hash, String fields) {
        return """
                {"orderId":"ORD-001","reservationId":"RSV-001","commandId":"%s","correlationId":"trace-1",
                 "intentId":"%s","claimToken":"%s","generation":1,"payloadHash":"%s",%s}
                """.formatted(COMMAND, INTENT, CLAIM, hash, fields);
    }

    private static String hash(String preimage) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(preimage.getBytes(StandardCharsets.UTF_8)));
    }
}
