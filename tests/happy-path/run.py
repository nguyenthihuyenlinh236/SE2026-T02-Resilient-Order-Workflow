"""H08. Run only against disposable local resources allocated by H08 via O08."""
import argparse
from contextlib import ExitStack, contextmanager
from datetime import datetime, timezone
from hashlib import file_digest
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import re
import secrets
import signal
import ssl
import sys
import tempfile
import threading
from urllib.error import HTTPError
from urllib.request import build_opener, HTTPSHandler, HTTPCookieProcessor, ProxyHandler, Request
from uuid import UUID, uuid4
from zipfile import ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "resilience"))
import harness as infra
import h08_observations

BLOCKERS = {
    "hp1": "#45 runtime + real forward Gates, Attempt/proof delivery and activation",
    "hp2": "real terminal from HP1, publisher/consumer/ACK and worker authorization",
    "rollback": "no authorized rollback injection adapter",
    "stock": "requires active Inventory Reserve and evidence delivery",
}
TABLES = {
    "order": "orders order_items sagas saga_steps saga_intents saga_attempts payment_obligations "
             "payment_attempts outbox_events verified_evidence gate_invocations order_idempotency "
             "order_payment_attempt_requests",
    "inventory": "inventory reservations reservation_items inventory_operations",
    "payment": "mock_accounts payment_obligations payment_attempts payment_ledger",
    "notification": "notification.inbox_messages notification.notification_tasks "
                    "notification.notification_attempts notification.notification_provider_receipts",
}


def check(value, name):
    if not value:
        raise AssertionError(name)


def assert_create_timestamps(created):
    def instant(field):
        value = created.get(field)
        label = "create." + field
        check(isinstance(value, str), label)
        match = re.fullmatch(r"(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:[.,](\d+))?Z", value, re.ASCII)
        check(match, label)
        try:
            second = datetime.fromisoformat(match[1] + "Z")
        except ValueError:
            raise AssertionError(label) from None
        # Compare fractional digits separately so datetime cannot truncate sub-microsecond differences.
        return second, (match[2] or "").rstrip("0")

    check(instant("createdAt") < instant("expireAt"), "create.timestamp.order")


def assert_create_cardinality(order_snapshot):
    expected = {
        "orders": 1, "order_items": 1, "sagas": 1, "saga_intents": 1,
        "saga_steps": 1, "order_idempotency": 1, "payment_obligations": 1,
        "saga_attempts": 0, "payment_attempts": 0, "outbox_events": 0,
        "gate_invocations": 0, "verified_evidence": 0, "order_payment_attempt_requests": 0,
    }
    for table, count in expected.items():
        observed = order_snapshot.get(table)
        check(isinstance(observed, list) and len(observed) == 2
              and type(observed[0]) is int and observed[0] == count
              and isinstance(observed[1], str) and re.fullmatch(r"[0-9a-f]{32}", observed[1]),
              f"create.cardinality.{table}")


def config(seed, timeout, target, queue_capacity=None):
    if target != "owned-local" or not 0 <= seed < 2**31 or not 1 <= timeout <= 300:
        raise ValueError("invalid run configuration")
    cfg = {"seed": seed, "timeout": timeout, "target": target, "quantity": 1 + seed % 3}
    if queue_capacity is not None:
        if type(queue_capacity) is not int or not 0 < queue_capacity <= 2**63 - 1:
            raise ValueError("invalid test queue capacity")
        cfg["queue_capacity"] = queue_capacity
    return cfg


def inspect_db(env, service):
    # Fixed SQL only. Never return business payloads, credentials or user data.
    tables = TABLES[service].split()
    fields = [
        f"(SELECT json_build_array(count(*),md5(coalesce(string_agg(to_jsonb(t)::text,"
        f" '' ORDER BY to_jsonb(t)::text),''))) FROM {table} t)" for table in tables
    ]
    sql = ("BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY; SET LOCAL statement_timeout='5s';"
           "SELECT json_build_array(current_setting('transaction_read_only'),"
           + ",".join(fields) + "); ROLLBACK;")
    rows = env.sql(service + "_db", sql).splitlines()
    mode, *values = json.loads(next(line for line in rows if line.startswith("[")))
    check(mode == "on", "read-only")
    return dict(zip(tables, values, strict=True))


def snapshot(env):
    return {name: inspect_db(env, name) for name in TABLES}


def tls(directory):
    password = secrets.token_hex(20)
    key = Path(directory) / "test.p12"
    cert = Path(directory) / "test.pem"
    for args in (["-genkeypair", "-keyalg", "RSA", "-dname", "CN=localhost",
                  "-ext", "SAN=IP:127.0.0.1", "-validity", "1"],
                 ["-exportcert", "-rfc", "-file", str(cert)]):
        result = infra.run("keytool", *args, "-alias", "local", "-storetype", "PKCS12",
                           "-keystore", str(key), "-storepass:env", "HP_PASS",
                           env={**infra.BASE_ENV, "HP_PASS": password})
        check(result.returncode == 0, "keytool")
    return ssl.create_default_context(cafile=str(cert)), {
        "SERVER_SSL_ENABLED": "true", "SERVER_SSL_KEY_STORE": key.as_uri(),
        "SERVER_SSL_KEY_STORE_TYPE": "PKCS12", "SERVER_SSL_KEY_STORE_PASSWORD": password,
        "ORDER_AUTH_SECURE_COOKIES": "true",
    }


def client(context):
    jar = CookieJar()
    return jar, build_opener(ProxyHandler({}), infra.NoRedirect(), HTTPSHandler(context=context),
                             HTTPCookieProcessor(jar))


def alive(process):
    check(process.poll() is None, "service exited")


def order_service(env, jar, stack, report):
    context, settings = tls(stack.enter_context(tempfile.TemporaryDirectory()))
    password = secrets.token_hex(20)
    settings.update(POSTGRES_HOST="127.0.0.1", POSTGRES_PORT=str(env.pg_port),
                    POSTGRES_USER="workflow", POSTGRES_PASSWORD=env.password,
                    RABBITMQ_HOST="127.0.0.1", RABBITMQ_PORT=str(env.rabbit_port),
                    RABBITMQ_USER="workflow", RABBITMQ_PASSWORD=env.password,
                    SPRING_CONFIG_LOCATION="classpath:/application.yml", SPRING_PROFILES_ACTIVE="demo",
                    ORDER_DEMO_PRINCIPAL_ID="H08-owner", ORDER_DEMO_USERNAME="h08-owner",
                    ORDER_DEMO_PASSWORD=password, MANAGEMENT_ENDPOINT_HEALTH_SHOW_COMPONENTS="always")
    process = infra.start_process(["java", "-jar", str(jar), "--server.address=127.0.0.1",
                                   "--server.port=0"], {**infra.BASE_ENV, **settings})
    ports = []

    def read():
        for line in process.stdout:
            match = re.search(r"Tomcat started on port (\d+)", line)
            if match:
                ports.append(infra.loopback_port("127.0.0.1:" + match[1]))

    thread = threading.Thread(target=read, daemon=True)
    thread.start()
    stack.callback(infra.stop_process, process, thread)
    _, http = client(context)

    def ready(left):
        alive(process)
        if not ports:
            return False
        with http.open(f"https://127.0.0.1:{ports[-1]}/actuator/health", timeout=min(3, left)) as res:
            data = json.load(res)
            return (res.status == 200 and data["status"] == "UP"
                    and data["components"]["db"]["status"] == "UP"
                    and env.sql("order_db", "SELECT count(*) FROM users WHERE principal_id='H08-owner';") == "1")

    infra.wait_for("Order HTTPS + demo fixture", ready, report["config"]["timeout"])
    infra.event(report["timeline"], "order", "HTTPS 200 UP db UP")
    return process, ports[-1], context, password


def seed_spec(seed):
    return dict(product=infra.fixture_id(seed, "stock", 0),
                account=infra.fixture_id(seed, "account", 0),
                units=10 + seed % 20, balance=1000000)


def seed_stack(env, seed):
    spec = seed_spec(seed)
    product, account, units = spec["product"], spec["account"], spec["units"]
    env.sql("inventory_db", f"""INSERT INTO inventory(product_id, sku, store_id, product_name, on_hand_quantity)
        VALUES ('{product}', 'SKU-001', 'STORE-001', 'H08 fixture', {units});""")
    env.sql("payment_db", f"""INSERT INTO mock_accounts(account_id, principal_id, currency, balance)
        VALUES ('{account}', 'H08-owner', 'VND', {spec['balance']});""")
    checks = []
    for db, expected, sql in (
        ("inventory_db", f"{units}|0", f"SELECT on_hand_quantity,reserved_quantity FROM inventory WHERE product_id='{product}'"),
        ("payment_db", f"{spec['balance']}.00", f"SELECT balance FROM mock_accounts WHERE account_id='{account}'"),
        ("notification_db", "0", "SELECT count(*) FROM notification.inbox_messages"),
    ):
        result = env.sql(db, "BEGIN READ ONLY; " + sql + "; COMMIT;").splitlines()[1]
        checks.append(infra.assertion("seed " + db, expected, result))
    return checks


GET_FIELDS = set(("orderId status createdAt expireAt storeId items totalAmount currency consentReference "
                  "reservationStatus obligationId currentAttemptId attempts canRetryPayment retryReason "
                  "correlationId").split())


def canonical_uuid(value):
    if not isinstance(value, str):
        return False
    try:
        return str(UUID(value)) == value
    except ValueError:
        return False


def read_obligation(env, order_id):
    check(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,127}", order_id), "owner.db.order")
    rows = env.sql("order_db", f"""BEGIN READ ONLY;
        SELECT obligation_id FROM payment_obligations WHERE order_id='{order_id}';
        COMMIT;""").splitlines()
    check(len(rows) == 3 and rows[0] == "BEGIN" and rows[-1] == "COMMIT", "owner.db.count")
    check(canonical_uuid(rows[1]), "owner.db.uuid")
    return rows[1]


def assert_order_view(view, created, quantity, consent, obligation):
    check(isinstance(view, dict) and view.keys() == GET_FIELDS, "owner.schema")
    for field in ("orderId", "createdAt", "expireAt", "correlationId"):
        check(view[field] == created[field], "owner." + field)
    check(view["status"] == "PENDING", "owner.status")
    check(view["storeId"] == "STORE-001", "owner.store")
    total = f"{125000 * quantity}.00"
    check(view["items"] == [{"sku": "SKU-001", "quantity": quantity,
                             "unitPrice": "125000.00", "lineTotal": total}]
          and type(view["items"][0]["quantity"]) is int, "owner.pricing.items")
    check(view["totalAmount"] == total, "owner.pricing.total")
    check(view["currency"] == "VND", "owner.pricing.currency")
    check(isinstance(consent, str) and bool(consent) and view["consentReference"] == consent,
          "owner.consent")
    check(canonical_uuid(view["obligationId"]), "owner.obligation.uuid")
    check(view["obligationId"] == obligation, "owner.obligation.match")
    check(view["reservationStatus"] == "NOT_CREATED", "owner.reservation")
    check(view["attempts"] == [], "owner.attempts")
    check(view["currentAttemptId"] is None, "owner.currentAttempt")
    check(view["canRetryPayment"] is False, "owner.canRetry")
    check(view["retryReason"] is None, "owner.retryReason")


def assert_error(data, expected, correlation):
    check(isinstance(data, dict) and data.keys() == {"error"} and isinstance(data["error"], dict),
          "error envelope")
    error = data["error"]
    check(error.keys() == {"code", "message", "details", "retryable", "correlationId"}
          and error["code"] == expected and isinstance(error["message"], str) and bool(error["message"])
          and isinstance(error["details"], list) and error["retryable"] is False
          and isinstance(correlation, str) and 1 <= len(correlation) <= 128 and not correlation.isspace()
          and error["correlationId"] == correlation, "error envelope")


def unchanged_snapshot(env, report, stage, expected):
    actual = snapshot(env)
    report.setdefault("snapshots", {})[stage] = actual
    passed = actual == expected
    report["assertions"].append(infra.assertion(stage + " snapshot unchanged", True, passed))
    check(passed, {"owner GET": "owner.snapshot", "conflict and final owner GET": "owner.final.snapshot"}
          .get(stage, stage + " snapshot changed"))


def contract(env, order, report):
    process, port, context, password = order
    trace = "h08-" + report["run_id"]
    key = infra.fixture_id(report["config"]["seed"], "create", 0)
    # A second synthetic principal, same temporary password, isolated database only.
    env.sql("order_db", """INSERT INTO users(principal_id,username,password_hash,display_name,roles,status)
        SELECT 'H08-other','h08-other',password_hash,'Other',roles,status FROM users
        WHERE principal_id='H08-owner';""")
    base = "https://127.0.0.1:" + str(port) + "/api/v1/"
    results = report["assertions"]

    def request(http, name, path, status, body=None, token=None, error=None, request_trace=trace):
        alive(process)
        headers = {"X-Correlation-Id": request_trace, "Accept": "application/json"}
        if body is not None:
            headers["Content-Type"] = "application/json"
        if path == "orders":
            headers["Idempotency-Key"] = key
        if token:
            headers["X-CSRF-TOKEN"] = token
        req = Request(base + path, None if body is None else json.dumps(body).encode(), headers)
        try:
            response = http.open(req, timeout=5)
        except HTTPError as exc:
            response = exc
        with response:
            results.append(infra.assertion(name, status, response.status))
            owner = name in ("owner GET", "owner GET after conflict")
            label = "owner.final" if name == "owner GET after conflict" else "owner.read"
            check(response.status == status, label + ".http" if owner else name)
            if path.startswith("orders/"):
                check(response.headers.get("Cache-Control") == "no-store", label + ".cache" if owner else name + " cache")
            if status == 204:
                check(not response.read(), name)
                return
            check(response.headers.get_content_type() == "application/json",
                  label + ".contentType" if owner else name)
            try:
                data = json.load(response)
            except ValueError:
                if owner:
                    raise AssertionError(label + ".json") from None
                raise
            if error:
                actual_code = data.get("error", {}).get("code") if isinstance(data, dict) and isinstance(data.get("error"), dict) else None
                # Never serialize arbitrary server fields in the report.
                observed = actual_code if actual_code in {
                    "UNAUTHENTICATED", "FORBIDDEN", "VALIDATION_ERROR", "ORDER_ACCESS_DENIED",
                    "ORDER_NOT_FOUND", "IDEMPOTENCY_KEY_CONFLICT",
                } else "UNRECOGNIZED"
                results.append(infra.assertion(name + " error code", error, observed))
                assert_error(data, error, response.headers["X-Correlation-Id"])
            if owner:
                check(isinstance(data, dict) and data.get("correlationId") == trace, label + ".bodyCorrelation")
                check(response.headers.get("X-Correlation-Id") == trace, label + ".headerCorrelation")
            elif status == 202 or path.startswith("orders/") and status == 200:
                check(data["correlationId"] == trace == response.headers["X-Correlation-Id"], name)
            return data

    def login(username):
        cookies, http = client(context)
        bootstrap = request(http, "csrf", "auth/csrf", 200)
        check(bootstrap["headerName"] == "X-CSRF-TOKEN", "csrf header")
        before = bootstrap["token"]
        old = next(c.value for c in cookies if c.name == "ROWSESSION")
        request(http, "login", "auth/login", 204, {"username": username, "password": password}, before)
        check(any(c.name == "ROWSESSION" and c.secure and c.value != old for c in cookies), "rotation")
        token = request(http, "new csrf", "auth/csrf", 200)["token"]
        check(token and token != before, "csrf rotation")
        me = request(http, "session", "auth/me", 200)
        check(me["principalId"] == username.replace("h08-", "H08-") and "CUSTOMER" in me["roles"], "session")
        return http, token

    initial = snapshot(env)
    report["before"] = initial
    http, csrf = login("h08-owner")
    body = dict(storeId="STORE-001", paymentMethod="MOCK_BALANCE", paymentConsent=True,
                items=[dict(sku="SKU-001", quantity=report["config"]["quantity"])])
    request(client(context)[1], "anonymous create", "orders", 401, body, error="UNAUTHENTICATED")
    missing = body.copy()
    del missing["paymentConsent"]
    request(http, "no csrf", "orders", 403, body, error="FORBIDDEN")
    for name, invalid in [("missing consent", missing), ("false consent", dict(body, paymentConsent=False)),
                          ("invalid items", dict(body, items=[]))]:
        request(http, name, "orders", 400, invalid, csrf, "VALIDATION_ERROR")
    unchanged_snapshot(env, report, "negative validation", initial)
    created = request(http, "create", "orders", 202, body, csrf)
    oid = created["orderId"]
    check(created.keys() == {"orderId", "status", "createdAt", "expireAt", "correlationId"}
          and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,127}", oid) and created["status"] == "PENDING",
          "accepted")
    assert_create_timestamps(created)
    report.update(order_id=oid, correlation_id=trace)
    committed = snapshot(env)
    assert_create_cardinality(committed["order"])
    identity = env.sql("order_db", """BEGIN READ ONLY;
        SELECT json_build_array(order_id,status,correlation_id,consent_status,payment_consent_reference)
        FROM orders WHERE owner_principal_id='H08-owner'; COMMIT;""").splitlines()
    *stored, consent = json.loads(next(line for line in identity if line.startswith("[")))
    check(stored == [oid, "PENDING", trace, "VERIFIED"], "committed identity")
    report["committed"] = committed
    for service in ("inventory", "payment", "notification"):
        check(committed[service] == initial[service], service)
    path = "orders/" + oid
    obligation = read_obligation(env, oid)
    owner_view = request(http, "owner GET", path, 200, request_trace=trace + "-read")
    assert_order_view(owner_view, created, report["config"]["quantity"], consent, obligation)
    results.append(infra.assertion("owner.obligation.match", True, owner_view["obligationId"] == obligation))
    unchanged_snapshot(env, report, "owner GET", committed)
    report["owner_get"] = "PASS"

    other, _ = login("h08-other")
    request(other, "foreign GET", path, 403, error="ORDER_ACCESS_DENIED")
    unchanged_snapshot(env, report, "foreign GET", committed)
    report["foreign_get"] = "PASS"

    request(client(context)[1], "anonymous GET", path, 401, error="UNAUTHENTICATED")
    missing_id = "H08-MISSING"
    count = env.sql("order_db", "BEGIN READ ONLY; SELECT count(*) FROM orders WHERE order_id='H08-MISSING'; COMMIT;")
    check(count.splitlines()[1] == "0", "absent fixture order")
    request(http, "missing GET", "orders/" + missing_id, 404, error="ORDER_NOT_FOUND")
    unchanged_snapshot(env, report, "anonymous and missing GET", committed)

    check(request(http, "replay", "orders", 202, body, csrf) == created, "replay identity")
    unchanged_snapshot(env, report, "exact replay", committed)
    request(http, "conflict", "orders", 409, dict(body, items=[dict(sku="SKU-001", quantity=5)]),
            csrf, "IDEMPOTENCY_KEY_CONFLICT")
    check(request(http, "owner GET after conflict", path, 200) == owner_view, "owner.final.identity")
    unchanged_snapshot(env, report, "conflict and final owner GET", committed)
    report["after"] = report["snapshots"]["conflict and final owner GET"]
    if "observations" in report:
        report["stage"] = "pending observation"
        report["observations"]["owner_reads"] = h08_observations.poll_owner(
            http, port, created, report["config"]["timeout"], expected_pending=owner_view)
        unchanged_snapshot(env, report, "pending poll", committed)
        h08_observations.checkpoint(env, report, "pending")


class LocalStack(infra.LocalRun):
    def docker(self, *args, **kwargs):
        if args[0] == "start":
            self.owned("container", args[1])
        if args[0] == "exec":
            if "rabbitmq-diagnostics" in args:
                args = ("exec", "--user", "rabbitmq", *args[1:])
            target = next((arg for arg in args if re.fullmatch("[a-f0-9]{64}", arg)), None)
            if target:
                self.owned("container", target)
                state = super().docker("inspect", "-f", "{{.State.Running}}", target)
                if state.stdout.strip() != "true":
                    service = "postgres" if target == self.pg else "rabbit"
                    logs = super().docker("logs", "--tail", "80", target, required=False)
                    cause = next((m for m in ("eacces", "permission denied", "no space left",
                                               "not writable", "invalid permissions", "failed to create")
                                  if m in (logs.stderr + logs.stdout).lower()), "unknown")
                    raise AssertionError(f"{service} exited: {cause}")
        return super().docker(*args, **kwargs)

    def create(self, kind, *args, **kwargs):
        if kind == "container" and args[-1] == infra.POSTGRES:
            # Keep disposable data off the Docker storage layer.
            path = "/var/lib/postgresql/data"
            args = (*args[:-1], "--tmpfs", path + ":size=256m", args[-1])
        return super().create(kind, *args, **kwargs)


@contextmanager
def resources(report):
    stack = ExitStack()
    try:
        yield stack
    finally:
        primary = sys.exc_info()[0]
        try:
            stack.close()
            report["cleanup"] = "complete"
        except BaseException:
            report["cleanup"] = "failed"
            if primary is None:
                raise


def execute(report):
    mode = report["scenario"]
    check(mode in {"plan", "smoke", "contract", "hp1", "hp2"}, "invalid mode")
    cfg = report["config"]
    check(config(cfg["seed"], cfg["timeout"], cfg["target"], cfg.get("queue_capacity")) == cfg, "configuration")
    if mode in BLOCKERS:
        report.update(status="BLOCKED", blocker=BLOCKERS[mode])
        return 2
    report["observation_plan"] = h08_observations.plan(seed_spec(cfg["seed"]), cfg["quantity"])
    if mode == "plan":
        return 0
    timeout = report["config"]["timeout"]
    report["stage"] = "artifacts"
    jars, java = infra.service_jars()
    report["java"] = java
    report["artifacts"] = {}
    for name, jar in jars.items():
        with ZipFile(jar) as archive, jar.open("rb") as stream:
            check(b"Start-Class:" in archive.read("META-INF/MANIFEST.MF"), "boot jar")
            report["artifacts"][name] = file_digest(stream, "sha256").hexdigest()
    report["stage"] = "infra"
    with resources(report) as stack:
        env = LocalStack(report["run_id"], stack)
        report["environment"] = env.start(timeout)
        if "queue_capacity" in cfg:
            report["stage"] = "topology"
            env.topology(cfg["queue_capacity"])
            report["observations"] = {"delivery_ack": "NOT_RUN", "oracles": "NOT_RUN"}
        env.notification_bootstrap()
        # Non-web context exits normally without a listener. Keep only its JVM alive.
        env.notification_credentials = {**env.notification_credentials, "SPRING_MAIN_KEEPALIVE": "true"}
        report["assertions"].extend(env.database_readiness())
        check(report["assertions"] and all(a["passed"] for a in report["assertions"]), "databases")
        processes = []
        for service in ("inventory", "payment", "notification"):
            report["stage"] = service
            processes.append(env.service(service, jars[service], timeout, report["timeline"]))
        report["stage"] = "order"
        order = order_service(env, jars["order"], stack, report)
        processes.append(order[0])
        report["stage"] = "fixture"
        checks = seed_stack(env, report["config"]["seed"])
        report["assertions"].extend(checks)
        check(checks and all(a["passed"] for a in checks), "seed")
        if "observations" in report:
            report["stage"] = "seed observation"
            h08_observations.checkpoint(env, report, "seed")
        if mode == "contract":
            report["stage"] = "https"
            contract(env, order, report)
        for process in processes:
            alive(process)
        report["stage"] = "shutdown"
    report.update(status="PASS", cleanup="complete")
    return 0


def run(mode, cfg):
    report = dict(issue=32, scenario=mode, config=cfg, run_id=uuid4().hex,
                  at=datetime.now(timezone.utc).isoformat(), status="NOT_RUN",
                  baseline=infra.git_value("merge-base", "origin/dev", "HEAD"),
                  sha=infra.git_value("rev-parse", "HEAD"),
                  dirty=bool(infra.git_value("status", "--porcelain")),
                  assertions=[], timeline=[], cleanup="not started",
                  owner_get="NOT_RUN", foreign_get="NOT_RUN",
                  dependencies=BLOCKERS, hp1="BLOCKED", hp2="BLOCKED",
                  scope="isolated HTTP + owner DB" if mode == "contract" else mode,
                  requirements=["AC-01.1", "AC-01.2", "AC-01.4", "AC-12.1"] if mode == "contract" else [])
    try:
        code = execute(report)
    except (Exception, KeyboardInterrupt) as exc:
        code = 130 if isinstance(exc, KeyboardInterrupt) else 2 if isinstance(exc, infra.Blocked) else 1
        report.update(status="BLOCKED" if code == 2 else "FAIL", error=type(exc).__name__)
        if type(exc) is AssertionError and re.fullmatch(r"owner[.][a-zA-Z.]+", str(exc)):
            report["assertion_id"] = str(exc)
        if type(exc) is AssertionError or (type(exc) is RuntimeError and re.fullmatch(
                r"(?:inventory|notification|payment) exited before readiness \(exit -?[0-9]+\)", str(exc))):
            report["diagnostic"] = str(exc)
        if code == 2:
            report["blocker"] = "check Java, service JARs and preloaded Docker images"
    report["finished"] = datetime.now(timezone.utc).isoformat()
    report["exit"] = code
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["plan", "smoke", "contract", "hp1", "hp2"])
    parser.add_argument("--seed", type=int, default=32)
    parser.add_argument("--timeout", type=int, default=90)
    parser.add_argument("--target", choices=["owned-local"], default="owned-local")
    parser.add_argument("--queue-capacity", type=int, help="enable isolated observation with test queue limit in bytes")
    args = parser.parse_args()
    try:
        cfg = config(args.seed, args.timeout, args.target, args.queue_capacity)
    except ValueError:
        parser.error("check seed, timeout or queue capacity")
    signal.signal(signal.SIGTERM, infra.cancel)
    # Standalone CLI only. Use the PG16 variant exercised by Order Testcontainers.
    infra.POSTGRES = "postgres:16-alpine"
    if os.environ.get("JAVA_HOME"):
        infra.BASE_ENV["PATH"] = str(Path(os.environ["JAVA_HOME"]) / "bin") + ":" + infra.BASE_ENV["PATH"]
    result = run(args.mode, cfg)
    print(json.dumps(result, indent=2))
    sys.exit(result["exit"])
