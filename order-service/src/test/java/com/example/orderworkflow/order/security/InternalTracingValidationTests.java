package com.example.orderworkflow.order.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class InternalTracingValidationTests {
    @Test
    void validatesValuesAtTheServletBoundaryWithoutTransportNormalization() {
        for (String header : List.of("X-Correlation-Id", "X-Command-Id")) {
            for (String value : List.of("", " ", " leading", "trailing ", "x\ty", "x\ny",
                    "x" + (char) 127, "tracé", "x".repeat(129))) {
                assertThat(validated(header, value)).isNull();
            }
            String visibleAscii = "!:,/+~" + "x".repeat(122);
            assertThat(validated(header, visibleAscii)).isEqualTo(visibleAscii);
        }
    }

    private String validated(String header, String value) {
        var request = new MockHttpServletRequest();
        request.addHeader(header, value);
        return InternalOrderSecurity.tracingIdentifier(request, header);
    }
}
