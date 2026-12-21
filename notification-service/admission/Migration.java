package com.example.orderworkflow.notification;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import org.flywaydb.core.Flyway;

final class Migration {
    static final String URL = "jdbc:postgresql://127.0.0.1/notification_db?connectTimeout=5&socketTimeout=20"
            + "&options=-c%20statement_timeout%3D15000%20-c%20lock_timeout%3D6000";

    public static void main(String[] args) throws Exception {
        var password = new BufferedReader(new InputStreamReader(System.in)).readLine();
        var config = Flyway.configure().dataSource(URL, "notification_migrator", password)
                .cleanDisabled(true).defaultSchema("notification");
        switch (args[0]) {
            case "004", "005" -> config.target(args[0]);
            case "006", "validate" -> config.locations("classpath:db/migration", "filesystem:/suite/opt-in");
            default -> throw new IllegalArgumentException();
        }
        var flyway = config.load();
        if (!args[0].equals("validate")) flyway.migrate();
        flyway.validate();
        if (args[0].equals("validate")) {
            try (var c = java.sql.DriverManager.getConnection(URL, "notification_migrator", password);
                 var s = c.createStatement()) {
                s.execute(java.nio.file.Files.readString(java.nio.file.Path.of("/suite/opt-in/V006__assert_admission.sql")));
            }
        }
        if (!flyway.info().current().getVersion().getVersion().equals(
                args[0].equals("validate") ? "006" : args[0])) throw new IllegalStateException("history");
    }
}
