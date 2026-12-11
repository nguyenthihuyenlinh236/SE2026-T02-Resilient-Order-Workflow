"""Run the Payment D1 fixture against a built Order Boot jar and disposable PostgreSQL.

Build Order with mvn -pl order-service -am -DskipTests package.
Run this script with --pg-port PORT --pg-user USER, and optionally --psql,
--openssl and --maven-repo. Maven, Java and keytool must be on PATH.
"""

import argparse
import hashlib
import os
from pathlib import Path
import shutil
import ssl
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[3]
sys.dont_write_bytecode = True
sys.path.insert(0, str(ROOT / "inventory-service" / "src" / "test"))
from forward_gate_https import Fixture, canonical, quote, require, run, uid


class CaptureFixture(Fixture):
    def __init__(self, args, folder):
        self.mode_file = folder / "proxy-mode"
        super().__init__(args, folder)
        self.payment_db = "gate_payment_" + uid().replace("-", "")
        self.created_databases = []

    @property
    def mode(self):
        return self.mode_file.read_text(encoding="utf-8").strip()

    @mode.setter
    def mode(self, value):
        self.mode_file.write_text(value, encoding="utf-8")

    def start(self):
        for database in (self.order_db, self.payment_db):
            self.sql("postgres", f"CREATE DATABASE {database}")
            self.created_databases.append(database)
        cert, key = (self.folder / name for name in ("cert.pem", "key.pem"))
        run([self.args.openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
             "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost",
             "-keyout", str(key), "-out", str(cert)], capture_output=True)
        run([self.args.openssl, "pkcs12", "-export", "-inkey", str(key), "-in", str(cert),
             "-out", str(self.folder / "server.p12"), "-passout", "pass:fixture-pass"], capture_output=True)
        run(["keytool", "-importcert", "-noprompt", "-alias", "fixture", "-file", str(cert),
             "-keystore", str(self.folder / "trust.p12"), "-storetype", "PKCS12", "-storepass", "fixture-pass"],
            capture_output=True)
        self.tls = ssl.create_default_context(cafile=str(cert))
        self.proxy = self.proxy_server(cert, key)
        self.boot("order-service", self.order_db, self.order_port, {
            "ORDER_INTERNAL_PAYMENT_TOKEN": self.outbound,
            "ORDER_INTERNAL_INVENTORY_TOKEN": "",
            "SERVER_SSL_ENABLED": "true",
            "SERVER_SSL_KEY_STORE": (self.folder / "server.p12").as_uri(),
            "SERVER_SSL_KEY_STORE_PASSWORD": "fixture-pass",
            "SERVER_SSL_KEY_STORE_TYPE": "PKCS12",
        })

    def seed_capture(self):
        saga, claim, reserve, reserve_command = (uid() for _ in range(4))
        self.intent_id, command, attempt = (uid() for _ in range(3))
        self.sql(self.order_db, f"""
            BEGIN;
            INSERT INTO users(principal_id,username,password_hash,status)
            VALUES ('owner','owner','fixture-hash','ACTIVE');
            INSERT INTO orders(order_id,customer_id,client_id,store_id,total_amount,currency,reservation_id,
                correlation_id,created_at,updated_at,expire_at,owner_principal_id,consent_status,
                payment_method,payment_consent_at,payment_consent_reference)
            VALUES ('ORD-1','owner','owner','STORE',100,'VND','RES-1','trace',now(),now(),
                now()+interval '10 minutes','owner','VERIFIED','MOCK_ACCOUNT',now(),'consent');
            INSERT INTO sagas(saga_id,order_id,status,branch,current_operation,generation,claim_token,claimed_at,
                lease_until,forward_dispatch_open)
            VALUES ('{saga}','ORD-1','RUNNING','SUCCESS','CAPTURE',7,'{claim}',now(),
                now()+interval '10 minutes',true);
            INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                saga_payload,payload_hash,hash_schema_version,issued_generation)
            VALUES ('{reserve}','{saga}','RESERVE','{reserve_command}','reserve:ORD-1:v1',
                '{{"orderId":"ORD-1","reservationId":"RES-1"}}','{{}}',repeat('a',64),'canonical-v1',7);
            INSERT INTO verified_evidence(evidence_id,order_id,source_service,operation,entity_id,evidence_version,
                intent_id,status,payload,payload_hash,hash_schema_version,observed_at,command_id,resource_id,
                command_payload_hash,evidence_hash,received_at)
            VALUES (gen_random_uuid(),'ORD-1','inventory-service','RESERVE','RES-1','1',
                '{reserve}','RESERVED','{{}}',repeat('a',64),'canonical-v1',now(),
                '{reserve_command}','RES-1',repeat('a',64),repeat('b',64),now());
            COMMIT;
            """)
        obligation = self.sql(self.order_db, "SELECT obligation_id FROM payment_obligations WHERE order_id='ORD-1'")
        require(bool(obligation), "Order did not initialize its Payment Obligation")
        fields = dict(orderId="ORD-1", obligationId=obligation, attemptId=attempt, ownerPrincipalId="owner",
                      amount="100.00", currency="VND", intentId=self.intent_id, commandId=command)
        digest = hashlib.sha256(canonical(dict(fields, operation="CAPTURE")).encode()).hexdigest()
        capture_key = f"payment:capture:{obligation}:{attempt}:v1"
        self.sql(self.order_db, f"""
            BEGIN;
            INSERT INTO saga_intents(intent_id,saga_id,operation,command_id,idempotency_key,request_payload,
                saga_payload,payload_hash,hash_schema_version,issued_generation,dispatch_generation,
                dispatch_authorized_at,status)
            VALUES ('{self.intent_id}','{saga}','CAPTURE','{command}',{quote(capture_key)},
                {quote(canonical(fields))}::jsonb,'{{}}','{digest}','canonical-v1',7,7,now(),'DISPATCH_AUTHORIZED');
            INSERT INTO payment_attempts(attempt_id,obligation_id,ordinal,command_id,intent_id,idempotency_key,
                payload_hash,hash_schema_version,status,amount,currency)
            VALUES ('{attempt}','{obligation}',1,'{command}','{self.intent_id}',{quote(capture_key)},
                '{digest}','canonical-v1','NOT_STARTED',100,'VND');
            UPDATE saga_intents SET payment_attempt_id='{attempt}' WHERE intent_id='{self.intent_id}';
            UPDATE payment_obligations SET current_attempt_id='{attempt}' WHERE obligation_id='{obligation}';
            COMMIT;
            """)
        self.request = self.folder / "capture.json"
        self.request.write_text(canonical(dict(fields, payloadHash=digest, correlationId="trace",
                                               claimToken=claim, generation=7)), encoding="utf-8")

    def verify(self):
        maven = shutil.which("mvn")
        require(maven is not None, "Maven is required")
        command = [maven, "-B", "-pl", "payment-service", "-am",
                   "-Dtest=ForwardCaptureHttpsIT", "-Dsurefire.failIfNoSpecifiedTests=false",
                   f"-Djavax.net.ssl.trustStore={self.folder / 'trust.p12'}",
                   "-Djavax.net.ssl.trustStorePassword=fixture-pass"]
        if self.args.maven_repo:
            command.extend(["-o", f"-Dmaven.repo.local={self.args.maven_repo}"])
        run(command + ["test"], cwd=ROOT, env=dict(os.environ,
            PAYMENT_FIXTURE_JDBC=f"jdbc:postgresql://127.0.0.1:{self.args.pg_port}/{self.payment_db}",
            PAYMENT_FIXTURE_USER=self.args.pg_user, PAYMENT_FIXTURE_REQUEST=str(self.request),
            PAYMENT_FIXTURE_MODE=str(self.mode_file), PAYMENT_FIXTURE_TOKEN=self.outbound,
            PAYMENT_FIXTURE_GATE=f"https://localhost:{self.proxy.server_port}"))

        require([(status, body.get("decision"), body.get("reasonCode")) for status, body in self.decisions]
                == [(200, "DENIED", "STALE_GENERATION"), (200, "ACCEPTED", None), (200, "ACCEPTED", None)],
                "Expected stale denial, dropped ACCEPTED, and successful fresh ACCEPTED")
        denied, lost, accepted = [body["invocationId"] for _, body in self.decisions]
        require(len({denied, lost, accepted}) == 3, "Invocation IDs were reused")
        targets = [self.sql(self.order_db, f"""
            SELECT target_transaction_id FROM gate_invocations
            WHERE invocation_id={quote(invocation)} AND intent_id={quote(self.intent_id)}
            """) for invocation in (denied, lost, accepted)]
        require(all(targets) and len(set(targets)) == 3, "Missing or reused Gate target transaction")
        journal_target = self.sql(self.payment_db, "SELECT target_transaction_id FROM operation_journal")
        require(journal_target == targets[-1], "Payment journal is bound to the wrong Gate transaction")
        print("PASS CAPTURE: real stale denial, timeout, lost ACCEPTED, rollback, fresh retry, replay, one debit")

    def close(self):
        super().close()
        for database in reversed(self.created_databases):
            self.sql("postgres", f"DROP DATABASE {database} WITH (FORCE)")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    parser.add_argument("--maven-repo")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="payment-forward-capture-") as folder:
        fixture = CaptureFixture(args, Path(folder))
        try:
            fixture.start()
            fixture.seed_capture()
            fixture.verify()
        finally:
            fixture.close()


if __name__ == "__main__":
    main()
