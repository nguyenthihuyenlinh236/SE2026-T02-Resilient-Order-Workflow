package com.example.orderworkflow.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import com.example.orderworkflow.payment.service.PaymentCaptureClosureService;
import com.example.orderworkflow.payment.service.PaymentException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class PaymentCaptureClosureHttpTests {
    @Test
    void misplacedClosureHeadersFailAfterAuthenticationBeforeLookup() throws Exception {
        var owner = mock(PaymentCaptureClosureService.class);
        var effects = mock(com.example.orderworkflow.payment.repository.PaymentEffectRepository.class);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(new PaymentCaptureClosureController(owner), new PaymentJournalProofController(effects))
                .setControllerAdvice(new PaymentErrorHandler())
                .addInterceptors(new PaymentOrderAuthentication("a".repeat(43))).build();
        var names = java.util.List.of("X-Closure-Intent-Id", "X-Closure-Command-Id", "X-Closure-Request-Hash");
        for (String path : java.util.List.of("/internal/v1/operation-closures/C1",
                "/internal/v1/journal-proofs/00000000-0000-4000-8000-000000000001/versions/1?operation=CAPTURE&commandId=00000000-0000-4000-8000-000000000002")) {
            for (int selection=0; selection<4; selection++) {
                var selected = selection==3 ? names : java.util.List.of(names.get(selection));
                for (boolean authenticated : java.util.List.of(false,true)) {
                    var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
                            .header("X-Correlation-Id", "test");
                    for (String name : selected) request.header(name, "unexpected");
                    if (authenticated) request.header("Authorization", "Bearer " + "a".repeat(43));
                    mvc.perform(request).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                            .status().is(authenticated ? 400 : 401));
                }
            }
        }
        for (String name : names) {
            var request = new MockHttpServletRequest("POST", "/internal/v1/payments/capture");
            request.addHeader("Authorization", "Bearer " + "a".repeat(43));
            request.addHeader(name, "unexpected");
            assertThatThrownBy(() -> new PaymentOrderAuthentication("a".repeat(43))
                    .preHandle(request, new MockHttpServletResponse(), new Object()))
                    .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.status()).isEqualTo(400));
        }
        verifyNoInteractions(owner, effects);
    }

    @Test
    void journalGetAuthenticatesAndReturnsOnlyContractFields() throws Exception {
        var owner = mock(PaymentCaptureClosureService.class);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var proof = json.createObjectNode().put("status", "NO_EFFECT").putNull("reasonCode");
        proof.putObject("closure").putNull("effectId").put("closedAt", "2026-12-21T00:00:00Z");
        org.mockito.Mockito.when(owner.read("C1")).thenReturn(proof);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(new PaymentCaptureClosureController(owner))
                .setControllerAdvice(new PaymentErrorHandler())
                .addInterceptors(new PaymentOrderAuthentication("a".repeat(43))).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/internal/v1/operation-closures/C1"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        verifyNoInteractions(owner);
        var result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/internal/v1/operation-closures/C1")
                .header("Authorization", "Bearer " + "a".repeat(43)).header("X-Correlation-Id", "get-closure"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn();
        assertThat(json.readTree(result.getResponse().getContentAsString())).isEqualTo(json.readTree(
                "{\"closureId\":\"C1\",\"status\":\"NO_EFFECT\",\"effectId\":null,\"reasonCode\":null,\"closedAt\":\"2026-12-21T00:00:00Z\"}"));
        org.mockito.Mockito.verify(owner).read("C1");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/internal/v1/operation-closures/C1").param("claimToken", "forbidden")
                .header("Authorization", "Bearer " + "a".repeat(43)).header("X-Correlation-Id", "get-closure"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
        org.mockito.Mockito.verifyNoMoreInteractions(owner);
    }

    @Test
    void dispatcherServletRunsAuthBeforeClosureValidation() throws Exception {
        var owner = mock(PaymentCaptureClosureService.class);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(new PaymentCaptureClosureController(owner))
                .setControllerAdvice(new PaymentErrorHandler())
                .addInterceptors(new PaymentOrderAuthentication("a".repeat(43))).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/internal/v1/operation-closures").contentType("application/json").content("{}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/internal/v1/operation-closures").contentType("application/json").content("{}")
                .header("Authorization", "Bearer " + "a".repeat(43))
                .header("X-Correlation-Id", "test-closure").header("X-Command-Id", java.util.UUID.randomUUID().toString())
                .header("Idempotency-Key", "closure-test"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
        verifyNoInteractions(owner);
    }

    @Test
    void missingOrDuplicateCredentialFailsBeforeValidationOrOwnerReplay() {
        var auth = new PaymentOrderAuthentication("a".repeat(43));
        var request = new MockHttpServletRequest("POST", "/internal/v1/operation-closures");
        assertThatThrownBy(() -> auth.preHandle(request, new MockHttpServletResponse(), new Object()))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.status()).isEqualTo(401));
        request.addHeader("Authorization", "Bearer " + "a".repeat(43));
        request.addHeader("Authorization", "Bearer " + "a".repeat(43));
        assertThatThrownBy(() -> auth.preHandle(request, new MockHttpServletResponse(), new Object()))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.status()).isEqualTo(401));
    }

    @Test
    void missingClosureBindingCannotReachOwner() {
        var owner = mock(PaymentCaptureClosureService.class);
        var controller = new PaymentCaptureClosureController(owner);
        var request = new MockHttpServletRequest("POST", "/internal/v1/operation-closures");
        assertThatThrownBy(() -> controller.close(request, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .isInstanceOfSatisfying(PaymentException.class, e -> assertThat(e.status()).isEqualTo(400));
        verifyNoInteractions(owner);
    }

    @Test
    void endpointRequiresExplicitOptIn() {
        var condition = PaymentCaptureClosureController.class.getAnnotation(
                org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class);
        assertThat(condition.name()).containsExactly("payment.capture-closure.enabled");
        assertThat(condition.havingValue()).isEqualTo("true");
        assertThat(condition.matchIfMissing()).isFalse();
    }
}
