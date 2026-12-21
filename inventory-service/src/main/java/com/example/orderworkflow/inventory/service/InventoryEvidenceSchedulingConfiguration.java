package com.example.orderworkflow.inventory.service;

import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.sql.SQLException;
import java.time.Duration;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.cert.Certificate;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import javax.sql.DataSource;

@Configuration(proxyBeanMethods = false)
@Conditional(InventoryEvidenceSchedulingConfiguration.Enabled.class)
class InventoryEvidenceSchedulingConfiguration {
    static final String PREFIX = "inventory.evidence-delivery.";
    static final String PHASE_TIMEOUT = "spring.lifecycle.timeout-per-shutdown-phase";
    static final String PROFILE = "inventory-evidence-autonomous-it";

    static final class Enabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return enabled(context.getEnvironment());
        }
    }

    static boolean enabled(Environment environment) {
        boolean autonomous = flag(environment, "autonomous-enabled");
        boolean sender = flag(environment, "fixture-sender-enabled");
        boolean enqueue = flag(environment, "fixture-enqueue-enabled");
        if (autonomous && (!sender || !enqueue || !environment.acceptsProfiles(Profiles.of(PROFILE))
                || !"false".equals(environment.getProperty("spring.flyway.enabled"))
                || !"never".equals(environment.getProperty("spring.sql.init.mode"))
                || environment.containsProperty("spring.flyway.url")
                || environment.containsProperty("spring.flyway.user")
                || environment.containsProperty("spring.flyway.password"))) {
            throw denied();
        }
        if (autonomous) {
            var configuredTimeout = Binder.get(environment).bind(PHASE_TIMEOUT, Duration.class);
            var timeout = configuredTimeout.orElseGet(() -> new LifecycleProperties().getTimeoutPerShutdownPhase());
            if ((environment.containsProperty(PHASE_TIMEOUT) && !configuredTimeout.isBound())
                    || timeout.compareTo(Duration.ofSeconds(InventoryEvidenceDeliveryWorker.SHUTDOWN_SECONDS)) < 0) {
                throw new IllegalStateException(PHASE_TIMEOUT + " must be at least 7s for Inventory Evidence");
            }
        }
        return autonomous;
    }

    private static boolean flag(Environment environment, String name) {
        return switch (environment.getProperty(PREFIX + name, "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalStateException("Invalid Inventory Evidence flag: " + name);
        };
    }

    @Bean
    InventoryEvidenceDeliveryWorker inventoryEvidenceDeliveryWorker(
            ObjectProvider<Admission> admissions, InventoryEvidenceSender sender,
            ConfigurableListableBeanFactory beans, DataSource pool, JdbcTemplate jdbc,
            DataSourceTransactionManager manager, Environment environment, SslBundles ssl) {
        var admission = admissions.getIfUnique();
        if (admission == null) throw denied();
        var verify = (Runnable) () -> {
            if (beans.getBeanNamesForType(DataSource.class).length != 1
                    || jdbc.getDataSource() != pool || manager.getDataSource() != pool) throw denied();
            admission.verify(environment, pool, ssl);
        };
        return new InventoryEvidenceDeliveryWorker(verify, sender::runOnce);
    }

    record Identity(String cluster, long databaseOid, long roleOid, String database, String login) {}

    /** Only test harness configuration supplies this bean, from its bootstrap manifest. */
    record Admission(HikariDataSource pool, String jdbcUrl, Identity identity, String httpsOrigin,
            String bundle, String credential, Certificate certificate) {
        @Override
        public String toString() {
            return "Inventory Evidence fixture admission";
        }

        void verify(Environment environment, DataSource candidate, SslBundles ssl) {
            if (!enabled(environment) || candidate != pool
                    || environment.containsProperty("spring.datasource.jndi-name")
                    || !Objects.equals(httpsOrigin, environment.getProperty(PREFIX + "order-origin"))
                    || bundle == null || bundle.isBlank()
                    || !Objects.equals(bundle, environment.getProperty(PREFIX + "ssl-bundle"))
                    || credential == null || !credential.matches("[A-Za-z0-9_-]{43,128}")
                    || !Objects.equals(credential, environment.getProperty("ORDER_INTERNAL_INVENTORY_TOKEN"))) {
                throw denied();
            }
            var origin = URI.create(httpsOrigin);
            if (!"https".equals(origin.getScheme())
                    || !("127.0.0.1".equals(origin.getHost()) || "[::1]".equals(origin.getHost()))
                    || origin.getPort() < 1 || origin.getRawUserInfo() != null
                    || origin.getRawQuery() != null || origin.getRawFragment() != null
                    || !origin.getRawPath().matches("/?")) throw denied();
            try {
                KeyStore trust = ssl.getBundle(bundle).getStores().getTrustStore();
                if (trust == null || trust.size() != 1 || certificate == null
                        || !certificate.equals(trust.getCertificate(trust.aliases().nextElement()))) throw denied();
            } catch (KeyStoreException invalidTrust) {
                throw denied();
            }
            verifyDatabase(candidate);
        }

        void verifyDatabase(DataSource candidate) {
            if (candidate != pool || !Objects.equals(jdbcUrl, pool.getJdbcUrl())
                    || pool.getDataSource() != null || pool.getDataSourceClassName() != null
                    || !pool.getDataSourceProperties().isEmpty()
                    || !jdbcUrl.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/"
                            + Pattern.quote(identity.database()) + "\\?connectTimeout=2&socketTimeout=2")
                    || !identity.login().equals(pool.getUsername())) throw denied();

            try (var connection = pool.getConnection(); var statement = connection.createStatement()) {
                if (!jdbcUrl.equals(connection.getMetaData().getURL())) throw denied();
                statement.setQueryTimeout(2);
                try (var result = statement.executeQuery("""
                        SELECT system_identifier::text, d.oid::bigint, r.oid::bigint, current_database(),
                               current_user, session_user, d.datdba = r.oid, current_setting('server_version_num')::int,
                               r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls,
                               EXISTS (SELECT FROM aclexplode(coalesce(d.datacl, acldefault('d', d.datdba)))
                                       WHERE grantee = 0 AND privilege_type = 'CONNECT')
                        FROM pg_catalog.pg_control_system(), pg_catalog.pg_database d, pg_catalog.pg_roles r
                        WHERE d.datname = current_database() AND r.rolname = current_user
                        """)) {
                    if (!result.next() || !identity.equals(new Identity(result.getString(1), result.getLong(2),
                            result.getLong(3), result.getString(4), result.getString(5)))
                            || !identity.login().equals(result.getString(6)) || !result.getBoolean(7)
                            || result.getInt(8) / 10000 != 16 || result.getBoolean(9) || result.getBoolean(10)) {
                        throw denied();
                    }
                }
            } catch (SQLException failed) {
                throw denied();
            }
        }
    }

    private static IllegalStateException denied() {
        return new IllegalStateException("Inventory Evidence isolated admission rejected");
    }
}
