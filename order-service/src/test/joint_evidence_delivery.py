"""One real Order intake, two real proof endpoints and the #160 / #152 sender JVMs."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from threading import Barrier
from types import SimpleNamespace
from urllib.error import HTTPError
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[3]
sys.path[:0] = [str(ROOT / service / "src/test") for service in ("inventory-service", "payment-service")]
from forward_gate_https import Fixture, canonical, require
from inventory_evidence_order_https import DeliveryFixture
from payment_evidence_order_https import PaymentDeliveryFixture


def report(*parts):
    with open(sys.argv[4], "a", encoding="utf-8") as output:
        print(*parts, file=output)


class ContainerSql:
    """Only the test driver can inspect all databases. Keep SQL and snapshots off the command line."""
    def pump(self, method, previous=None):
        # Each owner invocation must execute its selected method, never a skipped profile.
        service = "payment" if isinstance(self, Payment) else "inventory"
        suite = service.capitalize() + "EvidenceOrderHttpsIT"
        directory = ROOT / (service + "-service") / "target/surefire-reports"
        xml = directory / f"TEST-com.example.orderworkflow.{service}.service.{suite}.xml"
        prior = xml.stat().st_mtime_ns if xml.exists() else None
        pid = super().pump(method, previous)
        require(xml.stat().st_mtime_ns != prior, "Missing fresh owner report")
        result = ET.parse(xml).getroot()
        require([result.get(k) for k in ("tests", "failures", "errors", "skipped")] == ["1", "0", "0", "0"]
                and result.find("testcase").get("name") == method, "Missing owner execution")
        report("PASS", suite, method)
        return pid

    def sql(self, database, query):
        result = subprocess.run(["docker", "exec", "-i", self.args.container, "psql", "-XqAt",
                                 "-v", "ON_ERROR_STOP=1", "-U", self.args.pg_user, "-d", database],
                                input=query, text=True, capture_output=True, check=True, timeout=15)
        if query.startswith("CREATE DATABASE "):
            self.created_databases.append(query.split()[-1])
        return result.stdout.strip()


class Payment(ContainerSql, PaymentDeliveryFixture):
    pass


class Inventory(ContainerSql, DeliveryFixture):
    def boot(self, service, database, port, options):
        if service == "order-service":
            pay = self.payment
            pay.order_db, pay.order_port, pay.tls = database, port, self.tls
            pay.sql("postgres", f"CREATE DATABASE {pay.payment_db}")
            pay.proxy = pay.proxy_server(self.folder / "cert.pem", self.folder / "key.pem")
            tls = {k: v for k, v in options.items() if k.startswith("SERVER_SSL_")}
            pay.boot("payment-service", pay.payment_db, pay.payment_port,
                     dict(tls, PAYMENT_INTERNAL_ORDER_TOKEN=pay.inbound))
            options.update(SPRING_PROFILES_ACTIVE="f01-experimental",
                           ORDER_INTERNAL_PAYMENT_TOKEN=pay.outbound,
                           ORDER_EVIDENCE_PAYMENT_PROOF_URL=f"https://127.0.0.1:{pay.proxy.server_port}",
                           ORDER_EVIDENCE_PAYMENT_PROOF_TOKEN=pay.inbound)
            super().boot(service, database, port, options)
            return

        # #160 normally routes Gate and B0 through the same proxy. Use the original
        # forward fixture's fault relay for Gate only, preserving #160's boot options.
        delivery_proxy = self.proxy
        self.gate = Fixture.proxy_server(self, self.folder / "cert.pem", self.folder / "key.pem")
        try:
            self.proxy = self.gate
            super().boot(service, database, port, options)
        finally:
            self.proxy = delivery_proxy

    def close(self):
        try:
            if hasattr(self, "gate"):
                self.gate.shutdown()
                self.gate.server_close()
        finally:
            super().close()


def envelope(owner, command, operation, key, port):
    path = (f'/internal/v1/journal-proofs/{command["intentId"]}/versions/1'
            f'?operation={operation}&commandId={command["commandId"]}')
    req = Request(f"https://localhost:{port}{path}", headers={
        "Authorization": f"Bearer {owner.inbound}", "X-Correlation-Id": command["correlationId"]})
    with urlopen(req, context=owner.tls, timeout=5) as response:
        proof = json.load(response)
    require(proof.pop("commandKey") == key and proof.pop("result") is not None
            and proof.pop("closure") is None and proof.pop("tombstone") is None, "Owner proof shape")
    fields = set("evidenceId sourceService orderId intentId operation commandId attemptId resourceId status "
                 "reasonCode amount currency resourceVersion observedAt commandPayloadHash evidenceHash".split())
    source = "inventory-service" if operation == "RESERVE" else "payment-service"
    require(set(proof) == fields and proof["sourceService"] == source and proof["operation"] == operation
            and all(proof[k] == command[k] for k in ("orderId", "intentId", "commandId"))
            and proof["commandPayloadHash"] == command["payloadHash"], "Proof binding")
    preimage = {k: v for k, v in proof.items() if k != "evidenceHash"}
    require(hashlib.sha256(canonical(preimage).encode()).hexdigest() == proof["evidenceHash"], "Evidence hash")
    return proof


def intake(owner, body, post=True):
    path = f"https://localhost:{owner.order_port}/internal/v1/saga/evidence"
    headers = {"Authorization": f"Bearer {owner.outbound}", "X-Correlation-Id": "trace"}
    if post:
        key = f'evidence:{body["sourceService"]}:{body["operation"]}:{body["evidenceId"]}:v1'
        headers.update({"X-Command-Id": body["commandId"], "Content-Type": "application/json",
                        "Idempotency-Key": key})
        request = Request(path, canonical(body).encode(), headers)
    else:
        request = Request(path + "/" + body["evidenceId"], headers=headers)
    try:
        with urlopen(request, context=owner.tls, timeout=5) as response:
            return response.status, json.load(response)
    except HTTPError as error:
        with error:
            return error.code, json.load(error)


class HoldInventory:
    """Use the existing relay's bounded B0 wait. Never delay either sender's lease."""
    def __init__(self):
        self.arrived = Barrier(3)
        self.release = Barrier(3)

    def wait(self, timeout):
        self.arrived.wait(timeout)
        self.release.wait(timeout)


def concurrent_intake(inv, pay, reserve, capture):
    # Test driver submits exact projections before the actual senders run.
    hold = HoldInventory()
    inv.callback_barrier = hold
    with ThreadPoolExecutor(max_workers=4) as pool:
        pending = [pool.submit(intake, inv, reserve) for _ in range(2)]
        try:
            hold.arrived.wait(5)
            overflow = pool.submit(intake, inv, reserve)
            other = pool.submit(intake, pay, capture)
            require(overflow.result(5)[0] == 503, "Inventory overflow must fail closed")
            status, receipt = other.result(5)
            require(status == 202 and receipt["disposition"] == "ACCEPTED", "Payment starved")
            require(not any(f.done() for f in pending), "Inventory did not overlap Payment")
        finally:
            hold.release.wait(5)
            inv.callback_barrier = None
        responses = [f.result(5) for f in pending]
    require(all(code == 202 for code, _ in responses)
            and sorted(r["disposition"] for _, r in responses) == ["ACCEPTED", "DUPLICATE"]
            and responses[0][1]["receivedAt"] == responses[1][1]["receivedAt"], "Inventory race")
    return responses[0][1]["receivedAt"], receipt["receivedAt"]


def reserve_after_lost_gate(inv, pay):
    key = f"reserve:{inv.order}:v1"
    command = inv.intent("RESERVE", {"reservationId": inv.reservation, "storeId": "STORE",
                                     "items": [{"sku": "SKU", "quantity": 3}]}, key)
    before = inv.snapshot()
    inv.mode = "drop"
    status, _ = inv.post("/internal/v1/reservations", key, command)
    inv.mode = "pass"
    require(status == 503 and len(inv.decisions) == 1, "Expected one lost Gate decision")
    code, decision = inv.decisions[0]
    require(code == 200 and decision["decision"] == "ACCEPTED", "Missing durable acceptance")
    authority = inv.order_authority_snapshot()
    url = f'https://localhost:{inv.order_port}/internal/v1/saga/gate-invocations/{decision["invocationId"]}'
    for caller, expected in ((inv, 200), (pay, 404)):
        request = Request(url, headers={"Authorization": f"Bearer {caller.outbound}", "X-Correlation-Id": "trace"})
        try:
            with urlopen(request, context=inv.tls, timeout=5) as response:
                require(expected == response.status and json.load(response) == decision, "Decision changed")
        except HTTPError as error:
            with error:
                require(expected == 404 and error.code == 404, "Wrong Gate visibility")
    require(inv.order_authority_snapshot() == authority and inv.snapshot() == before
            and inv.sql(inv.inventory_db, "SELECT count(*) FROM inventory_evidence_delivery") == "0",
            "Query or lost Gate changed state")
    status, result = inv.post("/internal/v1/reservations", key, command)
    require(status == 200 and result["status"] == "RESERVED" and len(inv.decisions) == 2,
            "Reserve retry missing")
    second = inv.decisions[1][1]
    require(second["decision"] == "ACCEPTED" and second["generation"] == decision["generation"]
            and second["invocationId"] != decision["invocationId"] and second["decisionId"] != decision["decisionId"]
            and inv.sql(inv.order_db, "SELECT count(DISTINCT target_transaction_id) FROM gate_invocations "
                        "WHERE decision='ACCEPTED'") == "2"
            and inv.sql(inv.inventory_db, "SELECT count(*) FROM inventory_evidence_delivery") == "1",
            "Retry must use a fresh invocation and enqueue once")
    report("PASS lost ACCEPTED, rollback, exact GET, peer 404, fresh transaction and one delivery")
    return command


def verify(inv, pay):
    inv.seed()
    command = reserve_after_lost_gate(inv, pay)
    pay.seed_delivery(2)  # #152's isolated ORD-2 with seeded Reserve prerequisite
    capture_command = json.loads(pay.request.read_text(encoding="utf-8"))
    reserve = envelope(inv, command, "RESERVE", "reserve:ORD-1:v1", inv.inventory_port)
    capture = envelope(pay, capture_command, "CAPTURE", pay.capture_key, pay.payment_port)
    report("PASS real Reserve and isolated Capture adapter, immutable proof projections")

    def authority():
        return inv.order_authority_snapshot(), inv.snapshot(), pay.capture_snapshot()

    def evidence():
        return inv.sql(inv.order_db, "SELECT jsonb_agg(to_jsonb(e) ORDER BY evidence_id) FROM verified_evidence e")

    original = authority()
    seed = json.loads(evidence())
    itime, ptime = concurrent_intake(inv, pay, reserve, capture)
    committed = evidence()
    rows = json.loads(committed)
    require(len(rows) == len(seed) + 2 and all(row in rows for row in seed), "Unexpected Evidence mutation")
    require(authority() == original, "Authority changed on intake")
    report("PASS two Inventory B0 held, overflow 503, Payment accepted, one Inventory duplicate")

    for owner, peer, body, received in ((inv, pay, reserve, itime), (pay, inv, capture, ptime)):
        status, response = intake(owner, body, False)
        require(status == 200 and response["evidence"] == body and response["receivedAt"] == received,
                "Same-source lookup mismatch")
        require(intake(peer, body, False)[0] == 404, "Cross-source disclosure")
    require(evidence() == committed and authority() == original, "Read changed state")
    inv.drop_post = pay.drop_receipt = True
    ipid = inv.pump("persistsGetAfterLostPostReceipt")
    ppid = pay.pump("stopsBeforePersistingLostReceipt")
    require(evidence() == committed and authority() == original, "Dropped receipt changed state")
    inv.pump("completesPersistedGetInNewJvm", ipid)
    pay.pump("reclaimsPostInNewJvm", ppid)
    for owner, body, received, actions, count in (
            (inv, reserve, itime, ["POST", "GET"], 2), (pay, capture, ptime, ["POST", "POST"], 1)):
        lookups = [e for e in owner.events if e[0] == "B0"]
        require(len(lookups) == count and all(e[1] == 200 for e in lookups), "Unexpected B0 lookup")
        events = [e for e in owner.events if e[0] in ("POST", "GET")]
        require([e[0] for e in events] == actions and [e[4] for e in events] == [True, False], "Restart sequence")
        for kind, code, reply, wire, _, _ in events:
            require(reply["receivedAt"] == received, "Receipt timestamp changed")
            if kind == "POST":
                require(code == 202 and json.loads(wire) == body and reply["disposition"] == "DUPLICATE"
                        and reply["evidenceId"] == body["evidenceId"], "Real sender mismatch")
            else:
                require(code == 200 and reply["evidence"] == body, "GET confirmation mismatch")
    require(evidence() == committed and authority() == original, "Restart changed immutable state")
    report("PASS mixed restart Inventory GET / Payment POST, no extra B0, exact state")


def main():
    os.chdir(ROOT)
    args = SimpleNamespace(container=sys.argv[1], pg_port=int(sys.argv[2]), pg_user=sys.argv[3],
                           openssl="openssl", maven_repo=None, integrated_authority=True)
    with tempfile.TemporaryDirectory() as tmp:
        inv, pay = Inventory(args, Path(tmp)), Payment(args, Path(tmp))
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
                "Fixture databases remain")
        report("PASS databases removed")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        import traceback
        # SQL, request and owner exceptions may include credentials. Report locations only.
        for frame in traceback.extract_tb(error.__traceback__):
            report(Path(frame.filename).name, frame.name, frame.lineno)
        report("Joint fixture failure", type(error).__name__)
        sys.exit(1)
