package com.example.orderworkflow.notification;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.postgresql.PGConnection;

import static com.example.orderworkflow.notification.QuarantineProbeFixture.*;

/** Executed in the disposable cluster only. No broker, Spring context, ACK or external store. */
final class AdmissionChecks {
    interface Operation { void run() throws SQLException; }

    static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    static void reject(String code, Operation action) throws SQLException {
        try {
            action.run();
            throw new AssertionError("expected rejection " + code);
        } catch (SQLException e) {
            if (!code.equals(e.getSQLState())) throw e;
        }
    }

    static String scalar(Connection c, String sql) throws SQLException {
        try (var s = c.createStatement(); var rows = s.executeQuery(sql)) {
            check(rows.next());
            return rows.getString(1);
        }
    }

    static Connection login(String role, String password) throws SQLException {
        Connection c = DriverManager.getConnection(Migration.URL, role, password);
        check(scalar(c, "select current_user || '/' || session_user").equals(role + "/" + role));
        return c;
    }

    static void privileges(Connection c) throws SQLException {
        try (var s = c.createStatement()) {
            for (String sql : List.of("CREATE ROLE unapproved", "SET ROLE notification_fence_reader",
                    "SET ROLE notification_ref_finalizer",
                    "ALTER FUNCTION notification.has_fence(uuid) OWNER TO CURRENT_USER"))
                reject("42501", () -> s.execute(sql));
        }
    }

    static QuarantineProbeFixture sample(String raw) {
        return create(raw, EVENT, 2, Map.of());
    }

    static void call(Connection c, Object[] args, String locator) throws SQLException {
        String sql = locator == null ? "admit(?,?,?,?,?,?,?::jsonb,?)"
                : "finalize_ref(?,?,?,?,?,?,?::jsonb,?,?,now(),now()+interval '1 day')";
        try (var s = c.prepareStatement("SELECT notification." + sql)) {
            for (int i = 0; i < args.length; i++) s.setObject(i+1, args[i]);
            if (locator != null) s.setString(9, locator);
            s.execute();
        }
    }

    static void reserve(Connection c, QuarantineProbeFixture q) throws SQLException {
        call(c, q.arguments(), null);
    }

    static void inline(Connection c, QuarantineProbeFixture q) throws SQLException {
        q.insert(c, null, q.stable());
    }

    static void bypass(Connection c, QuarantineProbeFixture owner) throws SQLException {
        var other = sample("different");
        c.createStatement().execute("SET fixture.finalize='true'");
        for (var q : List.of(owner,other)) {
            reject("P0001", () -> q.insert(c, owner.evidence().locator(), q.metadata()));
            reject("P0001", () -> q.insert(c, "other/namespace", q.stable()));
        }
    }

    static void race(Connection holder, Connection waiter, boolean rFirst) throws Exception {
        var q = sample("race-" + rFirst);
        holder.setAutoCommit(false);
        if (rFirst) {
            reserve(holder, q);
            bypass(waiter,q);
        } else inline(holder,q);
        int blocked = waiter.unwrap(PGConnection.class).getBackendPID();
        var task = new FutureTask<Void>(() -> {
            reject("P0001", () -> {
                if (rFirst) inline(waiter,q);
                else reserve(waiter,q);
            });
            return null;
        });
        new Thread(task).start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!scalar(holder, "SELECT pg_backend_pid()=ANY(pg_blocking_pids("+blocked+"))").equals("t")) {
            if (task.isDone()) task.get();
            check(System.nanoTime() < deadline);
        }
        holder.commit();
        holder.setAutoCommit(true);
        task.get(10, TimeUnit.SECONDS);
        if (rFirst) {
            bypass(waiter,q);
            reject("P0001", () -> reserve(waiter,sample("race-true")));
            reject("P0001", () -> inline(waiter,q));
        }
        System.out.println("pg_blocking_pids verified R-first=" + rFirst + " id=" + q.evidence().id());
    }

    static void finalizeChecks(Connection c, Connection observer) throws Exception {
        String body = "{\"eventId\":\"" + EVENT + "\"}";
        var q = sample(body);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        var dir = Files.createTempDirectory("isolated-store");
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        var object = new OversizedQuarantineFixture("test-key", key);
        String locator = q.evidence().locator();
        c.setAutoCommit(false);
        reserve(c,q);
        reject("P0001", () -> call(c,q.arguments(),locator));
        c.rollback();
        var owner = sample(body);
        reserve(c,owner);
        c.commit();
        c.setAutoCommit(true);
        // Publish exactly once on confirmed R. All I/O occurs outside DB transactions.
        object.publish(dir,owner.evidence(),bytes);
        object.verify(dir,owner.evidence(),bytes);
        for (int i = 0; i < 8; i++) {
            Object[] a = owner.arguments();
            a[i] = switch (i) {
                case 0,1 -> "0".repeat(64);
                case 2 -> 42L;
                case 3 -> EVENT.toLowerCase(Locale.ROOT);
                case 4 -> 1;
                case 5 -> "other";
                case 6 -> "{}";
                default -> q.attempt();
            };
            reject("P0001", () -> call(c,a,locator));
        }
        reject("P0001", () -> call(c,owner.arguments(),"other"));
        // Simulated lost response, server aborted. Probe in another session cannot prove rollback.
        c.setAutoCommit(false);
        call(c,owner.arguments(),locator);
        c.rollback();
        check(probe(observer,owner.arguments()) == 0);
        check(scalar(observer,"select notification.has_fence('"+owner.evidence().id()+"')").equals("t"));
        // Only this test knows rollback was certain and the same live owner still holds the object.
        object.verify(dir,owner.evidence(),bytes);
        call(c,owner.arguments(),locator);
        c.commit();
        c.setAutoCommit(true);
        check(probe(observer,owner.arguments()) == 1);
        object.verify(dir,owner.evidence(),bytes);
        reject("P0001", () -> reserve(c,q));
        reject("P0001", () -> call(c,q.arguments(),locator));
        reject("P0001", () -> inline(c,q));
        System.out.println("F rollback/commit, probe 0/1 and read-back verified");
    }

    public static void main(String[] args) throws Exception {
        String secret = new BufferedReader(new InputStreamReader(System.in)).readLine();
        if (args[0].equals("migrator")) {
            try (var m = login("notification_migrator",secret)) { privileges(m); }
            return;
        }
        try (var a = login("notification_app",secret); var b = login("notification_app",secret);
             var s = a.createStatement()) {
            if (args[0].equals("failure")) {
                var q = sample("forced-failure");
                reserve(a,q);
                reject("23514", () -> call(a,q.arguments(),q.evidence().locator()));
                check(probe(b,q.arguments()) == 0);
                return;
            }
            privileges(a);
            for (String sql : List.of("SELECT * FROM notification.quarantine_admission",
                    "DELETE FROM notification.quarantine_admission",
                    "INSERT INTO notification.quarantine_admission DEFAULT VALUES",
                    "UPDATE notification.quarantine_admission SET state='COMMITTED'",
                    "TRUNCATE notification.quarantine_admission",
                    "ALTER TABLE notification.notification_quarantine DISABLE TRIGGER quarantine_guard",
                    "SELECT notification.guard_quarantine()"))
                reject("42501", () -> s.execute(sql));
            var clean = sample("clean");
            check(scalar(b,"select notification.has_fence('"+clean.evidence().id()+"')").equals("f"));
            inline(a,clean);
            bypass(a,clean);
            race(a,b,true);
            race(a,b,false);
            var unknown = sample("unknown");
            a.setAutoCommit(false);
            reserve(a,unknown);
            reject("55P03", () -> inline(b,unknown));
            a.commit();
            a.setAutoCommit(true);
            reject("P0001", () -> reserve(b,unknown));
            check(probe(b,unknown.arguments()) == 0);
            for (int level : List.of(Connection.TRANSACTION_REPEATABLE_READ,Connection.TRANSACTION_SERIALIZABLE)) {
                b.setTransactionIsolation(level);
                reject("P0001", () -> reserve(b,sample("isolation")));
                reject("P0001", () -> inline(b,sample("isolation")));
                reject("P0001", () -> call(b,unknown.arguments(),unknown.evidence().locator()));
            }
            b.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            var candidate = sample("other-attempt");
            Object[] reused = candidate.arguments();
            reused[7] = unknown.attempt();
            reject("P0001", () -> call(b,reused,null));
            var bad = sample("invalid");
            bad.stable().put("body_event_status","LIMIT_UNVERIFIED");
            reject("P0001", () -> reserve(b,bad));
            var collision = unknown.arguments();
            collision[0] = unknown.evidence().w().substring(0,32)+"0".repeat(32);
            reject("P0001", () -> call(b,collision,null));
            finalizeChecks(a,b);
        }
    }
}
