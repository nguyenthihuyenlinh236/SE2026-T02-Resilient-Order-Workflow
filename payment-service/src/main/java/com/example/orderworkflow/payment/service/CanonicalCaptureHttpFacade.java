package com.example.orderworkflow.payment.service;

import com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Narrow, fixture-only bridge from the canonical HTTP controller to the
 * already verified Capture domain adapter. It is deliberately disabled unless
 * an explicit finite cohort is configured.
 */
@Component
public final class CanonicalCaptureHttpFacade {
    private static final org.slf4j.Logger TIMINGS = org.slf4j.LoggerFactory.getLogger("payment.fixture.timings");
    private final CanonicalCaptureReplayRepository replay;
    private final Set<String> cohort;
    private final ExperimentalCaptureAttemptAdapter adapter;
    private final PaymentDemoAdmissionCapability demo;

    public CanonicalCaptureHttpFacade(PlatformTransactionManager transactions,
            CanonicalCaptureReplayRepository replay, CanonicalCaptureService capture,
            @Value("${payment.capture.http.fixture-cohort:}") String configuredCohort,
            @Value("${payment.capture.http.authority-origin:}") String authorityOrigin,
            @Value("${ORDER_INTERNAL_PAYMENT_TOKEN:}") String authorityToken,
            @Value("${payment.capture.http.authority-connect-timeout-ms:500}") long connectTimeoutMs) {
        this(transactions, replay, capture, configuredCohort,
                authorityOrigin, authorityToken, connectTimeoutMs, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CanonicalCaptureHttpFacade(PlatformTransactionManager transactions,
            CanonicalCaptureReplayRepository replay, CanonicalCaptureService capture,
            @Value("${payment.capture.http.fixture-cohort:}") String configuredCohort,
            @Value("${payment.capture.http.authority-origin:}") String authorityOrigin,
            @Value("${ORDER_INTERNAL_PAYMENT_TOKEN:}") String authorityToken,
            @Value("${payment.capture.http.authority-connect-timeout-ms:500}") long connectTimeoutMs,
            org.springframework.core.env.Environment env,
            javax.sql.DataSource db,
            org.springframework.jdbc.core.JdbcTemplate jdbc,
            org.springframework.beans.factory.config.ConfigurableListableBeanFactory beans) {
        this(transactions, replay, capture, configuredCohort,
                authorityOrigin, authorityToken, connectTimeoutMs,
                verifiedDemo(env, db, jdbc, transactions, beans, replay, capture));
    }

    private CanonicalCaptureHttpFacade(PlatformTransactionManager transactions,
            CanonicalCaptureReplayRepository replay, CanonicalCaptureService capture,
            String configuredCohort, String authorityOrigin,
            String authorityToken, long connectTimeoutMs,
            PaymentDemoAdmissionCapability demo) {
        this.replay = replay;
        this.demo = demo;
        this.cohort = parseCohort(configuredCohort);

        if (demo != null && !cohort.isEmpty()) {
            throw new IllegalStateException("Mixed Capture fixture modes");
        }

        if (cohort.isEmpty() && demo == null) {
            this.adapter = null;
        } else {
            if (authorityOrigin.isBlank() || authorityToken.isBlank()) {
                throw new IllegalStateException("Capture HTTP fixture cohort requires Order Attempt authority");
            }
            var authority = new PaymentAttemptAuthorityClient(authorityOrigin, authorityToken,
                    Duration.ofMillis(connectTimeoutMs));
            this.adapter = new ExperimentalCaptureAttemptAdapter(
                    transactions, replay, authority, capture, System::nanoTime, demo);
        }
    }

    private static PaymentDemoAdmissionCapability verifiedDemo(
            org.springframework.core.env.Environment env,
            javax.sql.DataSource db,
            org.springframework.jdbc.core.JdbcTemplate jdbc,
            PlatformTransactionManager transactions,
            org.springframework.beans.factory.config.ConfigurableListableBeanFactory beans,
            CanonicalCaptureReplayRepository replay,
            CanonicalCaptureService capture) {
        if (!PaymentEvidenceSchedulerConfiguration.dynamicEnabled(env)) {
            if (db instanceof PaymentEvidenceSchedulerConfiguration.DynamicFixtureDatabase) {
                throw new IllegalStateException("Dynamic Capture requires explicit opt-in");
            }
            return null;
        }

        PaymentEvidenceSchedulerConfiguration.validateDynamic(env);

        if (!(db instanceof PaymentEvidenceSchedulerConfiguration.DynamicFixtureDatabase dynamic)
                || beans.getSingleton("dataSource") != db
                || beans.getBeansOfType(javax.sql.DataSource.class).size() != 1
                || beans.getBeansOfType(PlatformTransactionManager.class).size() != 1
                || jdbc.getClass() != org.springframework.jdbc.core.JdbcTemplate.class
                || jdbc.getDataSource() != db
                || transactions.getClass() != org.springframework.jdbc.support.JdbcTransactionManager.class
                || ((org.springframework.jdbc.support.JdbcTransactionManager) transactions).getDataSource() != db) {
            throw new IllegalStateException("Invalid dynamic Capture database wiring");
        }

        dynamic.verifyTarget(env);

        var sender = beans.getBean(PaymentEvidenceSender.class);

        PaymentEvidenceSchedulerConfiguration.verifyWiring(
                sender, jdbc, transactions, db);

        PaymentEvidenceSchedulerConfiguration.verifyCaptureWiring(
                capture, replay, sender, jdbc);

        return dynamic.capability();
    }

    public JsonNode capture(CanonicalCaptureCommand command) {
        if (adapter == null || (demo == null && !cohort.contains(cohortKey(command)))) {
            return replay.replayForAuthenticatedOrder(command).orElseThrow(() ->
                    new PaymentException(503, "SERVICE_UNAVAILABLE", "Canonical Capture authority is unavailable"));
        }
        // The adapter includes authenticated replay in its monotonic budget.
        if (!TIMINGS.isDebugEnabled()) return adapter.captureAuthenticated(command);
        var phases = new java.util.ArrayList<CaptureAttemptBudget.Timing>();
        long start = System.nanoTime();
        try {
            return adapter.captureAuthenticated(command, phases::add);
        } finally {
            long elapsed = System.nanoTime() - start;
            // Emit durations only, after the transaction and outside the measured interval.
            TIMINGS.debug("fixture_adapter_ns={} phases_ns={}", elapsed,
                    phases.stream().map(t -> t.phase() + "=" + t.elapsedNanos())
                            .collect(Collectors.joining(",")));
        }
    }

    private static String cohortKey(CanonicalCaptureCommand command) {
        return command.orderId() + ":" + command.attemptId();
    }

    static Set<String> parseCohort(String raw) {
        if (raw == null || raw.isBlank()) return Set.of();
        var values = Arrays.stream(raw.split(",", -1)).map(String::trim).collect(Collectors.toSet());
        if (values.stream().anyMatch(value -> !validEntry(value))) {
            throw new IllegalStateException("PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT must contain finite order:attempt entries");
        }
        return Set.copyOf(values);
    }

    private static boolean validEntry(String value) {
        if (value == null || value.isBlank()) return false;
        int separator = value.lastIndexOf(':');
        if (separator <= 0 || separator == value.length() - 1) return false;
        String order = value.substring(0, separator);
        String attempt = value.substring(separator + 1);
        if (!order.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) return false;
        try {
            return UUID.fromString(attempt).toString().equals(attempt);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
