package com.example.orderworkflow.notification;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.OffsetDateTime;
import java.util.UUID;

import com.rabbitmq.client.Delivery;
import org.springframework.transaction.annotation.Transactional;

public class NotificationQuarantineService {
    private final QuarantineRepository repository;
    private final QuarantineCipher cipher;

    public NotificationQuarantineService(QuarantineRepository repository, QuarantineCipher cipher) {
        this.repository = repository;
        this.cipher = cipher;
    }

    @Transactional(rollbackFor = {IOException.class, GeneralSecurityException.class})
    public void persist(Delivery delivery, NotificationDeliveryHandler.Result result, OffsetDateTime observedAt, OffsetDateTime retainUntil)
            throws IOException, GeneralSecurityException {
        byte[] raw = delivery.getBody();
        var properties = delivery.getProperties();
        var conflict = result.conflict();
        String brokerId = uuid(properties.getMessageId());
        String eventId = conflict == null ? brokerId : conflict.observed().eventId();
        var metadata = CanonicalNotificationJson.MAPPER.createObjectNode();
        copySafe(metadata, "exchange", delivery.getEnvelope().getExchange());
        copySafe(metadata, "routing_key", delivery.getEnvelope().getRoutingKey());
        copySafe(metadata, "content_type", properties.getContentType());
        copySafe(metadata, "content_encoding", properties.getContentEncoding());
        copySafe(metadata, "message_id", brokerId);
        copySafe(metadata, "type", properties.getType());
        if (properties.getDeliveryMode() != null) {
            metadata.put("delivery_mode", properties.getDeliveryMode());
        }
        String observedPayloadHash = null;
        String originalPayloadHash = null;
        if (conflict != null) {
            var observed = conflict.observed();
            observedPayloadHash = observed.payloadHash();
            originalPayloadHash = conflict.original().payloadHash();
            metadata.put("body_event_id", observed.eventId());
            metadata.put("observed_envelope_hash", observed.envelopeHash());
            metadata.put("original_envelope_hash", conflict.original().envelopeDedupeHash());
            String correlation = observed.correlationId();
            if (correlation.matches("[A-Za-z0-9_-]{1,128}")) {
                metadata.put("correlation_id", correlation);
            } else {
                metadata.put("correlation_id_sha256", QuarantineCipher.fingerprint(
                        correlation.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            }
        }
        repository.insert(new QuarantineRepository.Entry(UUID.randomUUID(), eventId,
                observedPayloadHash, originalPayloadHash, result.reason(),
                null, cipher.seal(raw), QuarantineCipher.fingerprint(raw), raw.length, metadata.toString(),
                observedAt, OffsetDateTime.now(java.time.ZoneOffset.UTC), retainUntil));
    }

    private static String uuid(String value) {
        if (value == null || value.length() != 36) {
            return null;
        }
        try {
            return UUID.fromString(value).toString();
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static void copySafe(com.fasterxml.jackson.databind.node.ObjectNode metadata, String key, String value) {
        if (value != null && value.matches("[A-Za-z0-9_./-]{1,128}")) {
            metadata.put(key, value);
        }
    }
}
