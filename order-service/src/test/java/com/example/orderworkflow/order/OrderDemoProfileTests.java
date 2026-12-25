package com.example.orderworkflow.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import org.springframework.security.crypto.password.PasswordEncoder;
import com.example.orderworkflow.order.api.OrderDtos.CreateOrderRequest;
import com.example.orderworkflow.order.api.OrderDtos.ItemRequest;
import com.example.orderworkflow.order.service.OrderService;

@Testcontainers
@ActiveProfiles("demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.health.rabbit.enabled=false")
class OrderDemoProfileTests {
    private static final String OPERATOR_PASSWORD = UUID.randomUUID().toString();
    private static final String DEMO_PASSWORD = UUID.randomUUID().toString();
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("ORDER_DEMO_PRINCIPAL_ID", () -> "DEMO-AUTH-TEST");
        properties.add("ORDER_DEMO_USERNAME", () -> "demo-auth-test");
        properties.add("ORDER_DEMO_PASSWORD", () -> DEMO_PASSWORD);
        properties.add("ORDER_DEMO_OPERATOR_PRINCIPAL_ID", () -> "DEMO-OP");
        properties.add("ORDER_DEMO_OPERATOR_USERNAME", () -> "demo-op");
        properties.add("ORDER_DEMO_OPERATOR_PASSWORD", () -> OPERATOR_PASSWORD);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate http;
    @Autowired OrderService orders;
    @Autowired org.springframework.security.core.userdetails.UserDetailsService users;
    @Autowired PasswordEncoder encoder;
    @Autowired @Qualifier("seedDemoUser") ApplicationRunner seed;

    @Test
    void demoStartsWithFlywaySchemaAndUsableCatalogSeed() {
        assertThat(jdbc.queryForObject("""
                SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank DESC LIMIT 1
                """, String.class)).isEqualTo("014");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM product_catalog WHERE store_id = 'STORE-001'
                """, Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("""
                SELECT active FROM product_catalog WHERE store_id = 'STORE-001' AND sku = 'SKU-INACTIVE'
                """, Boolean.class)).isFalse();

        var created = orders.create(new CreateOrderRequest("STORE-001", List.of(new ItemRequest("SKU-001", 1)),
                        "MOCK_BALANCE", true),
                (com.example.orderworkflow.order.security.OrderPrincipal) users.loadUserByUsername("demo-auth-test"),
                "demo-profile-startup", "demo-profile-test");
        assertThat(created.body().path("status").asText()).isEqualTo("PENDING");
        assertThat(http.getForEntity("/api/v1/orders/" + created.body().path("orderId").asText(),
                String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void restartingDemoCannotRestoreGrantsOrReactivateOperator() throws Exception {
        String query = "SELECT roles::text,status,password_hash FROM users WHERE principal_id='DEMO-OP'";
        var initial = jdbc.queryForMap(query);
        assertThat(initial).containsEntry("roles", "{OPERATOR}").containsEntry("status", "ACTIVE");
        assertThat(encoder.matches(OPERATOR_PASSWORD, (String) initial.get("password_hash"))).isTrue();
        var created = orders.create(new CreateOrderRequest("STORE-001", List.of(new ItemRequest("SKU-001", 1)),
                        "MOCK_BALANCE", true),
                (com.example.orderworkflow.order.security.OrderPrincipal) users.loadUserByUsername("demo-auth-test"),
                "operator-restart", "operator-restart");
        String order = created.body().path("orderId").asText();
        POSTGRES.copyFileToContainer(org.testcontainers.utility.MountableFile.forHostPath(
                "../infra/postgres/operator-access.sql"), "/tmp/operator-access.sql");
        jdbc.execute("CREATE ROLE order_access_admin NOLOGIN");
        jdbc.execute("CREATE ROLE test_admin LOGIN IN ROLE order_access_admin");
        jdbc.execute("CREATE ROLE test_unassigned LOGIN");
        jdbc.execute("GRANT SELECT,UPDATE(roles,status,updated_at) ON users TO order_access_admin");
        jdbc.execute("GRANT SELECT(order_id),UPDATE(order_id) ON orders TO order_access_admin");
        assertThat(administer("test_unassigned", "grant", order)).isNotZero();
        assertThat(administer("test_admin", "grant", "*")).isNotZero();
        assertThat(administer("test_admin", "grant", "ORD-absent")).isNotZero();
        assertThat(jdbc.queryForMap(query)).isEqualTo(initial);
        assertThat(administer("test_admin", "grant", order)).isZero();
        assertThat(administer("test_admin", "grant", order)).isZero();
        assertThat(jdbc.queryForMap(query)).containsEntry("roles", "{OPERATOR,ORDER_READ:" + order + "}");
        assertThat(administer("test_admin", "revoke", order)).isZero();
        seed.run(null);
        assertThat(jdbc.queryForMap(query)).isEqualTo(initial);
        assertThat(administer("test_admin", "disable", "")).isZero();
        assertThat(administer("test_admin", "grant", order)).isNotZero();
        seed.run(null);
        assertThat(jdbc.queryForMap(query)).containsEntry("status", "DISABLED").containsEntry("roles", "{OPERATOR}");
    }

    private int administer(String actor, String action, String order) throws Exception {
        var result = POSTGRES.execInContainer("psql", "-X", "-U", POSTGRES.getUsername(), "-d",
                POSTGRES.getDatabaseName(), "-v", "action=" + action, "-v", "principal=DEMO-OP",
                "-v", "order_id=" + order, "-v", "correlation=TEST-48", "-c",
                "SET SESSION AUTHORIZATION " + actor, "-f", "/tmp/operator-access.sql");
        if (result.getExitCode() == 0) assertThat(result.getStdout()).contains("outcome=committed");
        else if ("test_admin".equals(actor) && "grant".equals(action) && order.startsWith("ORD-")
                && !"ORD-absent".equals(order)) {
            assertThat(result.getStderr()).contains("Invalid operator account");
        }
        return result.getExitCode();
    }

    @Test
    void demoSeedStoresAHashAndNeverOverwritesAnExistingPrincipal() throws Exception {
        var account = jdbc.queryForMap("SELECT username,password_hash,status FROM users WHERE principal_id='DEMO-AUTH-TEST'");
        assertThat(account).containsEntry("username", "demo-auth-test").containsEntry("status", "ACTIVE");
        assertThat(encoder.matches(DEMO_PASSWORD, (String) account.get("password_hash"))).isTrue();
        seed.run(null);
        assertThat(jdbc.queryForMap("SELECT username,password_hash,status FROM users WHERE principal_id='DEMO-AUTH-TEST'"))
                .isEqualTo(account);

        // Simulate an existing legacy principal with this ID on an upgraded database.
        jdbc.update("""
                UPDATE users SET status='LEGACY_PENDING',username=NULL,password_hash=NULL,roles=ARRAY[]::text[]
                WHERE principal_id='DEMO-AUTH-TEST'
                """);
        try {
            seed.run(null);
            assertThat(jdbc.queryForMap("SELECT username,password_hash,status FROM users WHERE principal_id='DEMO-AUTH-TEST'"))
                    .containsEntry("username", null).containsEntry("password_hash", null)
                    .containsEntry("status", "LEGACY_PENDING");
        } finally {
            jdbc.update("""
                    UPDATE users SET status='ACTIVE',username=?,password_hash=?,roles=ARRAY['CUSTOMER']
                    WHERE principal_id='DEMO-AUTH-TEST'
                    """, account.get("username"), account.get("password_hash"));
        }
    }
}
