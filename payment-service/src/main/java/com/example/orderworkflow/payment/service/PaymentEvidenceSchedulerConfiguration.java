package com.example.orderworkflow.payment.service;

import static com.example.orderworkflow.payment.api.PaymentDtos.IDENTIFIER_PATTERN;

import java.sql.SQLException;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

@Configuration(proxyBeanMethods = false)
@Conditional(PaymentEvidenceSchedulerConfiguration.Enabled.class)
class PaymentEvidenceSchedulerConfiguration {
    private static final String PREFIX = "payment.evidence-delivery.";

    static final class Enabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return switch (context.getEnvironment().getProperty(PREFIX + "scheduler.enabled", "false")) {
                case "true" -> true;
                case "false" -> false;
                default -> throw invalid();
            };
        }
    }

    @Bean
    PaymentEvidenceScheduler paymentEvidenceScheduler(Environment env, DataSource db, PaymentEvidenceSender sender) {
        require(java.util.Arrays.equals(env.getActiveProfiles(), new String[]{"payment-evidence-it"}));
        require("true".equals(env.getProperty(PREFIX + "fixture-sender-enabled")));
        require("true".equals(env.getProperty(PREFIX + "fixture-enqueue-enabled")));
        require(Binder.get(env).bind("spring.lifecycle.timeout-per-shutdown-phase", Duration.class)
                .orElse(Duration.ofSeconds(30)).compareTo(Duration.ofSeconds(10)) >= 0);
        String origin = env.getProperty(PREFIX + "order-origin", "");
        require(origin.matches("https://(127[.]0[.]0[.]1|localhost):[1-9][0-9]{0,4}/?"));
        require(java.net.URI.create(origin).getPort() <= 65535);
        require(!env.getProperty(PREFIX + "ssl-bundle", "").isBlank());
        require(env.getProperty("ORDER_INTERNAL_PAYMENT_TOKEN", "").matches("[A-Za-z0-9_-]{43,128}"));
        Set<String> cohort = parse(env.getProperty(PREFIX + "fixture-capture-cohort", ""));
        String database = env.getProperty(PREFIX + "scheduler.database", "");
        String marker = env.getProperty(PREFIX + "scheduler.fixture-id", "");
        require(database.matches("gate_payment_[0-9a-f]{32}") && uuid(marker));
        return new PaymentEvidenceScheduler(sender, () -> verify(db, database, marker, cohort));
    }

    private static Set<String> parse(String raw) {
        Set<String> pairs = new HashSet<>();
        for (String pair : raw.split(",", -1)) {
            String[] fields = pair.split(":", -1);
            require(fields.length == 2 && fields[0].matches(IDENTIFIER_PATTERN) && uuid(fields[1]));
            require(pairs.add(pair));
        }
        return Set.copyOf(pairs);
    }

    private static boolean uuid(String value) {
        return value.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                && UUID.fromString(value).toString().equals(value);
    }

    // Cohort gates enqueue only. Require a dedicated harness-created database on every start.
    private static void verify(DataSource db, String database, String marker, Set<String> cohort) {
        try (var connection = db.getConnection(); var query = connection.createStatement()) {
            require(connection.getMetaData().getURL().matches(
                    "jdbc:postgresql://(localhost|127[.]0[.]0[.]1):[0-9]+/" + database + "([?].*)?"));
            query.setQueryTimeout(2);
            try (var identity = query.executeQuery("""
                    SELECT current_database(), shobj_description(oid, 'pg_database'), current_schema()
                    FROM pg_database WHERE datname=current_database()
                    """)) {
                require(identity.next() && database.equals(identity.getString(1))
                        && ("payment-evidence-it:" + marker + ":" + String.join(",", new java.util.TreeSet<>(cohort)))
                                .equals(identity.getString(2))
                        && "public".equals(identity.getString(3)));
            }
            try (var rows = query.executeQuery("""
                    SELECT j.response_snapshot->>'orderId', j.response_snapshot->>'attemptId'
                    FROM payment_evidence_delivery d LEFT JOIN operation_journal j ON j.journal_id=d.journal_id AND j.operation='CAPTURE'
                    """)) {
                while (rows.next()) {
                    require(rows.getString(1) != null && cohort.contains(rows.getString(1) + ":" + rows.getString(2)));
                }
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Payment Evidence database verification failed");
        }
    }

    private static void require(boolean valid) {
        if (!valid) throw invalid();
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Invalid isolated Payment Evidence scheduler configuration");
    }
}
