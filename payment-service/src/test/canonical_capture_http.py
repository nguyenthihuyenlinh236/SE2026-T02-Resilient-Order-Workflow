"""Payment HTTPS boundary checks for forward_capture_https.py --canonical-http."""
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
from http.client import HTTPSConnection, RemoteDisconnected
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from threading import Barrier
from time import monotonic

from forward_gate_https import canonical, quote, require, uid


def verify_http(f, port, wire):
    root = "/internal/v1/payments"
    origin = f"https://127.0.0.1:{port}"
    cohort = f'{wire["orderId"]}:{wire["attemptId"]}'
    headers = {"Authorization": "Bearer " + f.inbound, "X-Correlation-Id": "trace"}
    post = dict(headers, **{"Content-Type": "application/json", "X-Command-Id": wire["commandId"],
                            "Idempotency-Key": f.capture_key})

    def sql(query):
        return f.sql(f.payment_db, query)

    def state():
        tables = ("mock_accounts", "payment_obligations", "payment_attempts", "payment_ledger",
                  "operation_journal", "payment_journal_proof_history", "payment_evidence_delivery")
        return sql("SELECT jsonb_build_array(" + ",".join(
            f"(SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)) FROM {table} t)" for table in tables) + ")")

    def restart(allowed):
        previous = f.processes[-1]
        require(previous.poll() is None, "Payment exited early")
        previous.terminate()
        previous.wait(timeout=15)
        f.boot("payment-service", f.payment_db, f.payment_port, {
            **f.payment_options, "PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT": allowed,
            "PAYMENT_ATTEMPT_AUTHORITY_ORIGIN": origin, "ORDER_INTERNAL_PAYMENT_TOKEN": f.outbound,
            "PAYMENT_ORDER_GATE_ORIGIN": origin, "SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT": "250",
            "PAYMENT_EVIDENCE_DELIVERY_FIXTURE_ENQUEUE_ENABLED": "true",
            "PAYMENT_EVIDENCE_DELIVERY_FIXTURE_CAPTURE_COHORT": cohort})

    def request(expected, body=wire, auth=post, path=None, target=None):
        conn = HTTPSConnection("127.0.0.1", target or f.payment_port, context=f.tls, timeout=7)
        start = monotonic()
        try:
            conn.request("GET" if path else "POST", root + (path or "/captures"),
                         None if path else canonical(body).encode(), headers if path else auth)
            response = conn.getresponse()
            first = monotonic()
            raw = response.read()
            end = monotonic()
            print(f"HTTP {f.mode} status={response.status} total_ms={(end-start)*1000:.3f} "
                  f"headers_to_body_ms={(end-first)*1000:.3f}")
            require(response.status == expected, f"Expected {expected}, got {response.status}")
            result = json.loads(raw)
            if expected != 200:
                require(result.get("status") not in ("UNKNOWN", "FAILED"), "Invented Capture result")
            return result
        finally:
            conn.close()

    # Fresh disposable database only. No runtime cutover endpoint.
    sql("UPDATE payment_write_mode SET mode='CANONICAL' WHERE singleton;"
        "INSERT INTO mock_accounts VALUES ('ACCT-1','owner','VND',175,0)")
    before = state()
    request(503)
    restart("OTHER:" + wire["attemptId"])
    request(503)
    restart(cohort)
    request(401, auth={k: v for k, v in post.items() if k != "Authorization"})
    request(400, dict(wire, payloadHash="0"*64))
    require(state() == before and f.authority_calls == f.gate_calls == 0, "Preflight leaked effect")
    f.mode = "authority-timeout"
    request(503)
    require(f.authority_calls == 1 and not f.gate_calls and state() == before, "Authority timeout path")
    f.mode = "pass"
    for change in (dict(generation=6), dict(claimToken=uid())):
        request(409, dict(wire, **change))
        require(state() == before, "Stale request mutated Payment")
    for table, column, invalid in (("orders", "expire_at", "created_at + interval '1 millisecond'"),
                                   ("sagas", "branch", "'FAILURE'")):
        predicate = " WHERE order_id=" + quote(wire["orderId"])
        saved = f.sql(f.order_db, f"SELECT {column} FROM {table}" + predicate)
        update = f"UPDATE {table} SET {column}="
        f.sql(f.order_db, update + invalid + predicate)
        try:
            request(409)
            require(state() == before, "Closed forward path mutated Payment")
        finally:
            f.sql(f.order_db, update + quote(saved) + predicate)
    require(any(d["decision"] == "DENIED" for _, d in f.decisions), "Missing live Gate denial")
    for f.mode in ("timeout", "drop"):
        calls = f.gate_calls
        request(503)
        require(f.gate_calls == calls + 1 and state() == before, "Gate rollback")
    require(f.decisions[-1][1]["decision"] == "ACCEPTED", "Expected lost ACCEPTED")

    class DropReply(BaseHTTPRequestHandler):
        def do_POST(self):
            require(self.rfile.read(int(self.headers["Content-Length"])) == canonical(wire).encode(),
                    "Wrong request at fault proxy")
            self.server.committed = request(200)
            self.close_connection = True  # No HTTP status or bytes returned to caller.

    f.mode = "race"
    f.overlap = Barrier(2)
    calls = f.authority_calls, f.gate_calls
    with HTTPServer(("127.0.0.1", 0), DropReply) as proxy, ThreadPoolExecutor(3) as pool:
        import ssl
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(f.folder / "cert.pem", f.folder / "key.pem")
        proxy.socket = ctx.wrap_socket(proxy.socket, server_side=True)
        proxy.timeout = 8
        server = pool.submit(proxy.handle_request)
        lost = pool.submit(request, 200, target=proxy.server_port)
        result = request(200)
        try:
            lost.result()
            raise AssertionError("Capture reply escaped proxy")
        except RemoteDisconnected:
            pass
        server.result()
        require(proxy.committed == result, "Concurrent results differ")
    require((f.authority_calls, f.gate_calls) == (calls[0]+2, calls[1]+1), "Race calls")
    require(set(result) == set("paymentId attemptId obligationId orderId commandId status amount currency "
                               "idempotencyKey reasonCode debitEvidence retryable createdAt capturedAt".split())
            and result["status"] == "SUCCEEDED" and result["debitEvidence"] == "POSTED"
            and result["idempotencyKey"] == f.capture_key and all(result[k] == wire[k] for k in
                ("orderId", "attemptId", "obligationId", "commandId", "amount", "currency")), "Snapshot")
    committed = state()
    require(all(len(rows) == 1 for rows in json.loads(committed)), "Expected one row per table")
    require(sql("SELECT balance::int FROM mock_accounts") == "75" and
            json.loads(sql("SELECT response_snapshot FROM operation_journal")) == result and
            sql("SELECT count(*) FROM operation_journal JOIN payment_journal_proof_history USING(journal_id) "
                "JOIN payment_evidence_delivery USING(journal_id) WHERE state='PENDING'") == "1", "Atomic result")
    calls = f.authority_calls, f.gate_calls
    f.mode = "authority-timeout"
    for allowed in (cohort, "", "OTHER:" + wire["attemptId"]):
        restart(allowed)
        for path in ("/by-idempotency-key/" + f.capture_key, "/" + result["paymentId"]):
            require(request(200, path=path) == result, "Restart query")
        require(request(200) == result, "Restart replay")
        for field, value, code in (("amount", "101.00", 409), ("ownerPrincipalId", "other", 404)):
            changed = dict(wire, **{field: value})
            payload = {k: v for k, v in changed.items()
                       if k not in ("generation", "claimToken", "correlationId", "payloadHash")}
            changed["payloadHash"] = sha256(canonical(dict(payload, operation="CAPTURE")).encode()).hexdigest()
            request(code, changed)
        require(state() == committed and calls == (f.authority_calls, f.gate_calls), "Replay side effects")
    print("PASS canonical Capture HTTPS: authority, Gate rollback, concurrent loss, restart, replay, F02")
