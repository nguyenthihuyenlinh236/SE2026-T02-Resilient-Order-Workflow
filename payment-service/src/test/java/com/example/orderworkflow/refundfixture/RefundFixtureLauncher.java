package com.example.orderworkflow.refundfixture;

import com.example.orderworkflow.payment.service.FailedRefundTransaction;
import com.example.orderworkflow.payment.service.PaymentEvidenceSender;
import com.example.orderworkflow.payment.service.PaymentOrderGateClient;
import com.example.orderworkflow.payment.service.RefundTransaction;

import com.example.orderworkflow.payment.PaymentServiceApplication;
import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims;
import com.example.orderworkflow.payment.repository.RefundCaptureBindingRepository;
import com.example.orderworkflow.payment.repository.RefundReplayRepository;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** Opt-in test classpath only. The parent controls owner outcome and pump ticks through stdin. */
public final class RefundFixtureLauncher {
    private RefundFixtureLauncher() {}

    @org.springframework.context.annotation.Profile("integration & !prod & !production")
    static class Rejection {
        @Bean
        @Primary
        RefundTransaction failedOwner(PaymentEffectRepository effects, RefundCaptureBindingRepository bindings,
                RefundReplayRepository replay, PaymentOrderGateClient gate) {
            return new FailedRefundTransaction(effects, bindings, replay, gate);
        }
    }

    public static void main(String[] args) throws Exception {
        var input = new java.io.BufferedReader(new java.io.InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8));
        var app = new SpringApplication(PaymentServiceApplication.class);
        String outcome = input.readLine();
        if ("FAILED".equals(outcome)) app.addPrimarySources(java.util.List.of(Rejection.class));
        else if (!"SUCCEEDED".equals(outcome)) throw new IllegalArgumentException("Missing owner outcome");
        try (var context = app.run(args)) {
            var sender = context.getBean(PaymentEvidenceSender.class);
            for (String action; (action = input.readLine()) != null;) {
                if ("CLAIM_AND_EXIT".equals(action)) {
                    context.getBean(PaymentEvidenceDeliveryClaims.class)
                            .claimNext(PaymentEvidenceDeliveryClaims.Queue.DUE).orElseThrow();
                    return;
                }
                if (!"SEND".equals(action)) throw new IllegalArgumentException("Unexpected fixture action");
                System.out.println("Refund fixture sender tick=" + sender.runOnce());
            }
        }
    }
}
