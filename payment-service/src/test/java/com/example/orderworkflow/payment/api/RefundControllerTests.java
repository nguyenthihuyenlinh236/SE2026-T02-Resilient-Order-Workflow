package com.example.orderworkflow.payment.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.orderworkflow.payment.repository.RefundQueryRepository;
import com.example.orderworkflow.payment.service.CanonicalRefundHttpFacade;
import com.example.orderworkflow.payment.service.CanonicalRefundIdentity;
import com.example.orderworkflow.payment.service.PaymentException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RefundControllerTests {
    private static final String TOKEN = "a".repeat(43);
    private static final String BASE = "/internal/v1/payments/";
    private final CanonicalRefundHttpFacade facade = mock(CanonicalRefundHttpFacade.class);
    private final RefundQueryRepository queries = mock(RefundQueryRepository.class);
    private final org.springframework.test.web.servlet.MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new RefundController(facade, queries))
            .setControllerAdvice(new PaymentErrorHandler())
            .addInterceptors(new PaymentOrderAuthentication(TOKEN)).build();

    @Test
    void authenticationPrecedesParsingReplayAndBothLookups() throws Exception {
        for (var request : java.util.List.of(post(BASE + "PAY/refunds").content("{}"),
                get(BASE + "refunds/R"), get(BASE + "refunds/by-idempotency-key/K"))) {
            mvc.perform(request).andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
        }
        verifyNoInteractions(facade, queries);
    }

    @Test
    void authenticatedGetDecodesOnceAndPreservesMissingResult() throws Exception {
        when(queries.findByKey(any())).thenThrow(new PaymentException(404, "REFUND_NOT_FOUND", "missing"));
        mvc.perform(get(URI.create(BASE + "refunds/by-idempotency-key/key%253Avalue"))
                .header("Authorization", "Bearer " + TOKEN).header("X-Correlation-Id", "trace"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("REFUND_NOT_FOUND"));
        verify(queries).findByKey("key%3Avalue");
    }

    @Test
    void onlyCanonicalPostReachesFacade() throws Exception {
        var identity = new CanonicalRefundIdentity("ORD", "PAY", CanonicalRefundIdentity.Reason.ORDER_FAILED,
                UUID.randomUUID(), UUID.randomUUID());
        var body = new ObjectMapper().createObjectNode().put("orderId", "ORD").put("reason", "ORDER_FAILED")
                .put("commandId", identity.commandId().toString()).put("intentId", identity.intentId().toString())
                .put("correlationId", "trace").put("generation", 1).put("claimToken", UUID.randomUUID().toString())
                .put("payloadHash", identity.payloadHash());
        when(facade.refund(any())).thenThrow(new PaymentException(409, "IDEMPOTENCY_KEY_CONFLICT", "conflict"));
        var request = post(BASE + "PAY/refunds").header("Authorization", "Bearer " + TOKEN)
                .header("X-Correlation-Id", "trace").header("X-Command-Id", identity.commandId())
                .header("Idempotency-Key", identity.idempotencyKey()).contentType("application/json");
        mvc.perform(request.content(body.deepCopy().put("amount", "1.00").toString())).andExpect(status().isBadRequest());
        verifyNoInteractions(facade);
        mvc.perform(request.content(body.toString())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_KEY_CONFLICT"));
    }
}
