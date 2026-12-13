"""Issue #33: isolated, opt-in infrastructure and Spring Boot readiness smoke."""

import argparse
import hashlib
from contextlib import ExitStack
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import signal
import secrets
import subprocess
import sys
import threading
import time
from urllib.error import URLError
from urllib.request import HTTPRedirectHandler, ProxyHandler, build_opener
from uuid import uuid4

from matrix import ROOT
from scenarios import fixture_id

LABEL = "app08.issue33.run"
DOCKER = ("docker", "--host", "unix:///var/run/docker.sock")
POSTGRES = "postgres:16"
BROKER = (
    "rabbitmq:4.4.1-management"
    "@sha256:096d7dbf919aa460f19c26ae553e2fd970cc3f468710402a4a980a8944de6173"
)
SERVICES = ("order", "inventory", "payment", "notification")
BASE_ENV = {"PATH": "/usr/local/bin:/usr/bin:/bin", "LANG": "C.UTF-8"}
IMAGE_MISSING = "preload the documented image on the local Docker engine"


class Blocked(Exception):
    """An expected prerequisite is missing."""


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *_args, **_kwargs):
        return None


LOOPBACK_HTTP = build_opener(ProxyHandler({}), NoRedirect())


def run(*args, env=BASE_ENV, timeout=15, input_text=None):
    return subprocess.run(
        args, input=input_text, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        cwd=ROOT, env=env, timeout=timeout, text=True, check=False,
    )


def wait_for(label, probe, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        remaining = deadline - time.monotonic()
        try:
            if probe(remaining) and time.monotonic() <= deadline:
                return
        except (URLError, TimeoutError, subprocess.TimeoutExpired):
            pass
        time.sleep(max(0, min(0.2, deadline - time.monotonic())))
    raise TimeoutError(f"{label} did not become ready within {seconds}s")


def loopback_port(binding):
    match = re.fullmatch(r"127\.0\.0\.1:([1-9]\d{0,4})", binding.strip())
    if not match or int(match[1]) > 65535:
        raise RuntimeError("refusing non-loopback or ambiguous Docker binding")
    return int(match[1])


def start_process(command, env):
    return subprocess.Popen(
        command, cwd=ROOT, env=env, stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace",
    )


def stop_process(process, reader):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)
    reader.join(timeout=5)
    if reader.is_alive():
        raise RuntimeError("service log reader did not terminate")
    process.stdout.close()


class LocalRun:
    def __init__(self, run_id, stack):
        self.id = run_id
        self.stack = stack
        self.password = secrets.token_hex(24)
        self.notification_credentials = {
            "NOTIFICATION_DB_USER": "notification_app",
            "NOTIFICATION_DB_PASSWORD": secrets.token_hex(24),
            "NOTIFICATION_MIGRATION_USER": "notification_migrator",
            "NOTIFICATION_MIGRATION_PASSWORD": secrets.token_hex(24),
        }

    def docker(self, *args, env=BASE_ENV, timeout=15, input_text=None, required=True):
        # Never persist Docker/SQL stderr, which can include secrets or payloads.
        proc = run(*DOCKER, *args, env=env, timeout=timeout, input_text=input_text)
        if required and proc.returncode:
            detail = ": daemon storage exhausted" if "no space left on device" in proc.stderr else ""
            raise RuntimeError(f"Docker {args[0]} failed (exit {proc.returncode}){detail}")
        return proc

    def create(self, kind, *arguments, env=BASE_ENV):
        result = self.docker(*arguments, env=env, timeout=30)
        identifier = result.stdout.strip()
        if not re.fullmatch("[a-f0-9]{64}", identifier):
            raise RuntimeError("Docker did not return an immutable resource ID")
        self.stack.callback(self.cleanup, kind, identifier)
        return identifier

    def owned(self, kind, identifier, timeout=15):
        if kind not in {"network", "container"} or not re.fullmatch("[a-f0-9]{64}", identifier):
            raise RuntimeError("invalid Docker resource identity")
        field = "Labels" if kind == "network" else "Config.Labels"
        template = '{{.Id}} {{index .' + field + ' "' + LABEL + '"}}'
        target = self.docker(kind, "inspect", "--format", template, identifier, timeout=timeout)
        if target.stdout.strip() != f"{identifier} {self.id}":
            raise RuntimeError(f"refusing action on unowned Docker {kind}")

    def cleanup(self, kind, identifier):
        self.owned(kind, identifier)
        options = ("--force", "--volumes") if kind == "container" else ()
        self.docker(kind, "rm", *options, identifier)

    def container(self, service, image, ports, env):
        publish = [arg for port in ports for arg in ("--publish", f"127.0.0.1::{port}")]
        names = [arg for name in env for arg in ("--env", name)]
        identifier = self.create(
            "container", "create", "--pull=never",
            "--name", f"app08-33-{self.id}-{service}",
            "--label", f"{LABEL}={self.id}", "--network", self.network,
            *publish, *names, image, env={**BASE_ENV, **env},
        )

        self.docker("start", identifier, timeout=30)
        return identifier

    def start(self, timeout):
        try:
            version = self.docker("version", "--format", "{{.Server.Version}}").stdout.strip()
        except (FileNotFoundError, RuntimeError) as exc:
            raise Blocked("the local Unix-socket Docker engine is unavailable") from exc
        for image in (POSTGRES, BROKER):
            if self.docker("image", "inspect", image, required=False).returncode:
                raise Blocked(f"{image} is unavailable: {IMAGE_MISSING}")
        self.network = self.create(
            "network", "network", "create", "--label", f"{LABEL}={self.id}",
            f"app08-33-{self.id}",
        )
        self.pg = self.container("pg", POSTGRES, (5432,), {
            "POSTGRES_USER": "workflow", "POSTGRES_PASSWORD": self.password,
        })
        self.broker = self.container("broker", BROKER, (5672, 15672), {
            "RABBITMQ_DEFAULT_USER": "workflow", "RABBITMQ_DEFAULT_PASS": self.password,
        })
        wait_for("PostgreSQL TCP", lambda left: self.docker(
            "exec", self.pg, "pg_isready", "-h", "127.0.0.1", "-U", "workflow", "-d", "postgres",
            required=False, timeout=min(left, 4),
        ).returncode == 0, timeout)
        wait_for("RabbitMQ AMQP listener", lambda left: self.docker(
            "exec", self.broker, "rabbitmq-diagnostics", "-q", "check_port_listener", "5672",
            required=False, timeout=min(left, 5),
        ).returncode == 0, timeout)
        self.pg_port = self.port(self.pg, 5432)
        self.rabbit_port = self.port(self.broker, 5672)
        self.management_port = self.port(self.broker, 15672)
        self.sql("postgres", (ROOT / "infra/postgres/init-databases.sql").read_text())
        return {"docker": version, "postgres": POSTGRES, "rabbitmq": BROKER}

    def port(self, identifier, port):
        self.owned("container", identifier)
        return loopback_port(self.docker("port", identifier, str(port)).stdout)

    def notification_bootstrap(self):
        self.owned("container", self.pg)
        variables = {
            **self.notification_credentials, "PGHOST": "127.0.0.1", "PGPORT": "5432",
            "PGUSER": "workflow", "PGPASSWORD": self.password,
        }
        options = [arg for name in variables for arg in ("--env", name)]
        script = (ROOT / "infra/postgres/bootstrap-notification.sh").read_text()
        for action in ("provision", "check"):
            self.docker("exec", "-i", *options, self.pg, "sh", "-s", "--", action,
                        env={**BASE_ENV, **variables}, input_text=script)

    def topology(self, capacity):
        self.owned("container", self.broker)
        env = {
            **BASE_ENV, "RABBITMQ_API_URL": f"http://127.0.0.1:{self.management_port}/api",
            "RABBITMQ_ADMIN_USERNAME": "workflow", "RABBITMQ_ADMIN_PASSWORD": self.password,
            "RABBITMQ_PUBLISHER_PASSWORD": secrets.token_hex(24),
            "RABBITMQ_CONSUMER_PASSWORD": secrets.token_hex(24),
            "RABBITMQ_QUEUE_MAX_LENGTH_BYTES": str(capacity),
        }
        wait_for("RabbitMQ management", self.management_ready, 30)
        for action in ("provision", "check"):
            result = run(sys.executable, "infra/rabbitmq/topology.py", action, env=env, timeout=45)
            if result.returncode:
                raise RuntimeError(f"owned broker topology {action} failed (exit {result.returncode})")

    def management_ready(self, left):
        with LOOPBACK_HTTP.open(
            f"http://127.0.0.1:{self.management_port}/", timeout=min(left, 2),
        ) as response:
            return response.status == 200

    def sql(self, owner_db, sql):
        if owner_db not in {"postgres", *(f"{service}_db" for service in SERVICES)}:
            raise RuntimeError("database must be owned by this test run")
        self.owned("container", self.pg)
        return self.docker(
            "exec", "-i", self.pg, "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
            "-U", "workflow", "-d", owner_db, input_text=sql,
        ).stdout.strip()

    def database_readiness(self):
        return [
            assertion(f"{service}_db", f"{service}_db",
                      self.sql(f"{service}_db", "SELECT current_database();"))
            for service in SERVICES if service != "notification"
        ]

    def snapshot(self, seed):
        product = fixture_id(seed, "stock", 0)
        account = fixture_id(seed, "account", 0)
        principal = fixture_id(seed, "principal", 0)
        units = 10 + seed % 20
        balance = (1000 + seed % 100) * 100
        self.sql("inventory_db", f"""
            INSERT INTO inventory (product_id, product_name, on_hand_quantity)
            VALUES ('{product}', 'Issue 33 fixture', {units});
        """)
        self.sql("payment_db", f"""
            INSERT INTO mock_accounts (account_id, principal_id, currency, balance)
            VALUES ('{account}', '{principal}', 'VND', {balance});
        """)
        queries = (
            ("order_db", "duplicate terminal rows", "0",
             "SELECT count(*) FROM (SELECT aggregate_id FROM outbox_events GROUP BY aggregate_id HAVING count(*) > 1) d;"),
            ("inventory_db", "synthetic stock and reserved", f"{units}|0",
             f"SELECT on_hand_quantity, reserved_quantity FROM inventory WHERE product_id = '{product}';"),
            ("payment_db", "synthetic balance", f"{balance}.00",
             f"SELECT balance FROM mock_accounts WHERE account_id = '{account}';"),
            ("payment_db", "synthetic debit and credit count", "0",
             f"SELECT count(*) FROM payment_ledger WHERE account_id = '{account}';"),
            ("notification_db", "fresh Inbox count", "0", "SELECT count(*) FROM notification.inbox_messages;"),
        )
        return [assertion(label, expected, self.sql(database, query))
                for database, label, expected, query in queries]

    def service(self, name, jar, timeout, timeline):
        env = {
            **BASE_ENV, "POSTGRES_HOST": "127.0.0.1", "POSTGRES_PORT": str(self.pg_port),
            "POSTGRES_USER": "workflow", "POSTGRES_PASSWORD": self.password,
            "RABBITMQ_HOST": "127.0.0.1", "RABBITMQ_PORT": str(self.rabbit_port),
            "RABBITMQ_USER": "workflow", "RABBITMQ_PASSWORD": self.password,
            "SPRING_CONFIG_LOCATION": "classpath:/application.yml",
        }
        if name == "notification":
            env.update(self.notification_credentials)
        process = start_process(
            ["java", "-jar", str(jar), "--server.address=127.0.0.1", "--server.port=0"], env,
        )
        ready = threading.Event()
        ports = []

        def read_markers():
            error_seen = False
            # Project only fixed lifecycle events. Never store raw application logs.
            for line in process.stdout:
                port = re.search(r"Tomcat started on port (\d+)", line)
                if port:
                    ports.append(loopback_port(f"127.0.0.1:{port[1]}"))
                if re.search(r"\bStarted \w+Application in \d", line):
                    ready.set()
                if not error_seen and any(marker in line for marker in ("ERROR", "APPLICATION FAILED TO START")):
                    event(timeline, name, "startup_error_marker")
                    error_seen = True

        reader = threading.Thread(target=read_markers, daemon=True)
        reader.start()
        self.stack.callback(stop_process, process, reader)

        def healthy(left):
            if process.poll() is not None:
                raise RuntimeError(f"{name} exited before readiness (exit {process.returncode})")
            if not ready.is_set():
                return False
            if name == "notification":
                return self.sql("notification_db", "SELECT to_regclass('notification.inbox_messages');") == (
                    "notification.inbox_messages"
                )
            if not ports:
                return False
            with LOOPBACK_HTTP.open(
                f"http://127.0.0.1:{ports[-1]}/actuator/health", timeout=min(left, 2),
            ) as response:
                return json.load(response).get("status") == "UP"

        event(timeline, name, "process_started")
        wait_for(f"{name} readiness", healthy, timeout)
        event(timeline, name, "ready")
        return process


def event(timeline, service, status):
    timeline.append({"at": datetime.now(timezone.utc).isoformat(), "service": service, "status": status})


def artifact(path, data):
    with path.open("x", encoding="utf-8") as stream:
        json.dump(data, stream, indent=2)
        stream.write("\n")


def service_jars():
    try:
        java = run("java", "-version")
    except FileNotFoundError as exc:
        raise Blocked("Java is unavailable") from exc
    match = re.search(r'version "([^"]+)"', java.stderr)
    if java.returncode or not match:
        raise Blocked("Java version could not be verified")
    jars = {}
    for name in SERVICES:
        candidates = sorted((ROOT / f"{name}-service/target").glob(f"{name}-service-*.jar"))
        if len(candidates) != 1:
            raise Blocked(f"{name}: build exactly one executable service JAR with Maven on the checked-out SHA")
        jars[name] = candidates[0]
    return jars, match[1]


def smoke(args, manifest):
    run_id = manifest["run_id"]
    timeline = manifest["timeline"]
    with ExitStack() as stack:
        jars = {}
        if args.services:
            jars, manifest["environment"]["java"] = service_jars()
            manifest["config"]["service_jars_sha256"] = {}
            for service, jar in jars.items():
                with jar.open("rb") as stream:
                    manifest["config"]["service_jars_sha256"][service] = hashlib.file_digest(
                        stream, "sha256",
                    ).hexdigest()
        owned = LocalRun(run_id, stack)
        manifest["environment"].update(owned.start(args.timeout))
        event(timeline, "infrastructure", "ready")
        if args.queue_capacity is not None:
            owned.topology(args.queue_capacity)
            event(timeline, "broker_topology", "ready")
        processes = {}
        if jars:
            owned.notification_bootstrap()
            for name, jar in jars.items():
                processes[name] = owned.service(name, jar, args.timeout, timeline)
        checks = owned.snapshot(seed=args.seed) if jars else owned.database_readiness()
        manifest["assertions"].extend(checks)
        for name, process in processes.items():
            exit_code = process.poll()
            if exit_code is not None:
                raise RuntimeError(f"{name} exited after readiness (exit {exit_code})")
        if not all(check["passed"] for check in checks):
            raise RuntimeError("owned database snapshot did not match expectations")
    event(timeline, "infrastructure", "cleanup_complete")


def assertion(name, expected, observed):
    return {"name": name, "expected": expected, "observed": observed, "passed": expected == observed}


def git_value(*args):
    proc = run("git", *args)
    if proc.returncode:
        raise RuntimeError("cannot verify Git checkout")
    return proc.stdout.strip()


def cancel(_signum, _frame):
    raise KeyboardInterrupt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="existing artifact parent directory")
    parser.add_argument("--seed", type=int, required=True)
    parser.add_argument("--timeout", type=int, default=60)
    parser.add_argument("--services", action="store_true", help="also start local executable service JARs")
    parser.add_argument("--queue-capacity", type=int, help="explicit test topology capacity in bytes")
    args = parser.parse_args()
    if not 1 <= args.timeout <= 300 or (args.queue_capacity is not None and args.queue_capacity < 1):
        parser.error("timeout must be 1–300 seconds and queue capacity must be positive")
    if not args.output.is_dir():
        parser.error("output parent directory must exist")
    run_id = uuid4().hex
    output = args.output / f"issue33-{run_id}"
    output.mkdir(mode=0o700)
    manifest = {
        "run_id": run_id, "scope": "harness-smoke", "seed": args.seed, "sha": git_value("rev-parse", "HEAD"),
        "tree": git_value("rev-parse", "HEAD^{tree}"),
        "dirty_tracked_files": bool(git_value("status", "--porcelain", "--untracked-files=no")),
        "config": {"services": args.services, "timeout_seconds": args.timeout, "queue_capacity": args.queue_capacity},
        "command": ["python3", "tests/resilience/harness.py", *sys.argv[1:]],
        "environment": {"python": sys.version.split()[0], "platform": sys.platform},
        "assertions": [], "timeline": [],
    }
    signal.signal(signal.SIGTERM, cancel)
    try:
        smoke(args, manifest)
        status, outcome, code = "PASS", "owned infrastructure and configured readiness assertions passed", 0
    except Blocked as exc:
        status, outcome, code = "BLOCKED", str(exc), 2
    except KeyboardInterrupt:
        status, outcome, code = "NOT_RUN", "smoke interrupted before completing readiness", 130
    except (RuntimeError, OSError, subprocess.TimeoutExpired) as exc:
        status, outcome, code = "FAIL", (
            str(exc) if isinstance(exc, (RuntimeError, TimeoutError)) else type(exc).__name__
        ), 1
    manifest.update(status=status, actual=outcome, exit_code=code)
    artifact(output / "manifest.json", manifest)
    print(f"{status}: {outcome}\n{output / 'manifest.json'}")
    return code


if __name__ == "__main__":
    sys.exit(main())
