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
                    validate(context.getEnvironment());
                    // Require an out-of-band capability before Flyway or any application bean starts.
                    var factory = context.getBeanFactory();
                    require(factory != null && factory.getSingleton("dataSource") instanceof FixtureDatabase);
                    yield true;
                }
                case "false" -> false;
                default -> throw invalid();
            };
        }
    }

    static Set<String> validate(Environment env) {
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
        return parse(env.getProperty(PREFIX + "fixture-capture-cohort", ""));
    }

    @Bean
    PaymentEvidenceScheduler paymentEvidenceScheduler(Environment env, ConfigurableListableBeanFactory beans,
            PaymentEvidenceSender sender, DataSource db, JdbcTemplate jdbc, PlatformTransactionManager manager) {
        return new PaymentEvidenceScheduler(sender, () -> {
            require(beans.getBeansOfType(DataSource.class).size() == 1 && db instanceof FixtureDatabase);
            require(beans.getBeansOfType(PlatformTransactionManager.class).size() == 1);
            require(beans.getSingleton("dataSource") == db);
            verifyWiring(sender, jdbc, manager, db);
            FixtureDatabase fixture = (FixtureDatabase) db;
            fixture.verifyTarget(env);
            fixture.verifyQueue();
        });
    }

    // Validate the actual graph, not just the primary pool. Reject routing proxies and dynamic targets.
    static void verifyWiring(PaymentEvidenceSender sender, JdbcTemplate jdbc,
            PlatformTransactionManager manager, DataSource db) {
        require(db instanceof FixtureDatabase && jdbc.getClass() == JdbcTemplate.class && jdbc.getDataSource() == db);
        require(manager.getClass() == JdbcTransactionManager.class && ((JdbcTransactionManager) manager).getDataSource() == db);
        require(sender.getClass() == PaymentEvidenceSender.class);
        verifyRepository(field(sender, "claims"), PaymentEvidenceDeliveryClaims.class, jdbc);
        Object proofs = verifyRepository(field(sender, "proofs"), PaymentEffectRepository.class, jdbc);
        require(((FixtureDatabase) db).cohort.equals(field(proofs, "captureDeliveryCohort")));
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
    static final class FixtureDatabase extends AbstractDataSource {
        private final String url;
        private final String login;
        private final String password;
        private final String identity;
        private final Set<String> cohort;

        FixtureDatabase(int port, String database, String login, String password,
                        String systemId, long databaseOid, long roleOid, String rawCohort) {
            require(port > 0 && port <= 65535 && database.matches("gate_payment_[0-9a-f]{32}"));
            require(login.matches("fixture_[a-f0-9]{16}") && !password.isBlank());
            this.url = "jdbc:postgresql://127.0.0.1:" + port + "/" + database;
            this.login = login;
            this.password = password;
            this.identity = String.join("|", systemId, database, Long.toString(databaseOid),
                    login, Long.toString(roleOid));
            this.cohort = parse(rawCohort);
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

        void verifyTarget(Environment env) {
            require(url.equals(env.getProperty("spring.datasource.url")));
            require(login.equals(env.getProperty("spring.datasource.username")));
            require(validate(env).equals(cohort));
        }

        void verifyQueue() {
            try (var connection = getConnection(); var query = connection.createStatement()) {
                query.setQueryTimeout(2);
                try (var rows = query.executeQuery("""
                        SELECT j.response_snapshot->>'orderId', j.response_snapshot->>'attemptId'
                        FROM payment_evidence_delivery d LEFT JOIN operation_journal j
                          ON j.journal_id=d.journal_id AND j.operation='CAPTURE'
                        """)) {
                    while (rows.next()) {
                        require(rows.getString(1) != null && cohort.contains(rows.getString(1) + ":" + rows.getString(2)));
                    }
                }
            } catch (SQLException failure) {
                throw new IllegalStateException("Payment Evidence database verification failed");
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
