"""Synthetic validator regression. No runtime acceptance claim."""

import json
import tempfile
import unittest
from pathlib import Path

import hp1


class InteractiveEvidence(unittest.TestCase):

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        self.orders = []
        self.lines = []

        self.lines.append(
            "Tests run: 1, Failures: 0, Errors: 0, Skipped: 0"
        )

        sold = 0

        for n, quantity in enumerate((3, 1, 2), 1):
            sold += quantity

            order = (
                f"ORD-12345678-abcd-abcd-abcd-{n:012d}"
            )

            self.orders.append(order)

            self.lines.append(
                f"forward45 D01 MULTI PASS round={n} "
                f"order={order} quantity={quantity} "
                f"balance={1000 - sold * 100}.00 "
                f"sold={sold} debits={n} "
                f"admissions={n} outbox={n}"
            )

            info = {
                "phase": "GET/UI CONFIRMED",
                "round": n,
                "orderId": order,
                "pendingShot": True,
                "confirmedShot": True
            }

            (self.folder / f"order-{n}.json").write_text(
                json.dumps(info)
            )

            for phase in ("PENDING", "CONFIRMED"):
                (self.folder / f"order-{n}-{phase}.png").write_bytes(
                    b"\x89PNG\r\n\x1a\n"
                )

        self.lines.extend([
            "forward45 D01 UI SESSION PASS orders=3",
            "BUILD SUCCESS"
        ])

        self.save()

    def save(self):
        (self.folder / "maven.log").write_text(
            "\n".join(self.lines)
        )

    def check(self, code=0):
        return hp1.interactive_business(self.folder, code)

    def test_custom_quantity_sequence(self):
        self.assertTrue(self.check())

    def test_wrong_balance(self):
        self.lines[1] = self.lines[1].replace(
            "700.00", "900.00"
        )
        self.save()
        self.assertFalse(self.check())

    def test_wrong_stock(self):
        self.lines[1] = self.lines[1].replace(
            "sold=3", "sold=2"
        )
        self.save()
        self.assertFalse(self.check())

    def test_duplicate_order(self):
        self.lines[2] = self.lines[2].replace(
            self.orders[1], self.orders[0]
        )
        self.save()
        self.assertFalse(self.check())

    def test_duplicate_debit(self):
        self.lines[2] = self.lines[2].replace(
            "debits=2", "debits=3"
        )
        self.save()
        self.assertFalse(self.check())

    def test_missing_outbox(self):
        self.lines[3] = self.lines[3].replace(
            "outbox=3", "outbox=2"
        )
        self.save()
        self.assertFalse(self.check())

    def test_missing_screenshot(self):
        (self.folder / "order-2-CONFIRMED.png").unlink()
        self.assertFalse(self.check())

    def test_missing_terminal(self):
        self.lines.pop(-2)
        self.save()
        self.assertFalse(self.check())

    def test_duplicate_terminal(self):
        self.lines.append(
            "forward45 D01 UI SESSION PASS orders=3"
        )
        self.save()
        self.assertFalse(self.check())

    def test_wrong_browser_identity(self):
        p = self.folder / "order-3.json"
        info = json.loads(p.read_text())
        info["orderId"] = self.orders[0]
        p.write_text(json.dumps(info))
        self.assertFalse(self.check())

    def test_failed_process(self):
        self.assertFalse(self.check(1))


if __name__ == "__main__":
    unittest.main()
