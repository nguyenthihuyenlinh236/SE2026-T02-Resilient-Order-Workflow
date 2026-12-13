package com.example.orderworkflow.order.security;

import com.example.orderworkflow.order.service.OrderException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

@ControllerAdvice
class InternalTracingBodyAdvice extends RequestBodyAdviceAdapter {
    private static final Logger log = LoggerFactory.getLogger(InternalTracingBodyAdvice.class);
    private final ObjectMapper json;

    InternalTracingBodyAdvice(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public boolean supports(MethodParameter parameter, Type targetType,
            Class<? extends HttpMessageConverter<?>> converterType) {
        var request = RequestContextHolder.getRequestAttributes();
        return targetType != byte[].class && request != null && request.getAttribute(InternalOrderSecurity.TRACING_ATTRIBUTE,
                RequestAttributes.SCOPE_REQUEST) != null;
    }

    @Override
    public Object afterBodyRead(Object body, HttpInputMessage input, MethodParameter parameter, Type targetType,
            Class<? extends HttpMessageConverter<?>> converterType) {
        var tracing = (InternalOrderSecurity.Tracing) RequestContextHolder.currentRequestAttributes()
                .getAttribute(InternalOrderSecurity.TRACING_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
        JsonNode payload = json.valueToTree(body);
        if (mismatched(payload, "commandId", tracing.commandId())
                || mismatched(payload, "correlationId", tracing.correlationId())) {
            log.info("Order internal header/body mismatch correlationId={}", tracing.correlationId());
            throw new OrderException(400, "HEADER_BODY_MISMATCH", "Tracing headers do not match the body");
        }
        return body;
    }

    private static boolean mismatched(JsonNode body, String field, String headerValue) {
        var value = body.get(field);
        return value != null && (!value.isTextual() || !value.textValue().equals(headerValue));
    }
}
