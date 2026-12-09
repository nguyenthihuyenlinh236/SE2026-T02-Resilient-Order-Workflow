package com.example.orderworkflow.inventory.api;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orderworkflow.inventory.service.InventoryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = InventoryReserveController.class, properties =
        "INVENTORY_INTERNAL_ORDER_TOKEN=order_service_test_token_012345678901234567890")
class InventoryReserveBoundaryTests {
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
        mvc.perform(post("/internal/v1/reservations")
                        .header("Authorization", "Bearer order_service_test_token_012345678901234567890")
                        .header("X-Correlation-Id", "trace-1"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SERVICE_UNAVAILABLE"));
        verifyNoInteractions(service);
    }
}
