package com.example.orderworkflow.order;

import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/** A disposable PostgreSQL schema, usable with Docker or an explicitly supplied local test server. */
public final class SchedulerTestDatabase implements AutoCloseable {
    private final PostgreSQLContainer<?> container;
    private final String schema = "scheduler_" + UUID.randomUUID().toString().replace("-", "");
    private final DriverManagerDataSource server;
    private final DriverManagerDataSource migrated;

    public SchedulerTestDatabase() {
        String external = System.getProperty("scheduler.test.pg-url");
        if (external == null) {
            container = new PostgreSQLContainer<>("postgres:16-alpine");
            container.start();
            server = new DriverManagerDataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword());
        } else {
            if (!external.startsWith("jdbc:postgresql://127.0.0.1:")) {
                throw new IllegalArgumentException("Scheduler test database must be disposable loopback PostgreSQL");
            }
            container = null;
            server = new DriverManagerDataSource(external, System.getProperty("scheduler.test.pg-user"),
                    System.getProperty("scheduler.test.pg-password", ""));
        }
        try {
            String version = new JdbcTemplate(server).queryForObject("SHOW server_version_num", String.class);
            if (version == null || !version.startsWith("16")) {
                throw new IllegalStateException("Scheduler tests require PostgreSQL 16");
            }
            Flyway.configure().dataSource(server).schemas(schema).defaultSchema(schema).load().migrate();
            var url = server.getUrl();
            migrated = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                    server.getUsername(), server.getPassword());
        } catch (RuntimeException failure) {
            close();
            throw failure;
        }
    }

    public DriverManagerDataSource dataSource() {
        return migrated;
    }

    @Override
    public void close() {
        try {
            new JdbcTemplate(server).execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        } finally {
            if (container != null) container.stop();
        }
    }
}
