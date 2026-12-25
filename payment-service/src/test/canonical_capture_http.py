"""Payment HTTPS boundary checks for forward_capture_https.py --canonical-http."""
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
from http.client import HTTPSConnection, RemoteDisconnected
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import socket
from threading import Barrier, Event
from time import monotonic, sleep

from forward_gate_https import canonical, quote, require, uid


def report_server_times(folder, samples):
    # Tomcat %F (truncated ms) and %{us}T (us) start at request parsing.
    # Response commit and request completion do not mark client arrival.
    # Wait only after the overlap test, never inside its Gate deadline.
    deadline = monotonic() + 2
    while True:
        rows = {}
        for log in folder.glob("capture-timing*.log"):
            for line in log.read_text(encoding="ascii").splitlines():
                tag, status, commit, elapsed = line.split()
                if tag in samples:
                    require(tag not in rows, "Duplicate server timing")
                    rows[tag] = (int(status), int(commit), int(elapsed) / 1000)
        if rows.keys() == samples.keys():
            break
        require(monotonic() < deadline, "Incomplete Tomcat timing evidence")
        sleep(0.02)
    for tag, (expected, adapter) in samples.items():
        status, commit, elapsed = rows[tag]
        require(status == expected and 0 <= commit <= elapsed, "Invalid Tomcat timing")
        extra = ""
        if adapter is not None:
            # Includes authentication, parsing, logging and serialization before commit.
            require(adapter < commit + 1, "Adapter exceeds server precommit interval")
            extra = f" precommit_minus_adapter_approx_ms={commit-adapter:.3f}"
        print(f"sample={tag} tomcat_to_commit_ms={commit} tomcat_total_ms={elapsed:.3f} "
              f"tomcat_after_commit_upper_ms={elapsed-commit:.3f}{extra}")
    print("pure_reply_transport cap_ms=750 status=NOT_VERIFIED "
          "reason=no independent serialization/transport boundary")


def verify_http(f, port, wire):
    samples = {}
    timing = {
        "SERVER_TOMCAT_ACCESSLOG_ENABLED": "true",
        "SERVER_TOMCAT_ACCESSLOG_DIRECTORY": str(f.folder.resolve()),
        "SERVER_TOMCAT_ACCESSLOG_PREFIX": "capture-timing",
        "SERVER_TOMCAT_ACCESSLOG_BUFFERED": "false",
        "SERVER_TOMCAT_ACCESSLOG_PATTERN": "%{X-Fixture-Sample}i %s %F %{us}T",
    } if f.args.retry_http else {}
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
            **f.payment_options, **timing, "PAYMENT_CAPTURE_HTTP_FIXTURE_COHORT": allowed,
            "LOGGING_LEVEL_PAYMENT_FIXTURE_TIMINGS": "DEBUG",
            "PAYMENT_ATTEMPT_AUTHORITY_ORIGIN": origin, "ORDER_INTERNAL_PAYMENT_TOKEN": f.outbound,
            "PAYMENT_ORDER_GATE_ORIGIN": origin, "SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT": "250",
            "PAYMENT_EVIDENCE_DELIVERY_FIXTURE_ENQUEUE_ENABLED": "true",
            "PAYMENT_EVIDENCE_DELIVERY_FIXTURE_CAPTURE_COHORT": allowed if f.args.retry_http else cohort})

    def request(expected, body=wire, auth=post, path=None, target=None):
        outgoing = headers if path else auth
        adapter = None
        label = ""
        if timing:
            tag = uid()
            outgoing = {**outgoing, "X-Fixture-Sample": tag}
            label = f"sample={tag} "
        conn = HTTPSConnection("127.0.0.1", target or f.payment_port, context=f.tls, timeout=7)
        start = monotonic()
        try:
            plain = socket.create_connection((conn.host, conn.port), timeout=conn.timeout)
            tcp_connected = monotonic()
            conn.sock = conn._context.wrap_socket(plain, server_hostname=conn.host)
            tls_connected = monotonic()
            conn.request("GET" if path else "POST", root + (path or "/captures"),
                         None if path else canonical(body).encode(), outgoing)
            request_written = monotonic()
            response = conn.getresponse()
            headers_received = monotonic()
            raw = response.read()
            end = monotonic()
            if f.args.retry_http and not path and start < getattr(f, "authority_started", 0) < getattr(f, "gate_return", 0) < end:
                # Only one effect request at a time. The overlapping replay has already returned.
                lines = (f.folder / "payment-service.log").read_text(encoding="utf-8", errors="replace").splitlines()
                records = [line.split("fixture_adapter_ns=")[1] for line in lines
                           if "fixture_adapter_ns=" in line and "EFFECT_COMMIT=" in line]
                require(len(records) == (1 if f.mode == "pass" else 2), "Missing unique effect timing")
                elapsed, phases = records[-1].split(" phases_ns=")
                caps = dict(REPLAY=250, AUTHORITY=750, POOL_LOCK=500, GATE=1500, EFFECT_COMMIT=1250)
                actual = {k: int(v)/1e6 for k, v in (pair.split("=") for pair in phases.split(","))}
                adapter = int(elapsed)/1e6
                outside = (end-start)*1000 - adapter
                print(f"phase_ms={actual} adapter_ms={adapter:.3f} non_adapter_http_ms={outside:.3f}")
                require(actual.keys() == caps.keys() and all(0 < actual[k] <= caps[k] for k in caps)
                        and 0 < adapter <= 4250 and 0 <= outside <= 750, "Observed fixture budget exceeded")
            if timing:
                samples[tag] = (response.status, adapter)
            print(f"HTTP {f.mode} status={response.status} {label}total_ms={(end-start)*1000:.3f} "
                  f"tcp_ms={(tcp_connected-start)*1000:.3f} "
                  f"tls_ms={(tls_connected-tcp_connected)*1000:.3f} "
                  f"request_write_ms={(request_written-tls_connected)*1000:.3f} "
                  f"server_to_headers_ms={(headers_received-request_written)*1000:.3f} "
                  f"headers_to_body_ms={(end-headers_received)*1000:.3f}")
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
    if f.args.retry_http:
        verify_retry(f, wire, post, sql, state, restart, request)
        report_server_times(f.folder, samples)
        return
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


def verify_retry(f, first, post, sql, state, restart, request):
    order = first["orderId"]
    first_key = f.capture_key
    second_id = uid()
    allowed = f'{order}:{first["attemptId"]},{order}:{second_id}'
    # Restart with both identities in the HTTP and F02 fixture cohorts.
    restart(allowed)
    sql("UPDATE mock_accounts SET balance=50")
    # Separate cold Order initialization from the measured Payment requests.
    conn = HTTPSConnection("127.0.0.1", f.order_port, context=f.tls, timeout=5)
    try:
        conn.request("GET", "/internal/v1/saga/capture-attempt-authorities/" + first["intentId"],
                     headers={"Authorization": "Bearer " + f.outbound, "X-Correlation-Id": "trace",
                              "X-Command-Id": first["commandId"]})
        binding = conn.getresponse()
        require(binding.status == 200 and json.load(binding)["attemptId"] == first["attemptId"],
                "Order authority preflight failed")
    finally:
        conn.close()
    print("Order authority warm; Payment first POST")
    failed = request(200)

    def check(result, command, key, success):
        require(len(result) == 14 and result["paymentId"] and result["createdAt"]
                and result["idempotencyKey"] == key and all(result[k] == command[k] for k in
                    ("orderId", "attemptId", "obligationId", "commandId", "amount", "currency"))
                and result["status"] == ("SUCCEEDED" if success else "FAILED")
                and result["debitEvidence"] == ("POSTED" if success else "NO_DEBIT")
                and result["retryable"] is (not success)
                and result["reasonCode"] == (None if success else "INSUFFICIENT_BALANCE")
                and (bool(result["capturedAt"]) if success else result["capturedAt"] is None), "Final result")
        stored = sql(f"""SELECT jsonb_build_array(j.response_snapshot,j.target_transaction_id,p.result)
            FROM operation_journal j
            JOIN payment_journal_proof_history p USING(journal_id)
            JOIN payment_evidence_delivery d USING(journal_id)
            WHERE j.idempotency_key={quote(key)} AND p.attempt_id={quote(command['attemptId'])}
            AND p.command_id=j.command_id AND p.intent_id=j.intent_id AND d.state='PENDING'
            AND j.command_id={quote(command['commandId'])} AND j.intent_id={quote(command['intentId'])}
            AND j.request_hash={quote(command['payloadHash'])} AND j.final_status={quote(result['status'])}
            AND p.result->>'debitEvidence'=j.response_snapshot->>'debitEvidence'""")
        snapshot, target, proof = json.loads(stored)
        require(snapshot == result and proof == {k: result[k] for k in
                ("paymentId", "debitEvidence", "retryable")}, "Journal/proof/delivery mismatch")
        require(f.sql(f.order_db, f"""SELECT count(*) FROM gate_invocations
            WHERE intent_id={quote(command['intentId'])} AND target_transaction_id={quote(target)}
            AND generation={command['generation']} AND decision='ACCEPTED'""") == "1", "Gate binding")
        for path in ("/by-idempotency-key/" + key, "/" + result["paymentId"]):
            require(request(200, path=path) == result, "Authoritative query mismatch")

    check(failed, first, first_key, False)
    initial = json.loads(state())
    require([len(rows or []) for rows in initial] == [1, 1, 1, 0, 1, 1, 1] and
            initial[1][0]["owner_principal_id"] == first["ownerPrincipalId"] and
            initial[1][0]["obligation_id"] == first["obligationId"] and
            initial[2][0]["status"] == "FAILED" and initial[2][0]["debit_evidence"] == "NO_DEBIT",
            "Unexpected Payment rows before retry")
    require(sql("SELECT balance::int FROM mock_accounts") == "50" and
            sql("SELECT count(*) FROM payment_ledger") == "0" and
            sql("SELECT count(*) FROM payment_obligations WHERE successful_attempt_id IS NULL") == "1",
            "Failed Attempt debited")
    # Seed the next committed SEND only after observing the durable retryable result.
    saga = f.sql(f.order_db, f"SELECT saga_id FROM sagas WHERE order_id={quote(order)}")
    f.sql(f.order_db, f"""UPDATE payment_attempts SET status='FAILED',retryable=true,
        payment_id={quote(failed['paymentId'])},reason_code='INSUFFICIENT_BALANCE',final_at=now()
        WHERE attempt_id={quote(first['attemptId'])}""")
    f.intent_id = uid()
    f.seed_send(order, first["obligationId"], saga, first["claimToken"], uid(), second_id, 2, 2)
    second = f.current_wire = json.loads(f.request.read_text(encoding="utf-8"))
    auth = dict(post, **{"X-Command-Id": second["commandId"], "Idempotency-Key": f.capture_key})
    sql("UPDATE mock_accounts SET balance=175")
    f.entered, f.release = Event(), Event()
    f.mode = "second-attempt"
    with ThreadPoolExecutor(1) as pool:
        future = pool.submit(request, 200, second, auth)
        try:
            require(f.entered.wait(4), "Second Attempt did not reach Gate")
            require(request(200) == failed, "Historical failure changed during retry")
        finally:
            f.release.set()
        success = future.result()
    check(success, second, f.capture_key, True)
    check(failed, first, first_key, False)
    saved = state()
    require([len(rows) for rows in json.loads(saved)] == [1, 1, 2, 1, 2, 2, 2] and
            sql("SELECT balance::int FROM mock_accounts") == "75" and
            sql("SELECT attempt_id FROM payment_ledger WHERE direction='DEBIT'") == second_id and
            sql("SELECT successful_attempt_id FROM payment_obligations") == second_id, "Duplicate debit")
    require(request(200, second, auth) == success and request(200) == failed and saved == state()
            and f.authority_calls == f.real_authority_reads == f.gate_calls == 2, "Replay side effect")
    print("PASS retry: two committed SENDs, overlapping replay, one debit, two proofs and deliveries")
