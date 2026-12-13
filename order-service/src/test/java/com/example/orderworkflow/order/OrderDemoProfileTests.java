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
                """, String.class)).isEqualTo("012");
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
