package com.example.orderworkflow.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class PaymentDemoActivationTests {

    private static final String OPT_IN =
            "payment.capture.http.demo-admission-enabled";

    private static MockEnvironment validEnvironment() {
        var env = new MockEnvironment();
        env.setActiveProfiles("payment-evidence-it");

        env.withProperty(OPT_IN, "true")
                .withProperty("payment.evidence-delivery.scheduler.enabled", "true")
                .withProperty("payment.evidence-delivery.fixture-sender-enabled", "true")
                .withProperty("payment.evidence-delivery.fixture-enqueue-enabled", "true")
                .withProperty("payment.evidence-delivery.order-origin", "https://127.0.0.1:8443")
                .withProperty("payment.evidence-delivery.ssl-bundle", "fixture")
                .withProperty("payment.capture.http.authority-origin", "https://127.0.0.1:8443")
                .withProperty("ORDER_INTERNAL_PAYMENT_TOKEN", "a".repeat(43))
                .withProperty("spring.flyway.enabled", "false")
                .withProperty("spring.sql.init.mode", "never");

        return env;
    }

    @Test
    void defaultIsOff() {
        assertThat(PaymentEvidenceSchedulerConfiguration.dynamicEnabled(
                new MockEnvironment())).isFalse();
    }

    @Test
    void explicitIsolatedConfigurationPassesPropertyValidation() {
        PaymentEvidenceSchedulerConfiguration.validateDynamic(
                validEnvironment());
    }

    @Test
    void malformedOptInRejected() {
        var env = validEnvironment().withProperty(OPT_IN, "yes");

        assertThatThrownBy(() ->
                PaymentEvidenceSchedulerConfiguration.dynamicEnabled(env))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void disabledOptInRejected() {
        reject(validEnvironment().withProperty(OPT_IN, "false"));
    }

    @Test
    void productionProfileRejected() {
        var env = validEnvironment();
        env.setActiveProfiles("prod");
        reject(env);
    }

    @Test
    void mixedProfilesRejected() {
        var env = validEnvironment();
        env.setActiveProfiles("payment-evidence-it", "prod");
        reject(env);
    }

    @Test
    void staticAndDynamicCohortsCannotMix() {
        String pair = "ORD-1:00000000-0000-0000-0000-000000000001";

        reject(validEnvironment().withProperty(
                "payment.capture.http.fixture-cohort", pair));

        reject(validEnvironment().withProperty(
                "payment.evidence-delivery.fixture-capture-cohort", pair));

        assertThatThrownBy(() ->
                PaymentEvidenceSchedulerConfiguration.validate(
                        validEnvironment()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void schedulerAndEnqueueMustBeEnabled() {
        for (String property : java.util.List.of(
                "payment.evidence-delivery.scheduler.enabled",
                "payment.evidence-delivery.fixture-sender-enabled",
                "payment.evidence-delivery.fixture-enqueue-enabled")) {
            reject(validEnvironment().withProperty(property, "false"));
        }
    }

    @Test
    void nonIsolatedAuthorityRejected() {
        for (String origin : java.util.List.of(
                "",
                "http://127.0.0.1:8443",
                "https://example.com:8443",
                "https://127.0.0.1:65536")) {
            reject(validEnvironment().withProperty(
                    "payment.capture.http.authority-origin", origin));
        }
    }

    @Test
    void automaticSchemaInitializationRejected() {
        reject(validEnvironment().withProperty(
                "spring.flyway.enabled", "true"));

        reject(validEnvironment().withProperty(
                "spring.sql.init.mode", "always"));
    }

    private static void reject(MockEnvironment env) {
        assertThatThrownBy(() ->
                PaymentEvidenceSchedulerConfiguration.validateDynamic(env))
                .isInstanceOf(IllegalStateException.class);
    }
}
