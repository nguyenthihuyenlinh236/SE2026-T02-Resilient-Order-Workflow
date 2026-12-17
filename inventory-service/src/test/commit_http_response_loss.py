"""Check Commit recovery after Inventory commits but the HTTPS caller receives no response.

Build Order and Inventory Boot jars and pass --pg-port and --pg-user for a test PostgreSQL server.
Pass --restart-inventory to recover after replacing the Inventory process on the same database.
"""

import argparse
import http.client
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from pathlib import Path
import ssl
import sys
import tempfile
from threading import Thread
from urllib.parse import quote
from urllib.request import Request, urlopen

sys.dont_write_bytecode = True
from forward_gate_https import Fixture, canonical, quote as sql_quote, require


class CommitResponseLossFixture(Fixture):
    def boot(self, service, database, port, options):
        if service == "inventory-service":
            options = dict(options, INVENTORY_ORDER_GATE_ORIGIN=f"https://127.0.0.1:{self.proxy.server_port}")
            self.inventory_options = options
        super().boot(service, database, port, options)

    def restart_inventory(self):
        previous = self.processes[-1]
        require(previous.poll() is None, "Inventory process exited before the restart point")
        previous.kill()
        previous.wait(timeout=10)
        self.boot("inventory-service", self.inventory_db, self.inventory_port, self.inventory_options)
        replacement = self.processes[-1]
        require(replacement.pid != previous.pid and replacement.poll() is None,
                "Expected a new, live Inventory process")
        print(f"Inventory restarted: PID {previous.pid} exited, PID {replacement.pid} is healthy over HTTPS")

    def lose_commit_response(self, path, key, command):
        upstream = []
        fixture = self

        class DropReply(BaseHTTPRequestHandler):
            def do_POST(self):
                require(self.path == path, "Unexpected request to the Commit fault fixture")
                payload = self.rfile.read(int(self.headers["Content-Length"]))
                headers = {name: self.headers[name] for name in (
                    "Authorization", "Content-Type", "Idempotency-Key", "X-Command-Id", "X-Correlation-Id")}
                connection = http.client.HTTPSConnection("127.0.0.1", fixture.inventory_port,
                                                         context=fixture.tls, timeout=8)
                try:
                    connection.request("POST", path, payload, headers)
                    response = connection.getresponse()
                    upstream.append((response.status, json.loads(response.read())))
                    # Drop the reply after Inventory finishes, before sending a status line to the caller.
                finally:
                    connection.close()

        with HTTPServer(("127.0.0.1", 0), DropReply) as proxy:
            tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            tls.load_cert_chain(self.folder / "cert.pem", self.folder / "key.pem")
            proxy.socket = tls.wrap_socket(proxy.socket, server_side=True)
            worker = Thread(target=proxy.serve_forever, daemon=True)
            worker.start()
            client = http.client.HTTPSConnection("127.0.0.1", proxy.server_port, context=self.tls, timeout=10)
            try:
                client.request("POST", path, canonical(command).encode(), {
                    "Authorization": f"Bearer {self.inbound}", "Content-Type": "application/json",
                    "Idempotency-Key": key, "X-Command-Id": command["commandId"],
                    "X-Correlation-Id": command["correlationId"],
                })
                try:
                    response = client.getresponse()
                except http.client.RemoteDisconnected:
                    pass
                else:
                    raise AssertionError(f"Caller unexpectedly received Commit response {response.status}")
            finally:
                client.close()
                proxy.shutdown()
                worker.join()

        require(len(upstream) == 1 and upstream[0][0] == 200 and upstream[0][1]["status"] == "COMMITTED",
                f"Expected one upstream Commit success before disconnect: {upstream}")
        return upstream[0][1]

    def verify(self):
        self.seed()
        reserve_key = "reserve:ORD-1:v1"
        reserve = self.intent("RESERVE", {"reservationId": "RES-1", "storeId": "STORE",
                                         "items": [{"sku": "SKU", "quantity": 3}]}, reserve_key)
        status, reserved = self.post("/internal/v1/reservations", reserve_key, reserve)
        require(status == 200 and reserved["status"] == "RESERVED", f"Reserve prerequisite failed: {reserved}")
        reserve_proof = self.verify_proof_intake(reserve, "RESERVE", reserve_key, reserved)
        self.seed_commit_prerequisites()

        key = "inventory:commit:ORD-1:RES-1:v1"
        command = self.intent("COMMIT", {"reservationId": "RES-1", "commitId": "COMMIT-1"}, key)
        path = "/internal/v1/reservations/RES-1/commit"
        before = len(self.decisions)
        original = self.lose_commit_response(path, key, command)
        require(len(self.decisions) == before + 1 and self.decisions[-1][0] == 200
                and self.decisions[-1][1]["decision"] == "ACCEPTED", "Expected one real Commit Gate acceptance")
        after = self.snapshot()
        proof = self.read_proof(command, "COMMIT")
        require(proof["commandKey"] == key and proof["commandPayloadHash"] == command["payloadHash"]
                and proof["status"] == "COMMITTED" and proof["result"] == {"commitId": original["commitId"]},
                "Commit proof did not resolve the original command")
        if self.args.restart_inventory:
            self.restart_inventory()
            require(self.snapshot() == after, "Inventory restart changed the committed snapshot")
        lookup = "/internal/v1/inventory/operations/by-idempotency-key/" + quote(key, safe="")
        request = Request(f"https://localhost:{self.inventory_port}{lookup}", headers={
            "Authorization": f"Bearer {self.inbound}", "X-Correlation-Id": command["correlationId"],
        })
        with urlopen(request, context=self.tls, timeout=5) as response:
            journal = json.load(response)
        require(journal["operation"] == "COMMIT" and journal["orderId"] == command["orderId"]
                and journal["reservationId"] == command["reservationId"]
                and journal["intentId"] == command["intentId"] and journal["commandId"] == command["commandId"]
                and journal["status"] == "COMMITTED" and journal["responsePayload"] == original,
                "Commit lookup did not return the original snapshot")
        require(self.post(path, key, command) == (200, original), "Commit replay did not return the original snapshot")
        require(self.read_proof(command, "COMMIT") == proof and self.read_proof(reserve, "RESERVE") == reserve_proof,
                "Commit replay changed a historical proof")
        require(self.snapshot() == after and len(self.decisions) == before + 1,
                "Query or replay changed Inventory or called Gate again")

        counts = self.sql(self.inventory_db, """
            SELECT on_hand_quantity - reserved_quantity - sold_quantity - other_commitments,
                   reserved_quantity, sold_quantity,
                   (SELECT count(*) FROM reservations WHERE status = 'COMMITTED'),
                   (SELECT count(*) FROM inventory_operations WHERE operation = 'COMMIT'),
                   (SELECT count(*) FROM inventory_journal_proof_history WHERE operation = 'COMMIT')
            FROM inventory WHERE sku = 'SKU' AND store_id = 'STORE'
            """)
        require(counts == "7|0|3|1|1|1", f"Unexpected stock or duplicate Commit effect: {counts}")
        decisions = self.sql(self.order_db, f"""
            SELECT count(*), count(*) FILTER (WHERE decision = 'ACCEPTED')
            FROM gate_invocations WHERE intent_id = {sql_quote(command["intentId"])}::uuid
            """)
        require(decisions == "1|1", f"Expected one durable Commit Gate acceptance: {decisions}")
        scenario = "Commit response loss + Inventory restart" if self.args.restart_inventory else "Commit response loss"
        print(f"PASS {scenario}: original-key query and exact replay; one sale/journal/proof and one Commit Gate")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    parser.add_argument("--restart-inventory", action="store_true")
    with tempfile.TemporaryDirectory(prefix="commit-response-loss-") as folder:
        fixture = CommitResponseLossFixture(parser.parse_args(), Path(folder))
        try:
            fixture.start()
            fixture.verify()
        finally:
            try:
                fixture.close()
            finally:
                for database in (fixture.inventory_db, fixture.order_db):
                    fixture.sql("postgres", f"DROP DATABASE IF EXISTS {database} WITH (FORCE)")


if __name__ == "__main__":
    main()
