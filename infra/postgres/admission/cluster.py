"""H04 disposable cluster. No existing container, URL, volume or password inputs."""
from contextlib import contextmanager
from pathlib import Path
import secrets
import subprocess

ROOT = Path(__file__).resolve().parents[3]
IMAGE = "postgres:16@sha256:ecbbbb0453093dc78b6b392958709fe7a7c631c1e860f0123ef4938c2c5246ea"


def docker(*args, data="", timeout=90):
    return subprocess.run(["docker", *args], input=data, text=True, check=True,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout).stdout.strip()


class Cluster:
    def __init__(self, cid, nonce):
        self.cid = cid
        self.nonce = nonce
        self.app = secrets.token_hex(32)
        self.migrator = secrets.token_hex(32)

    def isolated(self):
        shape = docker("inspect", "-f",
                       '{{.HostConfig.NetworkMode}} {{.HostConfig.RestartPolicy.Name}} '
                       '{{index .Config.Labels "admission"}} {{.Config.Image}}', self.cid)
        if shape != f"none no {self.nonce} {IMAGE}":
            raise RuntimeError("unverified fixture boundary")

    def execute(self, *args, user="postgres", data=""):
        self.isolated()
        return docker("exec", "-i", "-u", user, self.cid, *args, data=data)

    def sql(self, text, db="notification_db"):
        return self.execute("psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-d", db, data=text)

    def ready(self):
        self.execute("sh", "-ec", """
            until pg_isready -q -h 127.0.0.1; do sleep 0.2; done
        """)
        if self.sql("SELECT current_user, current_setting('cluster_name')", "postgres") != "postgres|" + self.nonce:
            raise RuntimeError("unexpected cluster")

    def restart(self):
        self.isolated()
        docker("restart", self.cid)
        self.ready()

    def bootstrap(self, mode):
        # OS peer admin via private socket. No reusable admin password. App/migrator
        # log in via SCRAM even locally. Feed secrets only to this short-lived job.
        self.execute("sh", "-ec", """
            read -r NOTIFICATION_DB_PASSWORD
            read -r NOTIFICATION_MIGRATION_PASSWORD
            export NOTIFICATION_DB_PASSWORD NOTIFICATION_MIGRATION_PASSWORD
            export NOTIFICATION_DB_USER=notification_app NOTIFICATION_MIGRATION_USER=notification_migrator
            export PGHOST=/var/run/postgresql PGPORT=5432 PGUSER=postgres PGPASSWORD=peer-only
            exec sh -s -- "$1"
        """, "bootstrap", mode, data=self.app+"\n"+self.migrator+"\n"+(ROOT/"infra/postgres/bootstrap-notification.sh").read_text())


@contextmanager
def isolated(mounts=()):
    nonce = "h06_" + secrets.token_hex(12)
    # The only admin credential is the OS identity of docker exec -u postgres.
    # No TCP admin path. New anonymous PGDATA survives restart of this container.
    cid = docker("run", "-d", "--network=none", "--restart=no", "--label", "admission="+nonce,
                 *mounts, IMAGE, "bash", "-ec", """
        if [ ! -s "$PGDATA/PG_VERSION" ]; then
            chown postgres "$PGDATA"
            gosu postgres initdb --auth-local=peer --auth-host=reject --encoding=UTF8 >/dev/null
            cat > "$PGDATA/pg_hba.conf" <<'HBA'
local all postgres peer
local notification_db notification_app,notification_migrator scram-sha-256
host notification_db notification_app,notification_migrator 127.0.0.1/32 scram-sha-256
HBA
        fi
        exec gosu postgres postgres -c listen_addresses=127.0.0.1 -c cluster_name="$1" \
          -c log_min_error_statement=panic -c log_statement=none
    """, "fixture", nonce)
    cluster = Cluster(cid, nonce)
    try:
        cluster.ready()
        cluster.bootstrap("provision")
        cluster.bootstrap("check")
        yield cluster
    finally:
        docker("rm", "-fv", cid)
