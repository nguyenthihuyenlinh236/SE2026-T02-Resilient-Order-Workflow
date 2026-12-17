"""Reserve HTTP response-loss regression using built Order/Inventory jars and PostgreSQL.

Build with mvn -pl order-service,inventory-service -am -DskipTests package.
Pass --pg-port and --pg-user for an isolated test server, plus --psql/--openssl if needed.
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


class ReserveResponseLossFixture(Fixture):
    def __init__(self, args, folder):
        super().__init__(args, folder)
        self.created_databases = []

    def sql(self, database, query):
        result = super().sql(database, query)
        if database == "postgres" and query.startswith("CREATE DATABASE "):
            self.created_databases.append(query.split()[-1])
        return result

    def close(self):
        try:
            super().close()
        finally:
            for database in reversed(self.created_databases):
                self.sql("postgres", f"DROP DATABASE {database} WITH (FORCE)")

    def boot(self, service, database, port, options):
        if service == "inventory-service":
            options = dict(options, INVENTORY_ORDER_GATE_ORIGIN=f"https://127.0.0.1:{self.proxy.server_port}")
        super().boot(service, database, port, options)

    def lose_reserve_response(self, key, command):
        fixture = self
        upstream = []

        class DropReserveReply(BaseHTTPRequestHandler):
            def do_POST(self):
                headers = {name: self.headers[name] for name in (
                    "Authorization", "Content-Type", "Idempotency-Key", "X-Command-Id", "X-Correlation-Id")}
                payload = self.rfile.read(int(self.headers["Content-Length"]))
                connection = http.client.HTTPSConnection("127.0.0.1", fixture.inventory_port,
                                                         context=fixture.tls, timeout=8)
                try:
                    connection.request("POST", self.path, payload, headers)
                    response = connection.getresponse()
                    upstream.append((response.status, json.loads(response.read())))
                    # Return from the handler without sending even a status line to the caller.
                finally:
                    connection.close()

        with HTTPServer(("127.0.0.1", 0), DropReserveReply) as proxy:
            tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            tls.load_cert_chain(self.folder / "cert.pem", self.folder / "key.pem")
            proxy.socket = tls.wrap_socket(proxy.socket, server_side=True)
            worker = Thread(target=proxy.serve_forever, daemon=True)
            worker.start()
            client = http.client.HTTPSConnection("127.0.0.1", proxy.server_port, context=self.tls, timeout=10)
            try:
                client.request("POST", "/internal/v1/reservations", canonical(command).encode(), {
                    "Authorization": f"Bearer {self.inbound}", "Content-Type": "application/json",
                    "Idempotency-Key": key, "X-Command-Id": command["commandId"],
                    "X-Correlation-Id": command["correlationId"],
                })
                try:
                    response = client.getresponse()
                except http.client.RemoteDisconnected:
                    pass
                else:
                    raise AssertionError(f"Caller unexpectedly received Reserve response {response.status}")
            finally:
                client.close()
                proxy.shutdown()
                worker.join()

        require(len(upstream) == 1 and upstream[0][0] == 200 and upstream[0][1]["status"] == "RESERVED",
                f"The proxy must observe one successful upstream Reserve before dropping its response: {upstream}")
        return upstream[0][1]

    def verify(self):
        self.seed()
        key = "reserve:ORD-1:v1"
        command = self.intent("RESERVE", {"reservationId": "RES-1", "storeId": "STORE",
                                          "items": [{"sku": "SKU", "quantity": 3}]}, key)
        dropped = self.lose_reserve_response(key, command)
        committed = self.snapshot()
        require(len(self.decisions) == 1 and self.decisions[0][0] == 200
                and self.decisions[0][1]["decision"] == "ACCEPTED", "Expected one real Gate acceptance")
        if self.args.restart_inventory:
            self.restart_inventory()
            require(self.snapshot() == committed, "Inventory restart changed the committed snapshot")
        path = "/internal/v1/inventory/operations/by-idempotency-key/" + quote(key, safe="")
        request = Request(f"https://localhost:{self.inventory_port}{path}", headers={
            "Authorization": f"Bearer {self.inbound}", "X-Correlation-Id": command["correlationId"],
        })
        with urlopen(request, context=self.tls, timeout=5) as response:
            journal = json.load(response)
        require(journal["operation"] == "RESERVE" and journal["orderId"] == command["orderId"]
                and journal["commandId"] == command["commandId"] and journal["intentId"] == command["intentId"]
                and journal["reservationId"] == command["reservationId"] and journal["responsePayload"] == dropped,
                "Journal lookup did not resolve the original Reserve identity and snapshot")
        stored_hash = self.sql(self.inventory_db, f"""
            SELECT payload_hash FROM inventory_operations WHERE idempotency_key = {sql_quote(key)}
            """)
        require(stored_hash == command["payloadHash"], "Reserve journal changed the original payload hash")
        replay = self.post("/internal/v1/reservations", key, command)
        require(replay == (200, dropped) and self.snapshot() == committed,
                "Exact replay changed the committed Inventory snapshot")
        require(len(self.decisions) == 1, "Query or replay called Gate again")
        counts = self.sql(self.inventory_db, """
            SELECT on_hand_quantity, reserved_quantity, sold_quantity,
                   (SELECT count(*) FROM reservations), (SELECT count(*) FROM inventory_operations),
                   (SELECT count(*) FROM inventory_journal_proof_history)
            FROM inventory WHERE sku = 'SKU' AND store_id = 'STORE'
            """)
        require(counts == "10|3|0|1|1|1", f"Reserve effect occurred more or less than once: {counts}")
        decisions = self.sql(self.order_db, f"""
            SELECT count(*), count(*) FILTER (WHERE decision = 'ACCEPTED')
            FROM gate_invocations WHERE intent_id = {sql_quote(command["intentId"])}::uuid
            """)
        require(decisions == "1|1", f"Expected one durable Reserve Gate acceptance: {decisions}")
        scenario = "Reserve response loss + Inventory restart" if self.args.restart_inventory else "Reserve response loss"
        print(f"PASS {scenario}: committed before HTTP disconnect; original-key query and exact replay; "
              "reserved=3/10, one Reservation/journal/proof, one Gate acceptance")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-port", type=int, required=True)
    parser.add_argument("--pg-user", required=True)
    parser.add_argument("--psql", default="psql")
    parser.add_argument("--openssl", default="openssl")
    parser.add_argument("--restart-inventory", action="store_true")
    with tempfile.TemporaryDirectory(prefix="reserve-response-loss-") as folder:
        fixture = ReserveResponseLossFixture(parser.parse_args(), Path(folder))
        try:
            fixture.start()
            fixture.verify()
        finally:
            fixture.close()


if __name__ == "__main__":
    main()
