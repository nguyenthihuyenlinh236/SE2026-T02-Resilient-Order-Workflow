package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Action;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Claim;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Failure;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims.Queue;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentDemoEvidenceSenderTests {

    private final PaymentEvidenceDeliveryClaims claims =
            mock(PaymentEvidenceDeliveryClaims.class);

    private final PaymentEffectRepository proofs =
            mock(PaymentEffectRepository.class);

    private final PaymentEvidenceHttpsClient client =
            mock(PaymentEvidenceHttpsClient.class);

    private final PaymentEvidenceSender sender =
            new PaymentEvidenceSender(claims, proofs, client);

    private final PaymentDemoAdmissionCapability demo =
            new PaymentDemoAdmissionCapability(
                    UUID.randomUUID(), "OWNER-1", 3);

    private final Claim claim = new Claim(
            UUID.randomUUID(),
            UUID.randomUUID(),
            "D01-SENDER",
            Action.POST,
            1L,
            Instant.now().plusSeconds(15));

    @Test
    void missingDynamicProofHoldsWithoutStaticFallback() {
        when(claims.claimNext(Queue.DUE))
                .thenReturn(Optional.of(claim));

        when(proofs.findDemoDeliveryEnvelope(
                claim, demo.sessionId(),
                demo.principalId(), demo.maxAttempts()))
                .thenReturn(Optional.empty());

        assertThat(sender.runDemoOnce(demo)).isTrue();

        verify(proofs).findDemoDeliveryEnvelope(
                claim, demo.sessionId(),
                demo.principalId(), demo.maxAttempts());

        verify(claims).hold(
                claim, Failure.LOCAL_PROOF_MISMATCH);

        verify(proofs, never()).findDeliveryEnvelope(any());
        verifyNoInteractions(client);
        verifyNoMoreInteractions(proofs);
    }

    @Test
    void exactDynamicProofUsesExistingTransport() throws Exception {
        var evidence = new ObjectMapper().createObjectNode()
                .put("evidenceId", "D01-EVIDENCE");

        when(claims.claimNext(Queue.DUE))
                .thenReturn(Optional.of(claim));

        when(proofs.findDemoDeliveryEnvelope(
                claim, demo.sessionId(),
                demo.principalId(), demo.maxAttempts()))
                .thenReturn(Optional.of(evidence));

        when(client.exchange(claim, evidence))
                .thenThrow(new java.io.IOException(
                        "Fixture transport unavailable"));

        assertThat(sender.runDemoOnce(demo)).isTrue();

        verify(proofs).findDemoDeliveryEnvelope(
                claim, demo.sessionId(),
                demo.principalId(), demo.maxAttempts());

        verify(client).exchange(claim, evidence);

        verify(proofs, never()).findDeliveryEnvelope(any());
        verifyNoMoreInteractions(proofs, client);
    }

    @Test
    void nullCapabilityCannotClaimOrSend() {
        assertThatThrownBy(() -> sender.runDemoOnce(null))
                .isInstanceOf(NullPointerException.class);

        verifyNoInteractions(claims, proofs, client);
    }
}
