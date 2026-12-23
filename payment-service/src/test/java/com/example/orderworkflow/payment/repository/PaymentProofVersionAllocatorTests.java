package com.example.orderworkflow.payment.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.orderworkflow.payment.repository.PaymentEffectRepository.Invocation;
import com.example.orderworkflow.payment.service.CanonicalCaptureCommand;
import com.example.orderworkflow.payment.service.CanonicalRefundIdentity;
import java.math.BigInteger;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class PaymentProofVersionAllocatorTests {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine");

    @org.junit.jupiter.api.Test
    void allocatesRefundVersionFromSuccessfulCapture() {
        String schema = "refund_proof_" + UUID.randomUUID().toString().replace("-", "");
        String url = POSTGRES.getJdbcUrl();

        Flyway.configure()
                .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).defaultSchema(schema).load().migrate();

        var db = new DriverManagerDataSource(
                url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword());

        var jdbc = new JdbcTemplate(db);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var mode = new PaymentWriteModeRepository(jdbc);
        var effects = new PaymentEffectRepository(jdbc, mode);

        tx.executeWithoutResult(s -> mode.cutOverToCanonical());

        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 200, 0)");

        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();

        var capture = new CanonicalCaptureCommand(
                UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, "a".repeat(64), "ORDER-1", obligation, attempt,
                "OWNER-1", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");

        String payment = tx.execute(s -> {
            var grant = new Invocation(
                    capture.commandId(), capture.intentId(), "TX-CAPTURE", 1);

            String id = effects.prepareCapture(
                    capture, "OWNER-1", capture.payloadHash(), 1, grant);

            assertThat(effects.postCapture(
                    "ORDER-1", obligation, "OWNER-1", attempt, grant))
                    .isEqualTo("SUCCEEDED");

            effects.saveCaptureProof(capture, grant);
            return id;
        });

        var captureBefore = jdbc.queryForList(
                "SELECT * FROM payment_journal_proof_history WHERE operation='CAPTURE'");

        var refund = new CanonicalRefundIdentity(
                "ORDER-1", payment, CanonicalRefundIdentity.Reason.ORDER_FAILED,
                UUID.randomUUID(), UUID.randomUUID());

        tx.executeWithoutResult(s -> {
            var prepared = effects.prepareRefund(refund, obligation, "OWNER-1");
            assertThat(prepared.replay()).isFalse();

            effects.postRefund("ORDER-1", obligation, "OWNER-1",
                    prepared.refundId(),
                    new Invocation(refund.commandId(), refund.intentId(), "TX-REFUND", 1));
        });

        assertThatThrownBy(() ->
                PaymentProofVersionAllocator.nextRefund(
                        jdbc, refund.intentId(), refund.commandId(),
                        attempt, obligation))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("requires a transaction");

        tx.executeWithoutResult(s -> {
            jdbc.queryForObject("""
                    SELECT obligation_id FROM payment_obligations
                    WHERE obligation_id = ? FOR UPDATE
                    """, UUID.class, obligation);

            assertThat(PaymentProofVersionAllocator.nextRefund(
                    jdbc, refund.intentId(), refund.commandId(),
                    attempt, obligation))
                    .isEqualTo(BigInteger.TWO);
        });

        assertThatThrownBy(() -> tx.executeWithoutResult(s ->
                PaymentProofVersionAllocator.nextRefund(
                        jdbc, refund.intentId(), UUID.randomUUID(),
                        attempt, obligation)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("binding mismatch");

        assertThatThrownBy(() -> tx.executeWithoutResult(s ->
                PaymentProofVersionAllocator.nextRefund(
                        jdbc, UUID.randomUUID(), refund.commandId(),
                        attempt, obligation)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("binding mismatch");

        assertThatThrownBy(() -> tx.executeWithoutResult(s ->
                PaymentProofVersionAllocator.nextRefund(
                        jdbc, refund.intentId(), refund.commandId(),
                        UUID.randomUUID(), obligation)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("binding mismatch");

        assertThatThrownBy(() -> tx.executeWithoutResult(s ->
                PaymentProofVersionAllocator.nextRefund(
                        jdbc, refund.intentId(), refund.commandId(),
                        attempt, UUID.randomUUID())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("binding mismatch");

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_proof_versions",
                Integer.class)).isOne();

        assertThat(jdbc.queryForList(
                "SELECT * FROM payment_journal_proof_history WHERE operation='CAPTURE'"))
                .isEqualTo(captureBefore);
    }

    @org.junit.jupiter.api.Test
    void refundProofIsAtomicAndSharesVersionSpace() {
        String schema = "refund_proof_" + UUID.randomUUID().toString().replace("-", "");
        String url = POSTGRES.getJdbcUrl();

        Flyway.configure()
                .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).defaultSchema(schema).load().migrate();

        var db = new DriverManagerDataSource(
                url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword());

        var jdbc = new JdbcTemplate(db);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var mode = new PaymentWriteModeRepository(jdbc);
        var effects = new PaymentEffectRepository(jdbc, mode);

        tx.executeWithoutResult(s -> mode.cutOverToCanonical());

        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 200, 0)");

        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();

        var capture = new CanonicalCaptureCommand(
                UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, "a".repeat(64), "ORDER-1", obligation, attempt,
                "OWNER-1", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");

        String payment = tx.execute(s -> {
            var grant = new Invocation(
                    capture.commandId(), capture.intentId(), "TX-CAPTURE", 1);

            String id = effects.prepareCapture(
                    capture, "OWNER-1", capture.payloadHash(), 1, grant);

            assertThat(effects.postCapture(
                    "ORDER-1", obligation, "OWNER-1", attempt, grant))
                    .isEqualTo("SUCCEEDED");

            effects.saveCaptureProof(capture, grant);
            return id;
        });

        var captureBefore = jdbc.queryForList(
                "SELECT * FROM payment_journal_proof_history WHERE operation='CAPTURE'");

        var refund = new CanonicalRefundIdentity(
                "ORDER-1", payment, CanonicalRefundIdentity.Reason.ORDER_FAILED,
                UUID.randomUUID(), UUID.randomUUID());

        var deliveryEffects = new PaymentEffectRepository(
                jdbc, mode, true, "ORDER-1:" + attempt);

        var claims = new PaymentEvidenceDeliveryClaims(jdbc);

        var grant = new Invocation(
                refund.commandId(), refund.intentId(), "TX-REFUND", 1);

        Runnable writeRefund = () -> {
            var prepared = effects.prepareRefund(
                    refund, obligation, "OWNER-1");
            assertThat(prepared.replay()).isFalse();

            effects.postRefund(
                    "ORDER-1", obligation, "OWNER-1",
                    prepared.refundId(), grant);

            effects.saveRefundProof(
                    refund, obligation, attempt, grant);

            effects.enqueueRefundEvidence(refund, attempt, "trace");

            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM payment_evidence_delivery",
                    Integer.class)).isZero();

            deliveryEffects.enqueueRefundEvidence(
                    refund, attempt, "trace");

            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM payment_evidence_delivery
                    WHERE state = 'PENDING' AND next_action = 'POST'
                    """, Integer.class)).isOne();
        };

        tx.executeWithoutResult(s -> {
            writeRefund.run();

            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM payment_journal_proof_history
                    WHERE operation = 'REFUND'
                    """, Integer.class)).isOne();

            s.setRollbackOnly();
        });

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM payment_ledger
                WHERE direction = 'CREDIT'
                """, Integer.class)).isZero();

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM refund_obligations
                """, Integer.class)).isZero();

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM operation_journal
                WHERE operation = 'REFUND'
                """, Integer.class)).isZero();

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM payment_journal_proof_history
                WHERE operation = 'REFUND'
                """, Integer.class)).isZero();

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM payment_proof_versions
                """, Integer.class)).isOne();

        assertThat(jdbc.queryForObject("""
                SELECT balance FROM mock_accounts
                WHERE account_id = 'ACCT-1'
                """, java.math.BigDecimal.class))
                .isEqualByComparingTo("100.00");

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM payment_evidence_delivery",
                Integer.class)).isZero();

        tx.executeWithoutResult(s -> writeRefund.run());

        var proof = effects.findExactProof(
                refund.intentId(), BigInteger.TWO,
                "REFUND", refund.commandId()).orElseThrow();

        var first = tx.execute(s -> claims.claimNext(
                PaymentEvidenceDeliveryClaims.Queue.DUE).orElseThrow());

        var envelope = deliveryEffects.findDeliveryEnvelope(first)
                .orElseThrow();

        var expected =
                (com.fasterxml.jackson.databind.node.ObjectNode) proof.deepCopy();

        expected.remove(java.util.List.of(
                "commandKey", "result", "closure", "tombstone"));

        assertThat(envelope.size()).isEqualTo(16);
        assertThat(envelope).isEqualTo(expected);

        assertThat(effects.findDeliveryEnvelope(first)).isEmpty();

        var wrongToken = new PaymentEvidenceDeliveryClaims.Claim(
                first.deliveryId(), UUID.randomUUID(),
                first.correlationId(), first.action(),
                first.attemptCount(), first.leaseUntil());

        assertThat(deliveryEffects.findDeliveryEnvelope(wrongToken))
                .isEmpty();

        jdbc.update("""
                UPDATE payment_evidence_delivery
                SET lease_until = clock_timestamp() - interval '1 second'
                WHERE delivery_id = ?
                """, first.deliveryId());

        assertThat(deliveryEffects.findDeliveryEnvelope(first))
                .isEmpty();

        var reclaimed = tx.execute(s -> claims.claimNext(
                PaymentEvidenceDeliveryClaims.Queue.EXPIRED)
                .orElseThrow());

        assertThat(reclaimed.deliveryId()).isEqualTo(first.deliveryId());
        assertThat(reclaimed.token()).isNotEqualTo(first.token());

        var restartedEffects = new PaymentEffectRepository(
                jdbc, mode, true, "ORDER-1:" + attempt);

        assertThat(restartedEffects.findDeliveryEnvelope(reclaimed))
                .contains(envelope);

        assertThat(tx.execute(s -> claims.completePost(
                first,
                PaymentEvidenceDeliveryClaims.PostDisposition.ACCEPTED,
                java.time.Instant.now())).booleanValue()).isFalse();

        assertThat(tx.execute(s -> claims.completePost(
                reclaimed,
                PaymentEvidenceDeliveryClaims.PostDisposition.ACCEPTED,
                java.time.Instant.now())).booleanValue()).isTrue();

        assertThat(claims.findState(reclaimed.deliveryId()))
                .contains("DELIVERED");

        assertThat(proof.size()).isEqualTo(20);
        assertThat(proof.path("operation").asText()).isEqualTo("REFUND");
        assertThat(proof.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(proof.path("attemptId").asText()).isEqualTo(attempt.toString());
        assertThat(proof.path("resourceId").asText()).isEqualTo(payment);
        assertThat(proof.path("resourceVersion").bigIntegerValue())
                .isEqualTo(BigInteger.TWO);
        assertThat(proof.path("commandKey").asText())
                .isEqualTo(refund.idempotencyKey());
        assertThat(proof.path("commandPayloadHash").asText())
                .isEqualTo(refund.payloadHash());
        assertThat(proof.path("result").size()).isEqualTo(2);
        assertThat(proof.path("result").path("paymentId").asText())
                .isEqualTo(payment);
        assertThat(proof.path("closure").isNull()).isTrue();
        assertThat(proof.path("tombstone").isNull()).isTrue();

        assertThat(effects.findExactProof(
                refund.intentId(), BigInteger.TWO,
                "REFUND", refund.commandId())).contains(proof);

        assertThat(effects.findExactProof(
                refund.intentId(), BigInteger.ONE,
                "REFUND", refund.commandId())).isEmpty();

        assertThat(effects.findExactProof(
                refund.intentId(), BigInteger.TWO,
                "REFUND", UUID.randomUUID())).isEmpty();

        assertThat(effects.findExactProof(
                refund.intentId(), BigInteger.TWO,
                "CAPTURE", refund.commandId())).isEmpty();

        assertThat(effects.findExactProof(
                capture.intentId(), BigInteger.ONE,
                "CAPTURE", capture.commandId())).isPresent();


        assertThat(jdbc.queryForList("""
                SELECT resource_version::text
                FROM payment_proof_versions
                WHERE attempt_id = ?
                ORDER BY resource_version
                """, String.class, attempt))
                .containsExactly("1", "2");

        assertThat(jdbc.queryForObject("""
                SELECT result->>'paymentId'
                FROM payment_journal_proof_history
                WHERE operation = 'REFUND'
                """, String.class)).isEqualTo(payment);

        assertThat(jdbc.queryForObject("""
                SELECT evidence_hash
                FROM payment_journal_proof_history
                WHERE operation = 'REFUND'
                """, String.class)).matches("[0-9a-f]{64}");

        assertThat(jdbc.queryForList("""
                SELECT direction FROM payment_ledger
                """, String.class))
                .containsExactlyInAnyOrder("DEBIT", "CREDIT");

        assertThat(jdbc.queryForObject("""
                SELECT balance FROM mock_accounts
                WHERE account_id = 'ACCT-1'
                """, java.math.BigDecimal.class))
                .isEqualByComparingTo("200.00");

        tx.executeWithoutResult(s -> {
            jdbc.queryForObject("""
                    SELECT obligation_id FROM payment_obligations
                    WHERE obligation_id = ? FOR UPDATE
                    """, UUID.class, obligation);

            assertThat(PaymentProofVersionAllocator.next(
                    jdbc, capture.intentId(), capture.commandId(),
                    attempt, "Capture stream mismatch"))
                    .isEqualTo(BigInteger.valueOf(3));

            assertThatThrownBy(() ->
                    PaymentProofVersionAllocator.nextRefund(
                            jdbc, refund.intentId(), refund.commandId(),
                            attempt, obligation))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stream identity mismatch");
        });

        assertThat(jdbc.queryForList("""
                SELECT * FROM payment_journal_proof_history
                WHERE operation = 'CAPTURE'
                """)).isEqualTo(captureBefore);

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM payment_proof_versions
                """, Integer.class)).isEqualTo(2);
    }


    @org.junit.jupiter.api.Test
    void refundBindingAndExactReplay() {
        String schema = "refund_proof_" + UUID.randomUUID().toString().replace("-", "");
        String url = POSTGRES.getJdbcUrl();

        Flyway.configure()
                .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).defaultSchema(schema).load().migrate();

        var db = new DriverManagerDataSource(
                url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword());

        var jdbc = new JdbcTemplate(db);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var mode = new PaymentWriteModeRepository(jdbc);
        var effects = new PaymentEffectRepository(jdbc, mode);

        tx.executeWithoutResult(s -> mode.cutOverToCanonical());

        jdbc.update("INSERT INTO mock_accounts VALUES ('ACCT-1', 'OWNER-1', 'VND', 200, 0)");

        UUID obligation = UUID.randomUUID();
        UUID attempt = UUID.randomUUID();

        var capture = new CanonicalCaptureCommand(
                UUID.randomUUID(), "trace", UUID.randomUUID(), UUID.randomUUID(),
                1, "a".repeat(64), "ORDER-1", obligation, attempt,
                "OWNER-1", "100.00", "VND",
                "payment:capture:" + obligation + ":" + attempt + ":v1");

        String payment = tx.execute(s -> {
            var grant = new Invocation(
                    capture.commandId(), capture.intentId(), "TX-CAPTURE", 1);

            String id = effects.prepareCapture(
                    capture, "OWNER-1", capture.payloadHash(), 1, grant);

            assertThat(effects.postCapture(
                    "ORDER-1", obligation, "OWNER-1", attempt, grant))
                    .isEqualTo("SUCCEEDED");

            effects.saveCaptureProof(capture, grant);
            return id;
        });

        var captureBefore = jdbc.queryForList(
                "SELECT * FROM payment_journal_proof_history WHERE operation='CAPTURE'");

        var refund = new CanonicalRefundIdentity(
                "ORDER-1", payment, CanonicalRefundIdentity.Reason.ORDER_FAILED,
                UUID.randomUUID(), UUID.randomUUID());


        var bindings = new RefundCaptureBindingRepository(jdbc);

        var replay = new RefundReplayRepository(
                jdbc, new com.fasterxml.jackson.databind.ObjectMapper());

        tx.executeWithoutResult(state -> {
            jdbc.execute("ALTER TABLE payment_journal_proof_history DISABLE TRIGGER USER");
            jdbc.update("UPDATE payment_journal_proof_history SET evidence_hash=repeat('0',64)");
            assertThatThrownBy(() -> bindings.requireBinding(refund))
                    .isInstanceOfSatisfying(com.example.orderworkflow.payment.service.PaymentException.class, error -> {
                        assertThat(error.status()).isEqualTo(503);
                        assertThat(error.code()).isEqualTo("SERVICE_UNAVAILABLE");
                    });
            state.setRollbackOnly();
        });
        var binding = bindings.requireBinding(refund);

        assertThat(binding.obligationId()).isEqualTo(obligation);
        assertThat(binding.successfulAttemptId()).isEqualTo(attempt);
        assertThat(binding.ownerPrincipalId()).isEqualTo("OWNER-1");
        assertThat(binding.amount()).isEqualByComparingTo("100.00");
        assertThat(binding.currency()).isEqualTo("VND");

        assertThat(replay.findReplay(refund, binding)).isEmpty();

        var wrongOrder = new CanonicalRefundIdentity(
                "OTHER-ORDER", payment, refund.reason(),
                refund.intentId(), refund.commandId());

        var wrongPayment = new CanonicalRefundIdentity(
                "ORDER-1", "OTHER-PAYMENT", refund.reason(),
                refund.intentId(), refund.commandId());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> bindings.requireBinding(wrongOrder))
                .isInstanceOfSatisfying(com.example.orderworkflow.payment.service.PaymentException.class, error -> {
                    assertThat(error.status()).isEqualTo(404);
                    assertThat(error.code()).isEqualTo("PAYMENT_NOT_FOUND");
                });

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> bindings.requireBinding(wrongPayment))
                .isInstanceOfSatisfying(com.example.orderworkflow.payment.service.PaymentException.class, error -> {
                    assertThat(error.status()).isEqualTo(404);
                    assertThat(error.code()).isEqualTo("PAYMENT_NOT_FOUND");
                });

        var grant = new Invocation(
                refund.commandId(), refund.intentId(), "TX-REFUND", 1);

        tx.executeWithoutResult(s -> {
            var prepared = effects.prepareRefund(
                    refund, obligation, "OWNER-1");

            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> replay.findReplay(refund, binding))
                    .isInstanceOfSatisfying(com.example.orderworkflow.payment.service.PaymentException.class, error -> {
                    assertThat(error.status()).isEqualTo(409);
                    assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
                });

            effects.postRefund(
                    "ORDER-1", obligation, "OWNER-1",
                    prepared.refundId(), grant);

            effects.saveRefundProof(
                    refund, obligation, attempt, grant);
        });

        var snapshot = replay.findReplay(refund, binding).orElseThrow();

        assertThat(snapshot.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(snapshot.path("paymentId").asText()).isEqualTo(payment);
        assertThat(snapshot.size()).isEqualTo(10);

        assertThat(replay.findReplay(refund, binding))
                .contains(snapshot);

        var conflict = new CanonicalRefundIdentity(
                "ORDER-1", payment, refund.reason(),
                UUID.randomUUID(), UUID.randomUUID());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> replay.findReplay(conflict, binding))
                .isInstanceOfSatisfying(com.example.orderworkflow.payment.service.PaymentException.class, error -> {
                    assertThat(error.status()).isEqualTo(409);
                    assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
                });

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM payment_ledger
                WHERE direction = 'CREDIT'
                """, Integer.class)).isOne();

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM operation_journal
                WHERE operation = 'REFUND'
                """, Integer.class)).isOne();

        assertThat(jdbc.queryForList("""
                SELECT * FROM payment_journal_proof_history
                WHERE operation = 'CAPTURE'
                """)).isEqualTo(captureBefore);
    }

}
