package com.example.orderworkflow.order.api;

import com.example.orderworkflow.order.repository.CaptureAttemptAuthority;
import com.example.orderworkflow.order.service.OrderException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CaptureAttemptAuthorityController {
    private final CaptureAttemptAuthority authority;

    public CaptureAttemptAuthorityController(CaptureAttemptAuthority authority) {
        this.authority = authority;
    }

    @GetMapping(value = "/internal/v1/saga/capture-attempt-authorities/{intentId}",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public CaptureAttemptAuthority.Binding read(@PathVariable String intentId, HttpServletRequest request) {
        var commands = Collections.list(request.getHeaders("X-Command-Id"));
        if (commands.size() != 1 || request.getQueryString() != null || request.getContentLengthLong() > 0
                || request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null
                || request.getHeader("Idempotency-Key") != null) throw invalid();
        return authority.read(canonicalUuid(intentId), canonicalUuid(commands.get(0)));
    }

    private static UUID canonicalUuid(String value) {
        try {
            var parsed = UUID.fromString(value);
            if (parsed.toString().equals(value)) return parsed;
        } catch (IllegalArgumentException invalid) {
            throw invalid();
        }
        throw invalid();
    }

    private static OrderException invalid() {
        return new OrderException(400, "VALIDATION_ERROR", "Invalid Capture authority request");
    }
}
