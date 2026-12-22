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
            } else {
                db = (DataSource) construct(prefix + "service.PaymentEvidenceSchedulerConfiguration$FixtureDatabase",
                        java.net.URI.create(url.substring(5)).getPort(), name, login, password, ids[0], database,
                        role, env.get("PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT"));
            }
            verify(db, pin);
            Flyway.configure().dataSource(db).load().migrate();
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
