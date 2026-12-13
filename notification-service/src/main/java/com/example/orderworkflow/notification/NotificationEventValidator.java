package com.example.orderworkflow.notification;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Delivery;
import org.springframework.stereotype.Component;

@Component
public class NotificationEventValidator {
    private static final Pattern UUID = Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");

    public enum Failure { INVALID_ENVELOPE, UNSUPPORTED_VERSION, PAYLOAD_HASH_MISMATCH, BROKER_METADATA_MISMATCH }
    public record Event(String eventId, String eventType, int schemaVersion, String payloadHash,
                        String envelopeHash, String correlationId, JsonNode payload) {
    }

    public static final class Rejected extends Exception {
        private final Failure failure;

        private Rejected(Failure failure) {
            super(failure.name());
            this.failure = failure;
        }

        public Failure failure() {
            return failure;
        }
    }

    private record Terminal(String status, String timestampField, String routingKey) {
    }

    public Event validate(Delivery delivery) throws Rejected {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(delivery.getBody())).toString();
            JsonNode envelope = CanonicalNotificationJson.MAPPER.readTree(text);
            require(envelope != null && envelope.isObject());
            JsonNode version = envelope.path("schemaVersion");
            require(version.isIntegralNumber() && version.bigIntegerValue().signum() > 0);
            if (!version.canConvertToInt() || version.intValue() != 1) {
                throw new Rejected(Failure.UNSUPPORTED_VERSION);
            }

            String id = text(envelope, "eventId");
            String orderId = text(envelope, "aggregateId");
            JsonNode aggregateVersion = envelope.path("aggregateVersion");
            require(UUID.matcher(id).matches() && IDENTIFIER.matcher(orderId).matches()
                    && aggregateVersion.isIntegralNumber() && aggregateVersion.canConvertToLong()
                    && aggregateVersion.longValue() > 0);
            JsonNode command = envelope.path("commandId");
            require(command.isNull() || validTracingId(command));
            require(validTracingId(envelope.path("correlationId")));
            String correlation = envelope.get("correlationId").textValue();
            String type = text(envelope, "eventType");
            Terminal terminal = switch (type) {
                case "OrderConfirmed" -> new Terminal("CONFIRMED", "confirmedAt", "order.confirmed.v1");
                case "OrderFailed" -> new Terminal("FAILED", "failedAt", "order.failed.v1");
                case "OrderExpired" -> new Terminal("EXPIRED", "expiredAt", "order.expired.v1");
                default -> throw new Rejected(Failure.INVALID_ENVELOPE);
            };
            require("order-service".equals(text(envelope, "producer")) && !envelope.has("envelopeDedupeHash"));
            JsonNode payload = envelope.path("payload");
            require(payload.isObject() && orderId.equals(text(payload, "orderId"))
                    && terminal.status().equals(text(payload, "status"))
                    && utc(envelope, "occurredAt").equals(utc(payload, terminal.timestampField())));
            if ("FAILED".equals(terminal.status())) {
                require(Set.of("INVENTORY_REJECTED", "PAYMENT_FAILED").contains(text(payload, "reasonCode")));
            }
            String payloadHash = text(envelope, "payloadHash");
            if (!HASH.matcher(payloadHash).matches() || !payloadHash.equals(CanonicalNotificationJson.hash(payload))) {
                throw new Rejected(Failure.PAYLOAD_HASH_MISMATCH);
            }
            validateMetadata(delivery, id, correlation, type, terminal.routingKey());
            return new Event(id, type, 1, payloadHash, CanonicalNotificationJson.hash(envelope), correlation, payload);
        } catch (IOException | DateTimeParseException invalid) {
            throw new Rejected(Failure.INVALID_ENVELOPE);
        }
    }

    private static void validateMetadata(Delivery delivery, String id, String correlation, String type,
                                         String routingKey) throws Rejected {
        AMQP.BasicProperties properties = delivery.getProperties();
        Object header = properties.getHeaders() == null ? null : properties.getHeaders().get("schemaVersion");
        if (!"row.events.v1".equals(delivery.getEnvelope().getExchange())
                || !routingKey.equals(delivery.getEnvelope().getRoutingKey())
                || !id.equals(properties.getMessageId()) || !correlation.equals(properties.getCorrelationId())
                || !type.equals(properties.getType()) || !"application/json".equals(properties.getContentType())
                || !"UTF-8".equalsIgnoreCase(properties.getContentEncoding())
                || !Integer.valueOf(2).equals(properties.getDeliveryMode()) || properties.getExpiration() != null
                || (header != null && !Set.of(1, 1L, (short) 1, (byte) 1).contains(header))) {
            throw new Rejected(Failure.BROKER_METADATA_MISMATCH);
        }
    }

    private static Instant utc(JsonNode node, String name) throws Rejected {
        String value = text(node, name);
        require(value.endsWith("Z"));
        return Instant.parse(value);
    }

    private static boolean validTracingId(JsonNode value) {
        return value.isTextual() && !value.textValue().isBlank()
                && value.textValue().codePointCount(0, value.textValue().length()) <= 128;
    }

    private static String text(JsonNode node, String name) throws Rejected {
        JsonNode value = node.path(name);
        require(value.isTextual() && !value.textValue().isBlank());
        return value.textValue();
    }

    private static void require(boolean condition) throws Rejected {
        if (!condition) {
            throw new Rejected(Failure.INVALID_ENVELOPE);
        }
    }
}
