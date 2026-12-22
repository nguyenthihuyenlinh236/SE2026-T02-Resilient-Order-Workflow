"""Independent checks. Never starts a business transaction or touches user state."""
import fcntl
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import hp1


class Lifecycle(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        self.env = dict(os.environ, XDG_STATE_HOME=tmp.name)
        self.state = self.home / "row-hp1" / hp1.STATE.name
        self.state.mkdir(parents=True, mode=0o700)

    def cli(self, *args, ok=True):
        result = subprocess.run([sys.executable, "-B", hp1.__file__, *args], env=self.env,
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode == 0, ok, result.stderr)
        return result.stdout + result.stderr

    def test_prerequisite(self):
        self.assertIn("Thiếu manifest", self.cli("start", ok=False))

    def test_already_running(self):
        with (self.state / "lock").open("w") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.assertIn("Đã có phiên", self.cli("start", ok=False))
            self.assertIn("Đã có phiên", self.cli("reset", "--confirm", ok=False))

    def test_reset_preserves_evidence(self):
        run = self.state / ("run-" + "1" * 32)
        run.mkdir()
        pointer = self.state / "current"
        pointer.write_text(run.name)
        self.assertIn("Chưa xác nhận", self.cli("reset", "--confirm", ok=False))
        (run / "result.txt").write_text("STOPPED")
        self.assertIn("STOPPED", self.cli("stop"))
        self.assertIn("--confirm", self.cli("reset", ok=False))
        self.cli("reset", "--confirm")
        self.assertFalse(pointer.exists())
        self.assertTrue((run / "result.txt").is_file())

    def test_invalid_pointer(self):
        (self.state / "current").write_text("../other")
        self.assertIn("Run ID", self.cli("stop", ok=False))

    def test_unavailable_order(self):
        # Fresh frontend leaf, no external CA or real backend required.
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-subj", "/CN=localhost", "-keyout", "test.key", "-outform", "DER",
                        "-out", "order.der", "-days", "1"], check=True, cwd=self.home,
                       capture_output=True, timeout=10)
        env = dict(HOME=str(self.home), ROW_RUN=str(self.home), PATH=os.environ["PATH"],
                   ORDER_UPSTREAM="https://127.0.0.1:1")
        browser = os.getenv("ROW_BROWSER_PROBE") == "1"
        args = ["node", Path(__file__).with_name("manual.mjs").resolve(), "--probe"]
        if browser:
            args.append("--browser")
        result = subprocess.run(args,
                                cwd=self.home, env=env, timeout=20, capture_output=True)
        phase = json.loads((self.home / "screen.json").read_text())["phase"]
        self.assertEqual(result.returncode, 0, phase)
        self.assertEqual(phase, "HTTPS 200 / ORDER 502" + (" / CHROMIUM" if browser else ""))
        self.assertFalse((self.home / "login.json").exists())


if __name__ == "__main__":
    unittest.main()
