package com.example.orderworkflow.order;

import com.zaxxer.hikari.HikariDataSource;
import java.io.DataInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;

/** Test-only bootstrap. Each service has its own disposable cluster and sole login. */
final class AutonomousForwardFixture {
    static void verify(DataSource db, String pin) {
        var actual = new JdbcTemplate(db).queryForObject("""
                SELECT concat_ws('|',system_identifier,d.oid,r.oid) FROM pg_control_system(),pg_database d
                JOIN pg_roles r ON d.datdba=r.oid WHERE datname=current_database() AND rolname=current_user
                AND session_user=current_user AND NOT rolsuper AND NOT EXISTS
                (SELECT FROM pg_roles WHERE rolcanlogin AND rolname<>current_user)
                """, String.class);
        if (!pin.equals(actual)) throw new IllegalStateException("Unexpected fixture database");
    }

    // Owner types live exclusively in their respective Boot JARs.
    private static Object construct(String type, Object... args) throws Exception {
        var constructor = Class.forName(type).getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        return constructor.newInstance(args);
    }

    private static void bootstrapInteractivePayment(
            DataSource db,
            InteractivePaymentSession session,
            String mode) throws Exception {

        var jdbc = new JdbcTemplate(db);

        var transactions =
                new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(db));

        if ("RESUME".equals(mode)) {
            transactions.setReadOnly(true);
        } else if (!"NEW".equals(mode)) {
            throw new IllegalArgumentException("Unknown Payment lifecycle");
        }

        var repository = Class.forName(
                "com.example.orderworkflow.payment.repository.PaymentWriteModeRepository");

        var writer = repository.getConstructor(JdbcTemplate.class)
                .newInstance(jdbc);

        var cutover = repository.getMethod("cutOverToCanonical");

        transactions.executeWithoutResult(status -> {
            if ("NEW".equals(mode)) {
                if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT NOT EXISTS (SELECT FROM payment_demo_sessions)
                           AND NOT EXISTS (SELECT FROM payment_demo_capture_admissions)
                           AND NOT EXISTS (SELECT FROM mock_accounts)
                           AND NOT EXISTS (SELECT FROM payment_ledger)
                           AND NOT EXISTS (SELECT FROM payment_attempts)
                           AND NOT EXISTS (SELECT FROM payment_obligations)
                           AND NOT EXISTS (SELECT FROM operation_journal)
                        """, Boolean.class))) {
                    throw new IllegalStateException(
                            "Interactive Payment requires a fresh database");
                }

                try {
                    cutover.invoke(writer);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(
                            "Payment canonical cutover failed", e);
                }

                int sessions = jdbc.update("""
                        INSERT INTO payment_demo_sessions(
                            session_id, principal_id, max_attempts)
                        VALUES (?, ?, ?)
                        """, session.sessionId(),
                        session.principalId(), session.maxAttempts());

                int accounts = jdbc.update("""
                        INSERT INTO mock_accounts(
                            account_id, principal_id, currency, balance, version)
                        VALUES ('ACCT-1', ?, 'VND', 1000.00, 0)
                        """, session.principalId());

                if (sessions != 1 || accounts != 1) {
                    throw new IllegalStateException(
                            "Interactive Payment bootstrap failed");
                }
            }

            if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT
                        (SELECT count(*) FROM payment_demo_sessions) = 1
                        AND (SELECT count(*) FROM mock_accounts) = 1
                        AND EXISTS (
                            SELECT 1 FROM payment_demo_sessions
                            WHERE session_id = ?
                              AND principal_id = ?
                              AND max_attempts = ?
                        )
                        AND EXISTS (
                            SELECT 1 FROM mock_accounts
                            WHERE account_id = 'ACCT-1'
                              AND principal_id = ?
                              AND currency = 'VND'
                        )
                        AND EXISTS (
                            SELECT 1 FROM payment_write_mode
                            WHERE singleton AND mode = 'CANONICAL'
                        )
                    """, Boolean.class,
                    session.sessionId(), session.principalId(),
                    session.maxAttempts(), session.principalId()))) {
                throw new IllegalStateException(
                        "Interactive Payment identity mismatch");
            }
        });
    }

    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        String service = env.get("FIXTURE_SERVICE");
        boolean inventory = service.equals("inventory");
        String prefix = "com.example.orderworkflow." + service + ".";
        var input = new DataInputStream(System.in);
        String pin = input.readUTF();
        var ids = pin.split("[|]");
        long database = Long.parseLong(ids[1]);
        long role = Long.parseLong(ids[2]);
        String name = env.get("FIXTURE_DATABASE");
        String url = env.get("SPRING_DATASOURCE_URL");
        String login = env.get("SPRING_DATASOURCE_USERNAME");
        String password = env.get("SPRING_DATASOURCE_PASSWORD");
        var app = new SpringApplication(Class.forName(prefix +
                (inventory ? "InventoryServiceApplication" : "PaymentServiceApplication")));
        try (var pool = new HikariDataSource()) {
            DataSource db;
            InteractivePaymentSession demo = null;
            boolean dynamic = env.containsKey("ROW_DEMO_PAYMENT_SESSION")
                    || env.containsKey("PAYMENT_CAPTURE_HTTP_DEMO_ADMISSION_ENABLED");

            if (dynamic) {
                if (!"payment".equals(service)) {
                    throw new IllegalStateException("Unexpected dynamic fixture service");
                }
                demo = InteractivePaymentSession.read(env);
            }

            if (inventory) {
                pool.setJdbcUrl(url);
                pool.setUsername(login);
                pool.setPassword(password);
                String config = prefix + "service.InventoryEvidenceSchedulingConfiguration$";
                Object identity = construct(config + "Identity", ids[0], database, role, name, login);
                var trust = KeyStore.getInstance("PKCS12");
                try (var stream = Files.newInputStream(Path.of(System.getProperty("javax.net.ssl.trustStore")))) {
                    trust.load(stream, env.get("SERVER_SSL_KEYSTOREPASSWORD").toCharArray());
                }
                Object admission = construct(config + "Admission", pool, url, identity,
                        env.get("INVENTORY_EVIDENCE_DELIVERY_ORDER_ORIGIN"), "evidence",
                        env.get("ORDER_INTERNAL_INVENTORY_TOKEN"), trust.getCertificate("forward-fixture"));
                var check = admission.getClass().getDeclaredMethod("verifyDatabase", DataSource.class);
                check.setAccessible(true);
                check.invoke(admission, pool);
                app.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("fixtureAdmission", admission));
                db = pool;
            } else if (demo != null) {
                db = (DataSource) construct(
                        prefix + "service.PaymentEvidenceSchedulerConfiguration$DynamicFixtureDatabase",
                        java.net.URI.create(url.substring(5)).getPort(),
                        name, login, password, ids[0], database, role,
                        demo.sessionId(), demo.principalId(), demo.maxAttempts());
            } else {
                db = (DataSource) construct(prefix + "service.PaymentEvidenceSchedulerConfiguration$FixtureDatabase",
                        java.net.URI.create(url.substring(5)).getPort(), name, login, password, ids[0], database,
                        role, env.get("PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT"));
            }
            verify(db, pin);
            Flyway.configure().dataSource(db).load().migrate();

            if (demo != null) {
                bootstrapInteractivePayment(
                        db, demo, env.get("ROW_DEMO_PAYMENT_MODE"));
            }
            app.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("dataSource", db));
            try (var context = app.run()) {
                if (context.getBean(JdbcTemplate.class).getDataSource() != db) throw new IllegalStateException();
                verify(db, pin);
                Files.createFile(Path.of("datasource-verified"));
                input.read();
            }
        }
    }
}
