package com.example.orderworkflow.payment.service;

import static com.example.orderworkflow.payment.api.PaymentDtos.IDENTIFIER_PATTERN;

import com.example.orderworkflow.payment.repository.PaymentEffectRepository;
import com.example.orderworkflow.payment.repository.PaymentEvidenceDeliveryClaims;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.ReflectionUtils;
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
                case "true" -> {
                    var env = context.getEnvironment();
                    var factory = context.getBeanFactory();
                    require(factory != null);

                    Object db = factory.getSingleton("dataSource");

                    if (dynamicEnabled(env)) {
                        validateDynamic(env);
                        require(db instanceof DynamicFixtureDatabase);
                        ((DynamicFixtureDatabase) db).verifyTarget(env);
                    } else {
                        validate(env);
                        require(db instanceof FixtureDatabase);
                    }

                    yield true;
                }
                case "false" -> {
                    require(!dynamicEnabled(context.getEnvironment()));
                    var factory = context.getBeanFactory();
                    require(factory == null || !(factory.getSingleton("dataSource")
                            instanceof DynamicFixtureDatabase));
                    yield false;
                }
                default -> throw invalid();
            };
        }
    }

    static Set<String> validate(Environment env) {
        require(!dynamicEnabled(env));
        validateCommon(env);
        return parse(env.getProperty(PREFIX + "fixture-capture-cohort", ""));
    }

    static boolean dynamicEnabled(Environment env) {
        return switch (env.getProperty(
                "payment.capture.http.demo-admission-enabled", "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw invalid();
        };
    }

    static void validateDynamic(Environment env) {
        require(dynamicEnabled(env));
        validateCommon(env);

        require("true".equals(env.getProperty(
                PREFIX + "scheduler.enabled")));

        require(env.getProperty(
                PREFIX + "fixture-capture-cohort", "").isBlank());

        require(env.getProperty(
                "payment.capture.http.fixture-cohort", "").isBlank());

        String authority = env.getProperty(
                "payment.capture.http.authority-origin", "");

        require(authority.matches(
                "https://(127[.]0[.]0[.]1|localhost):[1-9][0-9]{0,4}/?"));

        require(java.net.URI.create(authority).getPort() <= 65535);
    }

    private static void validateCommon(Environment env) {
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
        require("false".equals(env.getProperty("spring.flyway.enabled")));
        require("never".equals(env.getProperty("spring.sql.init.mode")));
        require(!env.containsProperty(PREFIX + "scheduler.fixture-id"));
        require(!env.containsProperty(PREFIX + "scheduler.database"));
    }

    @Bean
    PaymentEvidenceScheduler paymentEvidenceScheduler(Environment env, ConfigurableListableBeanFactory beans,
            PaymentEvidenceSender sender, DataSource db, JdbcTemplate jdbc, PlatformTransactionManager manager) {
        PaymentDemoAdmissionCapability demo =
                db instanceof DynamicFixtureDatabase dynamic
                        ? dynamic.capability() : null;

        return new PaymentEvidenceScheduler(sender, () -> {
            require(beans.getBeansOfType(DataSource.class).size() == 1);
            require(beans.getBeansOfType(PlatformTransactionManager.class).size() == 1);
            require(beans.getSingleton("dataSource") == db);
            verifyWiring(sender, jdbc, manager, db);

            var proofs = (PaymentEffectRepository) field(sender, "proofs");

            if (db instanceof DynamicFixtureDatabase dynamic) {
                dynamic.verifyTarget(env);
                dynamic.verifyQueue(proofs);
            } else {
                require(db instanceof FixtureDatabase);
                FixtureDatabase fixture = (FixtureDatabase) db;
                fixture.verifyTarget(env);
                fixture.verifyQueue(proofs);
            }
        }, demo);
    }

    // Validate the actual graph, not just the primary pool. Reject routing proxies and dynamic targets.
    static void verifyWiring(PaymentEvidenceSender sender, JdbcTemplate jdbc,
            PlatformTransactionManager manager, DataSource db) {
        require(db instanceof FixtureDatabase
                || db instanceof DynamicFixtureDatabase);
        require(jdbc.getClass() == JdbcTemplate.class
                && jdbc.getDataSource() == db);
        require(manager.getClass() == JdbcTransactionManager.class
                && ((JdbcTransactionManager) manager).getDataSource() == db);
        require(sender.getClass() == PaymentEvidenceSender.class);
        verifyRepository(field(sender, "claims"),
                PaymentEvidenceDeliveryClaims.class, jdbc);
        Object proofs = verifyRepository(field(sender, "proofs"),
                PaymentEffectRepository.class, jdbc);

        Object configuredCohort = field(proofs, "captureDeliveryCohort");

        if (db instanceof FixtureDatabase fixture) {
            require(fixture.cohort.equals(configuredCohort));
        } else {
            require(java.util.Set.of().equals(configuredCohort));
        }
    }

    static void verifyCaptureWiring(
            CanonicalCaptureService capture,
            com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository replay,
            PaymentEvidenceSender sender, JdbcTemplate jdbc) {

        Object target = AopProxyUtils.getSingletonTarget(capture);
        require(target != null
                && target.getClass() == CanonicalCaptureService.class);

        require(field(target, "journal") == replay);

        verifyRepository(replay,
                com.example.orderworkflow.payment.repository.CanonicalCaptureReplayRepository.class,
                jdbc);

        Object effects = field(target, "effects");
        Object proofs = verifyRepository(
                effects, PaymentEffectRepository.class, jdbc);

        require(sender.getClass() == PaymentEvidenceSender.class);
        require(field(sender, "proofs") == effects);
        require(java.util.Set.of().equals(
                field(proofs, "captureDeliveryCohort")));
    }

    private static Object verifyRepository(Object proxy, Class<?> type, JdbcTemplate jdbc) {
        Object target = AopProxyUtils.getSingletonTarget(proxy);
        require(target != null && target.getClass() == type && field(target, "jdbc") == jdbc);
        return target;
    }

    private static Object field(Object target, String name) {
        var field = ReflectionUtils.findField(target.getClass(), name);
        require(field != null);
        ReflectionUtils.makeAccessible(field);
        return ReflectionUtils.getField(field, target);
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

    /** Installed only by the isolated test launcher, never bound from application properties.
     * No mutable pool, alternate credentials, URL parameters or routing delegate. */
    abstract static class PinnedDatabase extends AbstractDataSource {
        private final String url;
        private final String login;
        private final String password;
        private final String identity;

        private PinnedDatabase(int port, String database, String login, String password,
                               String systemId, long databaseOid, long roleOid) {
            require(port > 0 && port <= 65535 && database.matches("gate_payment_[0-9a-f]{32}"));
            require(login.matches("fixture_[a-f0-9]{16}") && !password.isBlank());
            this.url = "jdbc:postgresql://127.0.0.1:" + port + "/" + database;
            this.login = login;
            this.password = password;
            this.identity = String.join("|", systemId, database, Long.toString(databaseOid),
                    login, Long.toString(roleOid));

        }

        @Override
        public Connection getConnection(String user, String secret) throws SQLException {
            throw new SQLException("Alternate credentials disabled");
        }

        @Override
        public Connection getConnection() throws SQLException {
            var properties = new java.util.Properties();
            properties.setProperty("user", login);
            properties.setProperty("password", password);
            properties.setProperty("connectTimeout", "2");
            properties.setProperty("socketTimeout", "5");
            Connection connection = DriverManager.getConnection(url, properties);
            try (var query = connection.createStatement()) {
                query.setQueryTimeout(2);
                try (var row = query.executeQuery("""
                        SELECT concat_ws('|', system_identifier, datname, d.oid, rolname, r.oid)
                        FROM pg_catalog.pg_control_system(), pg_catalog.pg_database d
                        JOIN pg_catalog.pg_roles r ON r.oid=d.datdba
                        WHERE datname=current_database() AND rolname=current_user AND current_user=session_user
                          AND current_schema()='public' AND inet_server_port()=5432
                          AND NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolcanlogin AND rolname<>current_user)
                          AND NOT EXISTS (SELECT FROM aclexplode(coalesce(datacl,acldefault('d',datdba)))
                                          WHERE grantee<>datdba AND privilege_type='CONNECT')
                        """)) {
                    require(row.next() && identity.equals(row.getString(1)));
                }
                return connection;
            } catch (SQLException | RuntimeException failure) {
                connection.close();
                throw failure;
            }
        }

        final void verifyDatabaseTarget(Environment env) {
            require(url.equals(env.getProperty("spring.datasource.url")));
            require(login.equals(env.getProperty("spring.datasource.username")));
        }
    }

    static final class FixtureDatabase extends PinnedDatabase {
        private final Set<String> cohort;

        FixtureDatabase(int port, String database, String login, String password,
                        String systemId, long databaseOid, long roleOid, String rawCohort) {
            super(port, database, login, password, systemId, databaseOid, roleOid);
            this.cohort = parse(rawCohort);
        }

        void verifyTarget(Environment env) {
            verifyDatabaseTarget(env);
            require(validate(env).equals(cohort));
        }

        void verifyQueue(PaymentEffectRepository proofs) {
            try (var connection = getConnection(); var query = connection.createStatement()) {
                query.setQueryTimeout(2);
                try (var rows = query.executeQuery("""
                        SELECT CASE WHEN d.journal_id IS NOT NULL THEN j.response_snapshot->>'orderId'
                                    ELSE b.order_id END,
                               CASE WHEN j.operation='REFUND' THEN rp.attempt_id::text
                                    WHEN d.journal_id IS NOT NULL THEN j.response_snapshot->>'attemptId'
                                    ELSE b.attempt_id::text END,
                               d.closure_original_intent_id, d.closure_resource_version, p.command_id,
                               j.operation, rp.intent_id, rp.resource_version, rp.command_id
                        FROM payment_evidence_delivery d LEFT JOIN operation_journal j
                          ON j.journal_id=d.journal_id AND j.operation IN ('CAPTURE','REFUND')
                        LEFT JOIN payment_journal_proof_history rp
                          ON rp.journal_id=j.journal_id AND rp.operation='REFUND'
                          AND rp.intent_id=j.intent_id AND rp.command_id=j.command_id
                        LEFT JOIN payment_closure_proof_history p ON p.intent_id=d.closure_original_intent_id
                          AND p.resource_version=d.closure_resource_version
                        LEFT JOIN payment_closure_decisions c ON c.original_intent_id=p.intent_id
                          AND c.resource_version=p.resource_version
                        LEFT JOIN payment_closure_bindings b ON b.closure_id=c.closure_id
                          AND b.original_intent_id=p.intent_id AND b.original_command_id=p.command_id
                          AND b.order_id=p.snapshot->>'orderId' AND b.attempt_id=p.attempt_id
                          AND b.attempt_id::text=p.snapshot->>'attemptId'
                          AND p.snapshot->>'status' IN ('NO_EFFECT','EFFECT_FOUND')
                          AND b.original_hash=p.snapshot->>'commandPayloadHash'
                          AND b.closure_hash=p.snapshot->'closure'->>'closureRequestHash'
                        """)) {
                    while (rows.next()) {
                        require(rows.getString(1) != null && cohort.contains(rows.getString(1) + ":" + rows.getString(2)));
                        if ("REFUND".equals(rows.getString(6))) {
                            require(rows.getObject(7, UUID.class) != null
                                    && rows.getBigDecimal(8) != null
                                    && rows.getObject(9, UUID.class) != null);

                            require(proofs.findRefundDeliveryEnvelope(
                                    rows.getObject(7, UUID.class),
                                    rows.getBigDecimal(8).toBigIntegerExact(),
                                    rows.getObject(9, UUID.class)).isPresent());
                        }

                        UUID intent = rows.getObject(3, UUID.class);
                        if (intent != null) {
                            require(proofs.findClosureDeliveryEnvelope(intent, rows.getBigDecimal(4).toBigIntegerExact(),
                                    rows.getObject(5, UUID.class)).isPresent());
                        }
                    }
                }
            } catch (SQLException failure) {
                throw new IllegalStateException("Payment Evidence database verification failed");
            }
        }
    }

    /**
     * Out-of-band demo capability bound to an exact pinned datasource.
     * This checkpoint does not authorize Capture or Evidence delivery.
     */
    record DemoDatabase(
            PinnedDatabase database,
            PaymentDemoAdmissionCapability capability) {

        DemoDatabase {
            require(database != null && capability != null);
        }

        void verifyIdentity(DataSource actual) {
            require(actual == database);
            try (var connection = database.getConnection()) {
                require(connection.isValid(2));
            } catch (SQLException failure) {
                throw invalid();
            }
        }
    }

    /**
     * Separate out-of-band database capability for dynamic Capture.
     * No static cohort and no property-based capability construction.
     */
    static final class DynamicFixtureDatabase extends PinnedDatabase {
        private final PaymentDemoAdmissionCapability capability;

        DynamicFixtureDatabase(int port, String database, String login,
                               String password, String systemId,
                               long databaseOid, long roleOid,
                               UUID sessionId, String principalId,
                               int maxAttempts) {
            super(port, database, login, password,
                    systemId, databaseOid, roleOid);

            this.capability = new PaymentDemoAdmissionCapability(
                    sessionId, principalId, maxAttempts);
        }

        PaymentDemoAdmissionCapability capability() {
            return capability;
        }

        void verifyTarget(Environment env) {
            validateDynamic(env);
            verifyDatabaseTarget(env);
            verifySession();
        }

        void verifyQueue(PaymentEffectRepository proofs) {
            verifySession();

            try (var connection = getConnection();
                 var query = connection.createStatement()) {

                query.setQueryTimeout(2);

                try (var rows = query.executeQuery("""
                        SELECT d.journal_id,
                               d.closure_original_intent_id,
                               d.closure_resource_version,
                               j.operation
                        FROM payment_evidence_delivery d
                        LEFT JOIN operation_journal j
                          ON j.journal_id = d.journal_id
                        ORDER BY d.delivery_id
                        """)) {

                    while (rows.next()) {
                        UUID journalId = rows.getObject(1, UUID.class);

                        require(journalId != null);
                        require(rows.getObject(2) == null);
                        require(rows.getObject(3) == null);
                        require("CAPTURE".equals(rows.getString(4)));

                        require(proofs.hasValidatedDemoCaptureAdmission(
                                journalId,
                                capability.sessionId(),
                                capability.principalId(),
                                capability.maxAttempts()));
                    }
                }
            } catch (SQLException failure) {
                throw invalid();
            }
        }

        void verifySession() {
            try (var connection = getConnection();
                 var query = connection.prepareStatement("""
                         SELECT session_id, principal_id, max_attempts
                         FROM payment_demo_sessions
                         WHERE singleton = TRUE
                         """)) {

                query.setQueryTimeout(2);

                try (var row = query.executeQuery()) {
                    require(row.next());
                    require(capability.sessionId().equals(
                            row.getObject(1, UUID.class)));
                    require(capability.principalId().equals(
                            row.getString(2)));
                    require(capability.maxAttempts() == row.getInt(3));
                    require(!row.next());
                }
            } catch (SQLException failure) {
                throw invalid();
            }
        }
    }

    private static void require(boolean valid) {
        if (!valid) throw invalid();
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Invalid isolated Payment Evidence scheduler configuration");
    }
}
