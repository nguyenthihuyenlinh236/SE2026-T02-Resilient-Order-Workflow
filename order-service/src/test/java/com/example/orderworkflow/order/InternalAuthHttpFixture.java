package com.example.orderworkflow.order;

import com.example.orderworkflow.order.security.ServicePrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// Import explicitly in the auth suite. This probe performs no Gate operation.
@TestComponent
@RestController
@RequestMapping("/internal/v1/saga/gate-invocations")
class InternalAuthHttpFixture {
    @GetMapping("/{invocationId}")
    Map<String, String> read(@AuthenticationPrincipal ServicePrincipal principal) {
        return Map.of("caller", principal.serviceId());
    }

    @PostMapping
    Map<String, String> write(@AuthenticationPrincipal ServicePrincipal principal, @RequestBody JsonNode body) {
        return Map.of("caller", principal.serviceId());
    }
}
