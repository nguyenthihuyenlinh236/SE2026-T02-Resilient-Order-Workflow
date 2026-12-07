"""Exercise the documented local backends against a disposable Compose stack."""

import base64
from contextlib import ExitStack
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import time
from urllib.error import URLError
from urllib.request import Request, urlopen
from uuid import uuid4


def run(*args):
    return subprocess.check_output(args, text=True).strip()


def free_ports(count):
    with ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(count)]
        for listener in sockets:
            listener.bind(("127.0.0.1", 0))
        return [str(listener.getsockname()[1]) for listener in sockets]


def read_json(request):
    with urlopen(request, timeout=5) as response:
        return json.load(response)


def await_health(service, process, port, expected):
    deadline = time.monotonic() + 100
    report = None
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"{service} exited before becoming healthy")
        try:
            report = read_json(f"http://127.0.0.1:{port}/actuator/health")
        except URLError:
            time.sleep(1)
            continue
        components = {key: value["status"] for key, value in report.get("components", {}).items()}
        if report["status"] == "UP" and components.get("db") == "UP":
            rabbit = components.get("rabbit")
            if rabbit == expected:
                print(f"PASS {service} /actuator/health: {json.dumps(report, sort_keys=True)}")
                return
        time.sleep(1)
    raise RuntimeError(f"{service} failed required health checks: {report}")


def verify_broker(port, config):
    # The isolated broker has no AMQP clients except the backends under test.
    # Provisioning and this query use the management API, not AMQP.
    login = f'{config["RABBITMQ_ADMIN_USERNAME"]}:{config["RABBITMQ_ADMIN_PASSWORD"]}'
    auth = base64.b64encode(login.encode()).decode()
    request = Request(f"http://127.0.0.1:{port}/api/connections",
                      headers={"Authorization": f"Basic {auth}"})
    expected = config["RABBITMQ_PUBLISHER_USERNAME"]
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        connections = read_json(request)
        identities = [{"user": item["user"], "vhost": item["vhost"]} for item in connections]
        if identities:
            if any(identity != {"user": expected, "vhost": "/"} for identity in identities):
                raise RuntimeError(f"Unexpected live AMQP identities: {identities}")
            print(f"PASS broker confirmed live publisher identity: {json.dumps(identities)}")
            return
        time.sleep(1)
    raise RuntimeError("Broker reported no live publisher connection after Order health check")


def save_log(path, contents, config):
    for key, value in config.items():
        if key.endswith("_PASSWORD"):
            contents = contents.replace(value, "[redacted]")
    path.write_text(contents)


def smoke(artifacts, scratch):
    pg, amqp, management, *http_ports = free_ports(6)
    project = "row62-f01-" + uuid4().hex
    config = {
        "POSTGRES_PORT": pg,
        "POSTGRES_USER": "workflow",
        "RABBITMQ_PORT": amqp,
        "RABBITMQ_MANAGEMENT_PORT": management,
        "RABBITMQ_NODE_HOSTNAME": "row62-f01",
        "RABBITMQ_ADMIN_USERNAME": "f01-broker-admin",
        "RABBITMQ_PUBLISHER_USERNAME": "order-outbox-publisher",
        "RABBITMQ_QUEUE_MAX_LENGTH_BYTES": "1048576",
    }
    for prefix in ("POSTGRES", "NOTIFICATION_DB", "NOTIFICATION_MIGRATION",
                   "RABBITMQ_ADMIN", "RABBITMQ_PUBLISHER", "RABBITMQ_CONSUMER"):
        config[prefix + "_PASSWORD"] = secrets.token_hex(24)
    env_file = scratch / "compose.env"
    env_file.write_text("".join(f"{key}={value}\n" for key, value in config.items()))
    compose = ["docker", "compose", "-f", "docker-compose.yml", "--project-name", project,
               "--env-file", str(env_file)]
    label = f"label=com.docker.compose.project={project}"
    volumes = [f"{project}_{name}" for name in ("postgres_data", "rabbitmq_data")]
    network = f"{project}_default"
    if (run("docker", "ps", "-aq", "--filter", label)
            or set(volumes).intersection(run("docker", "volume", "ls", "-q").splitlines())
            or network in run("docker", "network", "ls", "--format", "{{.Name}}").splitlines()):
        raise RuntimeError(f"Compose project {project} is already in use")
    print(f"UTC: {datetime.now(timezone.utc).isoformat()}; HEAD: {run('git', 'rev-parse', 'HEAD')}; project: {project}")
    print(run("docker", "compose", "version"))
    print("Compose images:\n" + run(*compose, "config", "--images"))
    apps = {}
    try:
        subprocess.run([*compose, "up", "-d", "--wait", "--wait-timeout", "180"], check=True)
        print("PASS PostgreSQL, RabbitMQ, topology and Notification bootstrap readiness")
        for service, port in zip(("order", "inventory", "payment"), http_ports):
            module = Path(f"{service}-service")
            jar, = (module / "target").glob("*.jar")
            env = {
                "PATH": os.environ["PATH"],
                "POSTGRES_HOST": "127.0.0.1",
                "POSTGRES_PORT": pg,
                "POSTGRES_USER": config["POSTGRES_USER"],
                "POSTGRES_PASSWORD": config["POSTGRES_PASSWORD"],
                f"{service.upper()}_SERVICE_PORT": port,
                "SERVER_ADDRESS": "127.0.0.1",
                "MANAGEMENT_ENDPOINT_HEALTH_SHOW_COMPONENTS": "always",
            }
            rabbit = None
            if service == "order":
                env.update(RABBITMQ_HOST="127.0.0.1", RABBITMQ_PORT=amqp,
                           RABBITMQ_USER=config["RABBITMQ_PUBLISHER_USERNAME"],
                           RABBITMQ_PASSWORD=config["RABBITMQ_PUBLISHER_PASSWORD"])
                rabbit = "UP"
            else:
                env["MANAGEMENT_HEALTH_RABBIT_ENABLED"] = "false"
            log_path = scratch / f"{service}.log"
            with log_path.open("w") as log:
                apps[service] = subprocess.Popen(["java", "-jar", str(jar)], env=env,
                                                 stdout=log, stderr=subprocess.STDOUT)
            print(f"Checking {jar} (sha256={run('sha256sum', str(jar)).split()[0]})")
            await_health(service, apps[service], port, rabbit)
            if service == "order":
                verify_broker(management, config)
            migrations = sorted(path.name for path in
                                (module / "src/main/resources/db/migration").glob("V*.sql"))
            records = run(*compose, "exec", "-T", "postgres", "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
                          "-U", config["POSTGRES_USER"], "-d", f"{service}_db", "-c",
                          "SELECT script FROM flyway_schema_history WHERE success ORDER BY script;").splitlines()
            if not migrations or records != migrations:
                raise RuntimeError(f"{service}_db Flyway history differs from packaged migrations: {records}")
            print(f"PASS {service}_db Flyway: {len(records)} applied migrations")
        for service, port in zip(("order", "inventory", "payment"), http_ports):
            await_health(service, apps[service], port, "UP" if service == "order" else None)
        verify_broker(management, config)
    finally:
        for app in apps.values():
            if app.poll() is None:
                app.terminate()
        for service, app in apps.items():
            try:
                app.wait(timeout=10)
            except subprocess.TimeoutExpired:
                app.kill()
                app.wait()
            save_log(artifacts / f"{service}.log", (scratch / f"{service}.log").read_text(), config)
        logs = subprocess.run([*compose, "logs", "--no-color"], stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, text=True)
        save_log(artifacts / "compose.log", logs.stdout, config)
        owned_volumes = set(run("docker", "volume", "ls", "-q", "--filter", label).splitlines())
        existing_volumes = set(run("docker", "volume", "ls", "-q").splitlines())
        owned_networks = set(run("docker", "network", "ls", "--format", "{{.Name}}",
                                 "--filter", label).splitlines())
        existing_networks = set(run("docker", "network", "ls", "--format", "{{.Name}}").splitlines())
        if (set(volumes) & existing_volumes) - owned_volumes or (
                network in existing_networks and network not in owned_networks):
            raise RuntimeError(f"Refusing cleanup: resource ownership mismatch for {project}")
        subprocess.run([*compose, "down", "--volumes", "--timeout", "30"], check=True)
        print(f"PASS collected logs before removing project {project}")


if __name__ == "__main__":
    output = Path(sys.argv[1])
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="row62-f01-") as temporary:
        smoke(output, Path(temporary))
    print("PASS F01: three backends, PostgreSQL/Flyway and least-privilege Order AMQP")
