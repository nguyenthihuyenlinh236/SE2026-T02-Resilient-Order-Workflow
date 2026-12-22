"""Run from repository root after test-compile. Stage only test inputs, never a host DB."""
from contextlib import contextmanager
import os
import shutil
import subprocess
import tempfile
from cluster import ROOT, Path, isolated

MODULE = ROOT/"notification-service"
SQL = MODULE/"admission"


@contextmanager
def fixture():
    require(os.getuid() not in (0, 999), "use an unprivileged host uid distinct from postgres")
    pinned = verified()
    with tempfile.TemporaryDirectory() as tmp:
        stage = Path(tmp)
        home = Path(os.environ["JAVA_HOME"]).resolve()
        subprocess.run(["mvn", "-B", "-pl", "notification-service", "test-compile",
                        "dependency:build-classpath", "-Dmdep.outputFile="+str(stage/"cp")],
                       cwd=ROOT, check=True, stdout=subprocess.DEVNULL)
        for jar in (stage/"cp").read_text().strip().split(os.pathsep):
            shutil.copy(jar, stage)
        for name in ("classes", "test-classes"):
            shutil.copytree(MODULE/"target"/name, stage/name)
        (stage/"opt-in").mkdir()
        (stage/"opt-in"/"V006__assert_admission.sql").write_text(pinned["V006__assert_admission.sql"])
        migrations = stage/"classes/db/migration"
        require({f.name: f.read_bytes() for f in migrations.iterdir()} ==
                {k: v.encode() for k,v in pinned.items() if k.startswith("V00") and not k.startswith("V006")},
                "unexpected migration in compiled resources")
        cp = "classes:test-classes:.:*"
        subprocess.run([home/"bin/javac", "-proc:none", "-cp", cp, "-d", ".", *SQL.glob("*.java")],
                       check=True, cwd=stage)
        with isolated(("-v", f"{stage}:/suite:ro", "-v", f"{home}:/jdk:ro")) as c:
            def run(name, secret, *args):
                return c.execute("/jdk/bin/java", "-cp", "/suite/classes:/suite/test-classes:/suite:/suite/*",
                                 "com.example.orderworkflow.notification."+name, *args,
                                 user=str(os.getuid()), data=secret+"\n")
            yield c, run

# Independent H04 trust anchor. No caller-supplied SQL or override.
MANIFEST = "393664c7954e57b6a8f51d5a4e912db385f9e99245d19afe086b104663d07857"


def verified(read=Path.read_bytes):
    from hashlib import sha256
    manifest = read(SQL/"SHA256SUMS")
    if sha256(manifest).hexdigest() != MANIFEST:
        raise RuntimeError("manifest mismatch")
    result = {}
    for line in manifest.decode().splitlines():
        digest, name = line.split("  ")
        content = read(ROOT/name)
        if sha256(content).hexdigest() != digest:
            raise RuntimeError("artifact mismatch: "+name)
        result[Path(name).name] = content.decode()
    return result


def install(c, crash=False, audit=False):
    files = verified()
    sql = files["lock.sql"]
    if not audit:
        sql += r"""
SELECT to_regclass('notification.quarantine_admission') IS NULL AS fresh \gset
\if :fresh
""" + files["baseline.sql"] + files["install.sql"] + "\n\\endif\n"
    sql += files["V006__assert_admission.sql"]
    c.sql(sql + ("SELECT pg_terminate_backend(pg_backend_pid());" if crash else "COMMIT;"))
    if not audit:
        install(c, audit=True)
    else:
        print("Locked catalog verified", MANIFEST, files["V006__assert_admission.sql"].split("actual IS DISTINCT FROM '")[1][:64])


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def refused(action, reason, expected="catalog mismatch"):
    try:
        action()
    except subprocess.CalledProcessError as error:
        require(expected in (error.stderr or ""), reason)
        print("negative control rejected:", reason)
        return
    raise RuntimeError("unexpected success: " + reason)


def startup(c, run):
    c.bootstrap("check")
    install(c, audit=True)
    run("Migration", c.migrator, "validate")


def regress(upgrade):
    with fixture() as (c, run):
        def migrate(target):
            run("Migration", c.migrator, target)

        c.restart()
        c.bootstrap("check")
        if upgrade:
            migrate("004")
            c.sql("""INSERT INTO notification.notification_quarantine
                (quarantine_id,reason,encrypted_raw_body,fingerprint,byte_size,amqp_metadata,
                 observed_at,recorded_at,retain_until)
                VALUES(gen_random_uuid(),'legacy',decode('ab','hex'),repeat('0',64),1,'{}',now(),now(),now())""")
            legacy = c.sql("SELECT * FROM notification.notification_quarantine")
            c.execute("pg_dump", "-Fc", "-f", "/tmp/isolated-backup", "notification_db")
            c.execute("pg_restore", "-l", "/tmp/isolated-backup")
        migrate("005")
        history = "SELECT * FROM notification.flyway_schema_history WHERE version IS DISTINCT FROM '006' ORDER BY installed_rank"
        before = c.sql(history)
        require("006" not in c.sql("SELECT version FROM notification.flyway_schema_history"), "default scan")
        c.restart()
        if upgrade:
            c.execute("pg_dump", "-Fc", "-f", "/tmp/isolated-backup-v5", "notification_db")
            c.execute("pg_restore", "-l", "/tmp/isolated-backup-v5")
            migrate("005")
            # Reject an unproven legacy external reference. Fault injection never commits.
            refused(lambda: c.sql(verified()["lock.sql"] + """
                UPDATE notification.notification_quarantine SET raw_body_ref='legacy',encrypted_raw_body=NULL;
                """ + verified()["baseline.sql"] + "ROLLBACK;"), "legacy reference", "unverified namespace")
        else:
            refused(lambda: migrate("006"), "missing installer")
            refused(lambda: install(c, crash=True), "terminated before commit", "terminating connection")
            c.restart()
            require(c.sql("SELECT to_regclass('notification.quarantine_admission') IS NULL") == "t", "rollback")
        install(c)
        c.restart()  # discard prior process evidence and re-audit before proceeding
        install(c)
        migrate("006")
        c.restart()
        startup(c, run)
        startup(c, run)
        require(c.sql(history) == before, "history changed")
        if upgrade:
            require(c.sql("SELECT * FROM notification.notification_quarantine") == legacy, "legacy row changed")
        print("History", c.sql("SELECT version,checksum FROM notification.flyway_schema_history ORDER BY installed_rank"))
        run("AdmissionChecks", c.migrator, "migrator")
        print(run("AdmissionChecks", c.app, "app"))
        counts = c.sql("""
            SELECT count(*) FILTER(WHERE state='RESERVED'),count(*) FILTER(WHERE state='COMMITTED')
            FROM notification.quarantine_admission;
            SELECT count(raw_body_ref),count(encrypted_raw_body) FROM notification.notification_quarantine;
            SELECT count(*) FROM notification.quarantine_admission a
             JOIN notification.notification_quarantine q USING(quarantine_id)
             WHERE state<>'COMMITTED' OR q.raw_body_ref IS DISTINCT FROM a.locator;
        """)
        require(counts == ("2|1\n1|3\n0" if upgrade else "2|1\n1|2\n0"), counts)
        for sql in ("DELETE FROM notification.quarantine_admission",
                    "TRUNCATE notification.quarantine_admission",
                    "UPDATE notification.quarantine_admission SET state='RESERVED'",
                    "DELETE FROM notification.notification_quarantine",
                    "TRUNCATE notification.notification_quarantine"):
            refused(lambda: c.sql("BEGIN;"+sql+";ROLLBACK;"), sql, "immutable")
        files = verified()
        for fault in (
            "ALTER ROLE notification_fence_reader LOGIN",
            "ALTER FUNCTION notification.has_fence(uuid) OWNER TO postgres",
            "ALTER FUNCTION notification.has_fence(uuid) STABLE",
            "GRANT EXECUTE ON FUNCTION notification.has_fence(uuid) TO PUBLIC",
            "GRANT SELECT ON notification.quarantine_admission TO notification_app",
            "GRANT notification_ref_finalizer TO notification_app",
            "ALTER TABLE notification.notification_quarantine DISABLE TRIGGER quarantine_guard",
            "DROP TRIGGER quarantine_guard ON notification.notification_quarantine",
            "CREATE FUNCTION notification.has_fence(text) RETURNS boolean LANGUAGE sql AS 'SELECT true'",
        ):
            refused(lambda: c.sql(files["lock.sql"]+fault+";"+files["V006__assert_admission.sql"]+"ROLLBACK;"), fault)
        install(c, audit=True)
        # Deliberate post-INSERT transition failure in this throwaway database only.
        c.sql("""ALTER TABLE notification.quarantine_admission ADD CONSTRAINT fault
                 CHECK (state <> 'COMMITTED') NOT VALID""")
        run("AdmissionChecks", c.app, "failure")
        require(c.sql("SELECT count(*) FROM notification.notification_quarantine WHERE raw_body_ref IS NOT NULL") == "1",
                "partial reference")
        require(c.sql("SELECT count(*) FROM notification.quarantine_admission WHERE state='RESERVED'") == "3",
                "lost reservation")
        c.sql("ALTER TABLE notification.notification_quarantine DISABLE TRIGGER quarantine_guard")
        c.restart()
        refused(lambda: startup(c, run), "startup after drift")
        refused(lambda: install(c), "no self-repair")
        print("PASS", "upgrade" if upgrade else "fresh")


if __name__ == "__main__":
    for target in ("SHA256SUMS", "install.sql", "V006__assert_admission.sql"):
        try:
            verified(lambda path: path.read_bytes() + (b"!" if path.name == target else b""))
        except RuntimeError as error:
            require("mismatch" in str(error), "wrong failure")
            print("rejected tamper", target)
        else:
            raise RuntimeError("tamper accepted")
    print("revision", subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip())
    regress(False)
    regress(True)
