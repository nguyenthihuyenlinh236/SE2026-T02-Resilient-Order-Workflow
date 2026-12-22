"""Isolated #56 Closure HTTPS integration against real Order and Payment Boot jars.

Requires PostgreSQL 16, PGPASSWORD, psql, openssl, java and keytool.
Seeds Order authority using ClosureBindingLookupIntegrationTests' CAPTURE shape;
this tests Gate/owner integration, not the Order dispatch worker. Only randomly
named fixture databases are modified and dropped. No production flags change.
"""
import argparse
import hashlib
import http.client
import json
from pathlib import Path
import socket
import ssl
import sys
import tempfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from urllib.error import HTTPError
from urllib.request import Request, urlopen

sys.dont_write_bytecode = True
from forward_capture_https import CaptureFixture, canonical, quote, require, uid


def digest(value):
    return hashlib.sha256(canonical(value).encode()).hexdigest()


class ClosureFixture(CaptureFixture):
    def start(self):
        super().start()
        # Cutover only inside the newly created, empty fixture Payment database.
        self.sql(self.payment_db, "UPDATE payment_write_mode SET mode='CANONICAL' WHERE singleton")

    def boot(self, service, database, port, options):
        options = dict(options)
        if service == "order-service":
            options.update(ORDER_CLOSURE_ENABLED="true")
        else:
            options.update(PAYMENT_CAPTURE_CLOSURE_ENABLED="true",
                           ORDER_INTERNAL_PAYMENT_TOKEN=self.outbound,
                           PAYMENT_ORDER_GATE_ORIGIN=f"https://localhost:{self.proxy.server_port}",
                           PAYMENT_ORDER_GATE_CONNECT_TIMEOUT_MS="1000",
                           PAYMENT_ORDER_GATE_TIMEOUT_MS="4000")
        super().boot(service, database, port, options)

    def proxy_server(self, cert, key):
        fixture = self
        self.relay_errors = []
        self.calls = []

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                connection = None
                try:
                    body = self.rfile.read(int(self.headers["Content-Length"]))
                    invocation = json.loads(body)
                    names = ("Authorization", "Content-Type", "Accept", "X-Command-Id",
                             "X-Correlation-Id", "Idempotency-Key", "X-Closure-Intent-Id",
                             "X-Closure-Command-Id", "X-Closure-Request-Hash")
                    require(all(self.headers.get(n) for n in names), "Missing Closure relay header")
                    require(invocation["operation"] == "CLOSURE", "Forward Gate is not Closure evidence")
                    fixture.calls.append(invocation)
                    connection = http.client.HTTPSConnection("localhost", fixture.order_port,
                                                            context=fixture.tls, timeout=5)
                    connection.request("POST", self.path, body, {n: self.headers[n] for n in names})
                    response = connection.getresponse()
                    payload = response.read()
                    decision = json.loads(payload)
                    fixture.decisions.append((response.status, decision))
                    if response.status == 200:
                        persisted = fixture.sql(fixture.order_db,
                            f"SELECT decision_id::text FROM gate_invocations WHERE invocation_id='{invocation['invocationId']}'")
                        require(persisted == decision['decisionId'], "Order decision not committed")
                    # Fresh psql process/connection: an uncommitted owner binding must be invisible.
                    fixture.assert_empty(fixture.current)
                    if fixture.mode == "drop" and decision.get("decision") == "ACCEPTED":
                        self.close_connection = True
                        self.connection.shutdown(socket.SHUT_RDWR)
                        return
                    self.send_response(response.status)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                except Exception as error:
                    fixture.relay_errors.append(type(error).__name__ + ": " + str(error))
                    self.close_connection = True
                finally:
                    if connection:
                        connection.close()

            def log_message(self, *_):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert, key)
        server.socket = context.wrap_socket(server.socket, server_side=True)
        Thread(target=server.serve_forever, daemon=True).start()
        return server

    def seed(self):
        order, saga, claim, original, command, attempt, c_intent, c_command, step = [uid() for _ in range(9)]
        self.sql(self.order_db, f"""
            BEGIN;
            INSERT INTO users(principal_id,username,password_hash,status)
              VALUES ('owner','owner','fixture-hash','ACTIVE') ON CONFLICT(principal_id) DO NOTHING;
            INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
              correlation_id,created_at,updated_at,expire_at,owner_principal_id,consent_status,
              payment_method,payment_consent_at,payment_consent_reference)
              VALUES ('{order}','owner','owner','STORE',100,'VND','RES-{order}','trace',
                now()-interval '10 minutes',now(),now()-interval '1 minute',
                'owner','VERIFIED','MOCK_ACCOUNT',now(),'consent');
            INSERT INTO sagas(saga_id,order_id,status,branch,current_operation,generation,claim_token,
              claimed_at,lease_until,forward_dispatch_open)
              VALUES ('{saga}','{order}','RUNNING','SUCCESS','CLOSURE',7,'{claim}',now(),
                now()+interval '10 minutes',true);
            COMMIT;
        """)
        obligation = self.sql(self.order_db, f"SELECT obligation_id FROM payment_obligations WHERE order_id='{order}'")
        require(bool(obligation), "Order obligation was not initialized")
        original_key = f"payment:capture:{obligation}:{attempt}:v1"
        payload = dict(operation="CAPTURE", orderId=order, intentId=original, commandId=command,
                       attemptId=attempt, obligationId=obligation, ownerPrincipalId="owner",
                       amount="100.00", currency="VND")
        h = digest(payload)
        stable = dict(closureId=uid(), orderId=order, intentId=original, commandId=command,
                      operation="CAPTURE", payloadHash=h, attemptId=attempt,
                      obligationId=obligation, ownerPrincipalId="owner", resourceId=None)
        key = f"closure:payment-service:CAPTURE:{command}:{attempt}:v1"
        k = digest(stable)
        intents = ""
        for identity, cmd, operation, identity_key, body in (
                (original, command, "CAPTURE", original_key, payload),
                (c_intent, c_command, "CLOSURE", key, stable)):
            intents += f"""
                INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,
                  request_payload,saga_payload,payload_hash,hash_schema_version,issued_generation,
                  dispatch_generation,dispatch_authorized_at,status)
                VALUES ('{identity}','{saga}','{operation}','{cmd}',{quote(identity_key)},
                  {quote(canonical(body))}::jsonb,'{{}}','{h}','canonical-v1',7,7,now(),'DISPATCH_AUTHORIZED');
            """
        self.sql(self.order_db, f"""
            BEGIN;
            {intents}
            INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,
              idempotency_key,payload_hash,hash_schema_version,status,amount,currency)
              VALUES ('{attempt}','{obligation}',1,'{command}','{original}',{quote(original_key)},
                '{h}','canonical-v1','UNKNOWN',100,'VND');
            UPDATE saga_intents SET payment_attempt_id='{attempt}' WHERE intent_id='{original}';
            UPDATE payment_obligations SET current_attempt_id='{attempt}' WHERE obligation_id='{obligation}';
            INSERT INTO closure_dispatch_bindings(c_intent_id,c_command_id,o_intent_id,o_command_id,
              saga_id,order_id,closure_id,closure_key,original_key,original_operation,destination_service,
              original_payload_hash,closure_request_hash,attempt_id,obligation_id,owner_principal_id,resource_id)
              VALUES ('{c_intent}','{c_command}','{original}','{command}','{saga}','{order}',
                '{stable['closureId']}',{quote(key)},{quote(original_key)},'CAPTURE','payment-service',
                '{h}','{k}','{attempt}','{obligation}','owner',NULL);
            INSERT INTO saga_steps(step_id,saga_id,operation,command_id,correlation_id,idempotency_key,
              request_payload,saga_payload,payload_hash,intent_id,hash_schema_version,policy_version,saga_generation)
              SELECT '{step}',i.saga_id,i.operation,i.command_id,o.correlation_id,i.idempotency_key,
                i.request_payload,i.saga_payload,i.payload_hash,i.intent_id,i.hash_schema_version,
                'canonical-v1',i.issued_generation
              FROM saga_intents i JOIN sagas s USING(saga_id) JOIN orders o USING(order_id)
              WHERE i.intent_id='{c_intent}';
            INSERT INTO saga_attempts(attempt_id,step_id,kind,sequence_no,slot_revision,slot_due_at,
              slot_generation,slot_phase,slot_reason)
              VALUES ('{uid()}','{step}','SEND',1,1,now(),7,'SEND','INITIAL');
            COMMIT;
        """)
        self.current = dict(stable=stable, c_intent=c_intent, c_command=c_command, key=key, k=k,
                            claim=claim, saga=saga)
        return self.current

    def request(self, case, path="/internal/v1/operation-closures", generation=7, get=False):
        headers = {"Authorization": f"Bearer {self.inbound}", "X-Correlation-Id": "trace"}
        data = None
        if not get:
            headers.update({"Content-Type": "application/json", "Idempotency-Key": case['key'],
                            "X-Command-Id": case['stable']['commandId'],
                            "X-Closure-Intent-Id": case['c_intent'],
                            "X-Closure-Command-Id": case['c_command'], "X-Closure-Request-Hash": case['k']})
            data = canonical(dict(case['stable'], generation=generation, claimToken=case['claim'])).encode()
        req = Request(f"https://localhost:{self.payment_port}{path}", data, headers)
        try:
            with urlopen(req, context=self.tls, timeout=15) as response:
                return response.status, json.load(response)
        except HTTPError as error:
            return error.code, json.load(error)

    def rows(self, case):
        s = case['stable']
        return [("payment_closure_bindings", f"closure_id='{s['closureId']}'"),
                ("payment_closure_decisions", f"closure_id='{s['closureId']}'"),
                ("closure_journal", f"closure_id='{s['closureId']}'"),
                ("closure_tombstones", f"closure_id='{s['closureId']}'"),
                ("payment_closure_proof_history", f"intent_id='{s['intentId']}'"),
                ("payment_proof_versions", f"intent_id='{s['intentId']}'"),
                ("payment_obligations", f"obligation_id='{s['obligationId']}'"),
                ("payment_attempts", f"attempt_id='{s['attemptId']}'")]

    def assert_empty(self, case):
        sql = " UNION ALL ".join(f"SELECT '{table}',count(*) FROM {table} WHERE {where}"
                                 for table, where in self.rows(case))
        s = case['stable']
        sql += f" UNION ALL SELECT 'payment_ledger',count(*) FROM payment_ledger WHERE obligation_id='{s['obligationId']}'"
        sql += f" UNION ALL SELECT 'operation_journal',count(*) FROM operation_journal WHERE intent_id='{s['intentId']}'"
        observed = self.sql(self.payment_db, sql)
        require(all(line.endswith('|0') for line in observed.splitlines()),
                "Owner writes visible before commit or retained after rollback: " + observed)

    def verify_success(self, case):
        before = len(self.calls)
        status, response = self.request(case)
        require(status == 200 and response['status'] == 'NO_EFFECT', f"Closure failed: {status} {response}")
        require(len(self.calls) == before + 1 and not self.relay_errors, "Expected one real Gate call")
        gate_status, accepted = self.decisions[-1]
        invocation = self.calls[-1]
        require(gate_status == 200 and accepted['decision'] == 'ACCEPTED', "Real Gate did not ACCEPT")
        # Every SELECT uses an independent psql connection after the HTTP response.
        s = case['stable']
        pairs = self.rows(case)[:-1]
        xids = self.sql(self.payment_db, " UNION ALL ".join(
            f"SELECT xmin::text FROM {table} WHERE {where}" for table, where in pairs)).splitlines()
        require(len(xids) == len(pairs) and len(set(xids)) == 1, "Owner records did not share one transaction")
        bound = self.sql(self.payment_db, f"""SELECT invocation_id||'|'||target_transaction_id||'|'||decision_id
            FROM payment_closure_decisions WHERE closure_id='{s['closureId']}'""")
        require(bound == '|'.join((invocation['invocationId'], invocation['targetTransactionId'], accepted['decisionId'])),
                "Owner decision is not bound to the accepted invocation/target")
        authority = self.sql(self.order_db, f"""SELECT decision||'|'||target_transaction_id||'|'||decision_id
            FROM gate_invocations WHERE invocation_id='{invocation['invocationId']}'""")
        require(authority == 'ACCEPTED|' + invocation['targetTransactionId'] + '|' + accepted['decisionId'],
                "Committed Order decision mismatch")
        path = f"/internal/v1/journal-proofs/{s['intentId']}/versions/1?operation=CAPTURE&commandId={s['commandId']}"
        code, proof = self.request(case, path, get=True)
        stored = json.loads(self.sql(self.payment_db,
            f"SELECT snapshot FROM payment_closure_proof_history WHERE intent_id='{s['intentId']}' AND resource_version=1"))
        require(code == 200 and proof == stored and proof['resourceVersion'] == 1, "Exact GET snapshot mismatch")
        core = {k: v for k, v in proof.items() if k not in ('evidenceHash', 'commandKey', 'result', 'closure', 'tombstone')}
        require(digest(core) == proof['evidenceHash'] and proof['closure']['closureRequestHash'] == case['k'],
                "Exact GET hash/binding mismatch")
        require(self.request(case) == (status, response) and len(self.calls) == before + 1,
                "Exact replay changed snapshot or called Gate")
        require(self.request(case, f"/internal/v1/operation-closures/{s['closureId']}", get=True) == (200, response),
                "Journal GET mismatch")
        require(self.request(case, path.replace(s['commandId'], uid()), get=True)[0] == 404,
                "Wrong exact binding must not return proof")
        print("PASS: real ACCEPTED, same owner transaction, exact GET/hash, replay without Gate", flush=True)

    def verify(self):
        self.verify_success(self.seed())
        stale = self.seed()
        before = len(self.calls)
        code, _ = self.request(stale, generation=6)
        require(len(self.calls) == before + 1 and not self.relay_errors and code == 409, "Stale generation unexpectedly succeeded")
        require(self.decisions[-1][1].get('decision') == 'DENIED'
                and self.decisions[-1][1].get('reasonCode') == 'STALE_GENERATION', "Not a real stale Gate denial")
        self.assert_empty(stale)
        print("PASS: real STALE_GENERATION rolls back all owner records", flush=True)
        self.verify_success(stale)
        lost = self.seed()
        self.mode = 'drop'
        before = len(self.calls)
        code, _ = self.request(lost)
        require(len(self.calls) == before + 1 and not self.relay_errors and code >= 500
                and self.decisions[-1][1].get('decision') == 'ACCEPTED',
                "Lost ACCEPTED scenario did not reach real acceptance")
        self.assert_empty(lost)
        prior = self.calls[-1]
        self.mode = 'pass'
        print("PASS: lost real ACCEPTED rolls back all owner records", flush=True)
        self.verify_success(lost)
        require(self.calls[-1]['invocationId'] != prior['invocationId']
                and self.calls[-1]['targetTransactionId'] != prior['targetTransactionId'],
                "Retry reused invocation or transaction target")
        broken = self.seed()
        self.sql(self.payment_db, """
            CREATE FUNCTION fixture_reject_proof() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RAISE EXCEPTION 'fixture proof write failure'; END $$;
            CREATE TRIGGER fixture_reject_proof BEFORE INSERT ON payment_closure_proof_history
              FOR EACH ROW EXECUTE FUNCTION fixture_reject_proof();
        """)
        try:
            before = len(self.calls)
            code, _ = self.request(broken)
            require(len(self.calls) == before + 1 and not self.relay_errors and code >= 500
                and self.decisions[-1][1].get('decision') == 'ACCEPTED',
                    "Proof failure did not follow real ACCEPTED")
            self.assert_empty(broken)
        finally:
            self.sql(self.payment_db, "DROP TRIGGER fixture_reject_proof ON payment_closure_proof_history; DROP FUNCTION fixture_reject_proof();")
        print("PASS: proof write failure after ACCEPTED rolls back all owner records", flush=True)
        self.verify_success(broken)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--pg-port', type=int, required=True)
    parser.add_argument('--pg-user', required=True)
    parser.add_argument('--psql', default='psql')
    parser.add_argument('--openssl', default='openssl')
    args = parser.parse_args()
    args.integrated_authority = False
    with tempfile.TemporaryDirectory(prefix='payment-closure-https-') as folder:
        fixture = ClosureFixture(args, Path(folder))
        try:
            version = fixture.sql('postgres', 'SHOW server_version_num')
            require(160000 <= int(version) < 170000, 'PostgreSQL 16 is required')
            fixture.start()
            fixture.verify()
            print('PASS: Closure Order HTTPS integration (seeded authority; not dispatch-worker acceptance)', flush=True)
        finally:
            fixture.close()


if __name__ == '__main__':
    main()
