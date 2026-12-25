"""Opt-in Order crash between two lost first receipts and both sender recoveries."""
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import traceback
from types import SimpleNamespace
from uuid import UUID
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[3]
sys.path[:0] = [str(ROOT / f"{name}-service/src/test") for name in ("inventory", "payment")]
from inventory_evidence_order_https import DeliveryFixture, canonical, require
from forward_gate_https import quote
from payment_evidence_order_https import PaymentDeliveryFixture


def phase(label):
    with open(sys.argv[4], "a", encoding="utf-8") as stream:
        print(label, file=stream)


class Driver:
    def sql(self, database, query):
        # Only the external fixture driver can inspect more than one database.
        out = subprocess.run(["docker", "exec", "-i", self.args.container, "psql", "-XqAt",
                              "-v", "ON_ERROR_STOP=1", "-U", self.args.pg_user, "-d", database],
                             input=query, capture_output=True, text=True, timeout=15, check=True)
        if query.startswith("CREATE DATABASE "):
            self.created_databases.append(query.split()[-1])
        return out.stdout.strip()

    def pump(self, method, previous=None):
        suite = self.service.title() + "EvidenceOrderHttpsIT"
        reports = ROOT / f"{self.service}-service/target/surefire-reports"
        xml = reports / f"TEST-com.example.orderworkflow.{self.service}.service.{suite}.xml"
        prior = xml.stat().st_mtime_ns if xml.exists() else None
        phase("Running " + suite + "." + method)
        pid = super().pump(method, previous)
        result = ET.parse(xml).getroot()
        require(xml.stat().st_mtime_ns != prior and result.find("testcase").get("name") == method
                and [result.get(k) for k in ("tests", "failures", "errors", "skipped")] == ["1", "0", "0", "0"],
                "Expected one fresh successful owner test")
        phase("PASS " + method)
        return pid


class Payment(Driver, PaymentDeliveryFixture):
    service = "payment"


class Inventory(Driver, DeliveryFixture):
    service = "inventory"

    def boot(self, service, database, port, options):
        if service == "order-service":
            pay = self.payment
            pay.order_db, pay.order_port, pay.tls = database, port, self.tls
            pay.sql("postgres", f"CREATE DATABASE {pay.payment_db}")
            pay.proxy = pay.proxy_server(self.folder / "cert.pem", self.folder / "key.pem")
            tls = {k: v for k, v in options.items() if k.startswith("SERVER_SSL_")}
            pay.boot("payment-service", pay.payment_db, pay.payment_port,
                     dict(tls, PAYMENT_INTERNAL_ORDER_TOKEN=pay.inbound))
            options = dict(options, SPRING_PROFILES_ACTIVE="f01-experimental",
                           ORDER_INTERNAL_PAYMENT_TOKEN=pay.outbound,
                           ORDER_EVIDENCE_PAYMENT_PROOF_URL=f"https://127.0.0.1:{pay.proxy.server_port}",
                           ORDER_EVIDENCE_PAYMENT_PROOF_TOKEN=pay.inbound)
            self.receiver = (service, database, port, options)
        super().boot(service, database, port, options)
        if service == "order-service":
            self.order_process = self.processes[-1]

    def restart_order(self):
        old = self.order_process
        require(old.poll() is None, "Order exited early")
        old.kill()
        old.wait(timeout=10)
        super().boot(*self.receiver)
        require(self.processes[-1].pid != old.pid, "Expected replacement Order JVM")

    def evidence(self):
        return json.loads(self.sql(self.order_db, """
            SELECT jsonb_agg(to_jsonb(v) ORDER BY evidence_id) FROM verified_evidence v
            """))


class ObserveLookup:
    """Sample Order while its HTTP client waits at the real B0 relay."""
    def __init__(self, inv):
        self.inv = inv
        self.observations = []

    def wait(self, timeout):
        self.observations.append(self.inv.sql(self.inv.order_db, """
            SELECT count(*) > 0 AND bool_and(xact_start IS NULL)
            FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid()
              AND backend_type='client backend'
            """))


def first_receipt(owner, operation):
    callback, post = owner.events
    require(callback[:2] == ("B0", 200) and post[:2] == ("POST", 202) and post[4], "First receipt loss")
    body = json.loads(post[3])
    proof = callback[2]
    fields = set("evidenceId sourceService orderId intentId operation commandId attemptId resourceId status "
                 "reasonCode amount currency resourceVersion observedAt commandPayloadHash evidenceHash".split())
    require(set(body) == fields and body == {k: proof[k] for k in fields}
            and body["operation"] == operation and body["sourceService"] == owner.service + "-service",
            "Exact B0 projection")
    preimage = canonical({k: v for k, v in body.items() if k != "evidenceHash"})
    require(hashlib.sha256(preimage.encode()).hexdigest() == body["evidenceHash"], "Immutable hash")
    receipt = post[2]
    require(receipt["disposition"] == "ACCEPTED" and receipt["evidenceId"] == body["evidenceId"],
            "Initial acceptance")
    return body, receipt["receivedAt"]


def verify_storage(rows, body, received, proof, storage_id):
    # V011 scopes the public ID by source. Order generates a separate UUID for its local PK.
    require(proof["evidence_id"] == body["evidenceId"] and proof["intent_id"] == body["intentId"],
            "Owner proof identity")
    matches = [r for r in rows if r["payload"].get("_envelope") == body]
    require(len(matches) == 1, "Expected exactly one stored envelope")
    row = matches[0]
    require(row["order_id"] == body["orderId"] and row["source_service"] == body["sourceService"]
            and row["intent_id"] == body["intentId"] and row["evidence_id"] == storage_id
            and row["payload"]["_envelope"]["evidenceId"] == body["evidenceId"], "Order evidence identity")
    require(row["evidence_hash"] == body["evidenceHash"]
            and datetime.fromisoformat(row["received_at"].replace("Z", "+00:00"))
            == datetime.fromisoformat(received.replace("Z", "+00:00")), "Stored envelope or timestamp")


def check_identifiers(owner, rows, body, received):
    database = owner.inventory_db if owner.service == "inventory" else owner.payment_db
    # The isolated cohort contains exactly one proof per owner.
    proof = json.loads(owner.sql(database, f"""
        SELECT json_build_object('intent_id', intent_id, 'evidence_id', evidence_id)
        FROM {owner.service}_journal_proof_history
        """))
    # Resolve the internal PK independently through the same wire key as Order intake.
    storage_id = owner.sql(owner.order_db, f"""
        SELECT evidence_id FROM verified_evidence
        WHERE source_service={quote(body["sourceService"])}
          AND payload -> '_envelope' ->> 'evidenceId'={quote(body["evidenceId"])}
        """)
    UUID(storage_id)
    verify_storage(rows, body, received, proof, storage_id)
    # Corrupt one field at a time in memory, preserving the original envelope, hash and time.
    for column in ("order_id", "evidence_id", "owner_evidence_id"):
        altered = [dict(row) for row in rows]
        altered_proof = dict(proof)
        if column == "owner_evidence_id":
            altered_proof["evidence_id"] = "wrong-wire-id"
        else:
            next(row for row in altered if row["evidence_id"] == storage_id)[column] = "wrong-id"
        try:
            verify_storage(altered, body, received, altered_proof, storage_id)
        except AssertionError:
            continue
        raise AssertionError("Mismatched persisted identifier accepted")
    phase("PASS " + owner.service + " storage identity and three isolated mismatches")


def reject(owner, body, expected_status, expected_code):
    headers = {"Authorization": "Bearer " + owner.outbound, "Content-Type": "application/json",
               "X-Command-Id": body["commandId"], "X-Correlation-Id": "trace",
               "Idempotency-Key": f'evidence:{body["sourceService"]}:{body["operation"]}:{body["evidenceId"]}:v1'}
    path = f"https://localhost:{owner.order_port}/internal/v1/saga/evidence"
    try:
        with urlopen(Request(path, canonical(body).encode(), headers), context=owner.tls, timeout=5):
            raise AssertionError("Accepted conflicting replay")
    except HTTPError as error:
        with error:
            phase(f"Negative POST expected {expected_status}, observed {error.code}")
            require(error.code == expected_status and json.load(error)["error"]["code"] == expected_code,
                    "Expected rejection before proof lookup")


def verify(inv, pay):
    inv.seed()
    inv.reserve()
    pay.seed_delivery(2)
    # Both effects already passed Gate. Model the post-lease state without issuing a new dispatch.
    require(inv.sql(inv.order_db, """
        WITH advanced AS (UPDATE sagas SET generation=8, claim_token=NULL, claimed_at=NULL, lease_until=NULL
          WHERE order_id IN ('ORD-1','ORD-2') AND generation=7 RETURNING saga_id)
        SELECT count(*) FROM advanced
        """) == "2", "Expected two stale dispatch generations")
    inv.events.clear()
    pay.events.clear()
    seed = inv.evidence()
    require(len(seed) == 1, "Only Payment fixture Reserve prerequisite expected")

    def authority():
        return inv.order_authority_snapshot(), inv.snapshot(), pay.capture_snapshot()

    before = authority()
    probe = ObserveLookup(inv)
    inv.callback_barrier = probe
    inv.drop_post = pay.drop_receipt = True
    inventory_pid = inv.pump("persistsGetAfterLostPostReceipt")
    inv.callback_barrier = None
    require(probe.observations == ["t"], "Order transaction open during B0")
    reserve, reserve_at = first_receipt(inv, "RESERVE")
    first = inv.evidence()
    require(len(first) == 2 and seed[0] in first and authority() == before, "First delivery changed authority")
    check_identifiers(inv, first, reserve, reserve_at)
    # The Payment relay uses its port marker when a B0 observation hook is attached.
    # Keep the target on the running Payment Boot JAR.
    (pay.folder / "concurrent-b0.port").write_text(str(pay.payment_port), encoding="utf-8")
    pay.callback_barrier = probe
    payment_pid = pay.pump("stopsBeforePersistingLostReceipt")
    pay.callback_barrier = None
    require(probe.observations == ["t", "t"], "Expected both B0 lookups outside transactions")
    capture, capture_at = first_receipt(pay, "CAPTURE")
    committed = inv.evidence()
    require(len(committed) == 3 and all(row in committed for row in first), "Evidence overwritten")

    check_identifiers(pay, committed, capture, capture_at)

    def unchanged():
        require(inv.evidence() == committed and authority() == before, "Durable state changed")

    unchanged()
    phase("Both initial ACCEPTED replies lost, terminating Order")
    inv.restart_order()
    unchanged()
    for owner, other, body in ((inv, pay, reserve), (pay, inv, capture)):
        reject(other, body, 403, "FORBIDDEN")
        unchanged()
        altered = dict(body, resourceVersion=body["resourceVersion"] + 1)
        reject(owner, altered, 400, "INVALID_PAYLOAD_HASH")
        unchanged()
        del altered["evidenceHash"]
        altered["evidenceHash"] = hashlib.sha256(canonical(altered).encode()).hexdigest()
        reject(owner, altered, 409, "IDEMPOTENCY_KEY_CONFLICT")
        unchanged()
    pay.pump("reclaimsPostInNewJvm", payment_pid)
    replay = pay.events[-1]
    require(len(pay.events) == 3 and replay[:2] == ("POST", 202) and replay[3] == pay.events[1][3]
            and replay[2]["disposition"] == "DUPLICATE" and replay[2]["receivedAt"] == capture_at
            and replay[2]["evidenceId"] == capture["evidenceId"], "Payment replay after Order crash")
    unchanged()
    inv.pump("completesPersistedGetInNewJvm", inventory_pid)
    lookup = inv.events[-1]
    require(len(inv.events) == 3 and lookup[:2] == ("GET", 200) and lookup[2]["evidence"] == reserve
            and lookup[2]["receivedAt"] == reserve_at, "Inventory confirmation after Order crash")
    unchanged()
    phase("PASS receiver restart, conflict fencing, exact receipts and authority")


def main():
    os.chdir(ROOT)
    args = SimpleNamespace(container=sys.argv[1], pg_port=int(sys.argv[2]), pg_user=sys.argv[3],
                           integrated_authority=True, openssl="openssl", maven_repo=None)
    with tempfile.TemporaryDirectory() as folder:
        inv, pay = Inventory(args, Path(folder)), Payment(args, Path(folder))
        inv.payment = pay
        try:
            inv.start()
            verify(inv, pay)
        finally:
            try:
                pay.close()
            finally:
                inv.close()
        require(inv.sql("postgres", "SELECT count(*) FROM pg_database WHERE datname LIKE 'gate_%'") == "0",
                "Fixture database leak")
        phase("PASS database cleanup")


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        for frame in traceback.extract_tb(failure.__traceback__):
            phase(f"{Path(frame.filename).name} {frame.name} {frame.lineno}")
        phase(type(failure).__name__)
        sys.exit(1)
