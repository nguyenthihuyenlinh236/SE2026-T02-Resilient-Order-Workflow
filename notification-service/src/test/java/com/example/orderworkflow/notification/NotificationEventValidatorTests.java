package com.example.orderworkflow.notification;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.Envelope;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

class NotificationEventValidatorTests {
    private final NotificationEventValidator validator = new NotificationEventValidator();

    @Test
    void tracingIdsKeepTheirValueAndEnforceTheContractBoundary() throws Exception {
        ObjectNode body = (ObjectNode) fixture("order-confirmed.json");
        String boundary = " " + "a".repeat(126) + " ";
        for (String field : new String[] {"commandId", "correlationId"}) {
            ObjectNode candidate = body.deepCopy().put(field, boundary);
            var valid = validator.validate(delivery(candidate));
            assertThat(valid.envelopeHash()).isEqualTo(CanonicalNotificationJson.hash(candidate));
            for (String invalid : new String[] {" ", "a".repeat(129)}) {
                candidate.put(field, invalid);
                rejected(delivery(candidate), NotificationEventValidator.Failure.INVALID_ENVELOPE);
            }
            candidate.put(field, 7);
            rejected(delivery(candidate), NotificationEventValidator.Failure.INVALID_ENVELOPE);
            candidate.remove(field);
            rejected(delivery(candidate), NotificationEventValidator.Failure.INVALID_ENVELOPE);
        }
        validator.validate(delivery(body.deepCopy().putNull("commandId")));
        rejected(delivery(body.deepCopy().putNull("correlationId")), NotificationEventValidator.Failure.INVALID_ENVELOPE);
    }

    @Test
    void matchesAllCanonicalHashesAndIgnoresDeliveryMetadata() throws Exception {
        JsonNode manifest = fixture("manifest.json");
        for (JsonNode entry : manifest.withArray("cases")) {
            JsonNode body = fixture(entry.path("body").asText());
            var original = validator.validate(delivery(body));
            var replay = validator.validate(delivery(body, true));
            assertThat(original.payloadHash()).isEqualTo(body.path("payloadHash").asText());
            assertThat(original.envelopeHash()).isEqualTo(entry.path("envelopeDedupeHash").asText());
            assertThat(replay).isEqualTo(original);
        }
    }

    @Test
    void rejectsUnsupportedVersionPayloadHashAndRoutingMismatch() throws Exception {
        ObjectNode body = (ObjectNode) fixture("order-confirmed.json");
        body.put("schemaVersion", 2);
        rejected(delivery(body), NotificationEventValidator.Failure.UNSUPPORTED_VERSION);
        body.put("schemaVersion", 1);
        ((ObjectNode) body.path("payload")).put("optional", 1);
        rejected(delivery(body), NotificationEventValidator.Failure.PAYLOAD_HASH_MISMATCH);
        ((ObjectNode) body.path("payload")).remove("optional");
        Delivery valid = delivery(body);
        rejected(new Delivery(new Envelope(7, false, "row.events.v1", "order.failed.v1"),
                valid.getProperties(), valid.getBody()), NotificationEventValidator.Failure.BROKER_METADATA_MISMATCH);
    }

    @Test
    void rejectsDuplicateJsonFieldsMalformedUtf8AndTrailingContent() throws Exception {
        JsonNode body = fixture("order-confirmed.json");
        Delivery valid = delivery(body);
        for (byte[] bytes : new byte[][] {
                ("{\"schemaVersion\":1," + body.toString().substring(1)).getBytes(UTF_8),
                new byte[] {(byte) 0xc3, 0x20}, (body.toString() + " {}").getBytes(UTF_8)
        }) {
            rejected(new Delivery(valid.getEnvelope(), valid.getProperties(), bytes),
                    NotificationEventValidator.Failure.INVALID_ENVELOPE);
        }
    }

    @Test
    void canonicalizesNestedOptionalFieldsAndRejectsLoneSurrogates() throws Exception {
        ObjectNode envelope = (ObjectNode) fixture("order-confirmed.json");
        ObjectNode payload = (ObjectNode) envelope.path("payload");
        payload.putObject("extension").put("z", "\u000b/😀").put("a", true);
        envelope.put("payloadHash", CanonicalNotificationJson.hash(payload));
        assertThat(validator.validate(delivery(envelope)).payloadHash()).isEqualTo(envelope.path("payloadHash").asText());
        payload.put("invalid", "\uD800");
        assertThatThrownBy(() -> CanonicalNotificationJson.hash(payload)).isInstanceOf(IOException.class);
    }

    static JsonNode fixture(String name) throws IOException {
        return CanonicalNotificationJson.MAPPER.readTree(
                new ClassPathResource("canonical-events/" + name).getContentAsByteArray());
    }

    static Delivery delivery(JsonNode body) {
        return delivery(body, false);
    }

    private static Delivery delivery(JsonNode body, boolean redelivered) {
        String status = body.path("payload").path("status").asText().toLowerCase(java.util.Locale.ROOT);
        var properties = new AMQP.BasicProperties.Builder().messageId(body.path("eventId").asText())
                .correlationId(body.path("correlationId").asText()).type(body.path("eventType").asText())
                .contentType("application/json").contentEncoding("UTF-8").deliveryMode(2)
                .headers(Map.of("schemaVersion", 1, "test-delivery-count", redelivered ? 2 : 1)).build();
        return new Delivery(new Envelope(1, redelivered, "row.events.v1", "order." + status + ".v1"),
                properties, body.toString().getBytes(UTF_8));
    }

    private void rejected(Delivery delivery, NotificationEventValidator.Failure failure) {
        assertThatThrownBy(() -> validator.validate(delivery)).isInstanceOfSatisfying(
                NotificationEventValidator.Rejected.class, rejected -> assertThat(rejected.failure()).isEqualTo(failure));
    }
}
