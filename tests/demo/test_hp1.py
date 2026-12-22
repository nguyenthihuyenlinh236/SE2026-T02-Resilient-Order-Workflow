"""Independent checks. Never starts a business transaction or touches user state."""
import fcntl
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from unittest.mock import patch

import hp1
import lifecycle as life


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

    def test_fake_result(self):
        run = self.state / ("run-" + "1" * 32)
        run.mkdir(mode=0o700)
        pointer = self.state / "current"
        pointer.write_text(run.name)
        self.assertIn("Chưa xác nhận", self.cli("reset", "--confirm", ok=False))
        (run / "result.txt").write_text("STOPPED")
        self.assertNotIn("STOPPED", self.cli("stop", ok=False))
        self.assertIn("--confirm", self.cli("reset", ok=False))
        self.cli("reset", "--confirm", ok=False)
        self.assertTrue(pointer.exists())
        self.assertTrue((run / "result.txt").is_file())

    def test_invalid_pointer(self):
        (self.state / "current").write_text("../other")
        self.assertIn("Run ID", self.cli("stop", ok=False))

    @unittest.skipUnless(os.getenv("ROW_FRONTEND_PROBE") == "1" or os.getenv("ROW_BROWSER_PROBE") == "1",
                         "requires isolated frontend runtime")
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


RID = "a" * 64
SESSION = "12345678-1234-1234-1234-123456789abc"
LOG = "Container testcontainers/ryuk:0.12.0 is starting: " + RID


class Cleanup(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        state = Path(tmp.name)
        self.folder = state / ("run-" + "2" * 32)
        self.folder.mkdir(mode=0o700)
        self.pointer = state / "current"
        self.pointer.write_text(self.folder.name)
        self.enterContext(patch.object(hp1, "STATE", state))
        self.inventory = {"id=" + "b" * 64: "foreign"}
        self.stub = self.enterContext(patch.object(life, "docker", side_effect=self.inspect))
        self.binding = life.bind(LOG, "engine")

    def inspect(self, *args):
        if args[0] == "info":
            return "engine"
        if args[0] == "container":
            self.assertEqual(args[-1], RID)
            return "/testcontainers-ryuk-" + SESSION
        self.assertEqual(args[:-1], ("ps", "-aq", "--no-trunc", "--filter"))
        return self.inventory.get(args[-1], "")

    def receipt(self):
        life.publish(self.folder, "STOPPED", binding=self.binding, launcher=99999999,
                     ticks=1, children="DRAINED", cleanup="PASS", lifecycle="STOP_REQUESTED", business="INCOMPLETE")

    def test_repeated_stop_reset_keep_history(self):
        self.receipt()
        hp1.stop()
        hp1.stop()
        hp1.reset()
        hp1.reset()
        self.assertFalse(self.pointer.exists())
        self.assertTrue((self.folder / "cleanup.json").exists())
        self.assertEqual(list(self.inventory.values()), ["foreign"])

    def test_live_container_blocks_reset(self):
        self.receipt()
        for key in ("id=" + RID, "label=" + life.SESSION + "=" + SESSION):
            self.inventory = {key: "live"}
            with self.assertRaises(RuntimeError):
                hp1.reset()
            self.assertTrue(self.pointer.exists())

    def test_inspection_failures(self):
        self.receipt()
        for error in (FileNotFoundError(), subprocess.TimeoutExpired("docker", 2),
                      subprocess.CalledProcessError(1, "docker")):
            self.stub.side_effect = error
            with self.assertRaises(type(error)):
                hp1.reset()
            self.assertTrue(self.pointer.exists())

    def test_stale_or_malformed(self):
        self.receipt()
        for data in ("{}", "{", '{"run":"other"}'):
            (self.folder / "cleanup.json").write_text(data)
            with self.assertRaises(RuntimeError):
                hp1.reset()
        self.assertTrue(self.pointer.exists())

    def test_marker_alone(self):
        (self.folder / "stop").touch()
        with self.assertRaises(RuntimeError):
            hp1.finish(self.folder, dict(lifecycle="STOP_REQUESTED", business="INCOMPLETE", cleanup="UNKNOWN"))
        self.assertEqual((self.folder / "result.txt").read_text(), "BLOCKED")
        with self.assertRaises(RuntimeError):
            hp1.reset()
        self.assertTrue(self.pointer.exists())

    def test_pid_reuse(self):
        with patch.object(life, "identity", side_effect=[(os.getpid(), 1), (os.getpid(), 2)]), \
                patch.object(life.signal, "pidfd_send_signal") as send:
            with self.assertRaises(RuntimeError):
                life.terminate(os.getpid(), 15)
            send.assert_not_called()

    def test_missing_or_ambiguous_binding(self):
        for log in ("", LOG + "\n" + LOG.replace(RID, "b" * 64)):
            with self.assertRaises(RuntimeError):
                life.bind(log, "engine")
        with self.assertRaises(RuntimeError):
            life.bind(LOG, "changed")

    def test_missing_picture_keeps_business_separate(self):
        facts = dict(lifecycle="EXIT", cleanup="PASS", exit=0)
        with patch.object(hp1, "business", return_value=True), self.assertRaises(RuntimeError):
            hp1.finish(self.folder, facts)
        self.assertEqual(facts["business"], "PASS")
        self.assertEqual((self.folder / "result.txt").read_text(), "FAIL")

    def test_launcher_error(self):
        self.assertEqual(hp1.execute(self.folder, ["/missing/h09"], "engine")["cleanup"], "UNKNOWN")

    def test_delayed_reaper_requires_both_session_and_ryuk_to_disappear(self):
        elapsed = 0
        def advance(seconds):
            nonlocal elapsed
            elapsed += seconds
            if elapsed >= 10:
                self.inventory.pop("label=" + life.SESSION + "=" + SESSION, None)
            if elapsed >= 12:
                self.inventory.pop("id=" + RID, None)

        self.inventory["label=" + life.SESSION + "=" + SESSION] = "postgres"
        self.inventory["id=" + RID] = RID
        with patch.object(life.time, "monotonic", lambda: elapsed), patch.object(life.time, "sleep", advance):
            life.empty(self.binding, wait=hp1.REAPER_WAIT)
        self.assertEqual(elapsed, 12)
        self.assertEqual(list(self.inventory.values()), ["foreign"])

    def test_process_tree(self):
        # Run the subreaper in its own interpreter. Every fixture also has a hard self-expiry.
        subprocess.run([sys.executable, "-B", "-c",
                        "from test_hp1 import *; exercise_tree(Path(sys.argv[1]))", self.folder],
                       cwd=Path(__file__).parent, check=True, timeout=18)


def exercise_tree(folder):
    life.supervise()
    log, session = LOG, SESSION
    def inspect(*args):
        return {'info':'engine', 'ps':'', 'container':'/testcontainers-ryuk-' + session}[args[0]]
    life.docker = inspect
    drain = life.drain
    life.drain = lambda p: drain(p, .3, 2)
    for expected, action in [
        ('BOOTSTRAP_TIMEOUT', ''),
        ('RUNTIME_TIMEOUT', 'signal.signal(signal.SIGTERM, signal.SIG_IGN)'),
        ('STOP_REQUESTED', 'time.sleep(.4); marker.touch()'),
        ('EXIT', 'time.sleep(.4); subprocess.Popen([sys.executable,"-c","import time;time.sleep(6)"],start_new_session=True);sys.exit(1)'),
    ]:
        marker = folder/'stop'
        marker.unlink(missing_ok=True)
        script = f'import signal,sys,time,subprocess;from pathlib import Path;marker=Path({str(marker)!r});print({log!r},flush=True);{action or "pass"};time.sleep(6)'
        result = hp1.execute(folder, [sys.executable,'-c',script], 'engine',
                             bootstrap=.6 if expected == 'BOOTSTRAP_TIMEOUT' else 3, runtime=1.5)
        assert result['lifecycle'] == expected and result['cleanup'] == 'PASS', result
        assert not life.has_children()
        if expected == 'RUNTIME_TIMEOUT':
            assert result['exit'] == -9
        if expected == 'STOP_REQUESTED':
            hp1.finish(folder, result)
            assert life.verified(folder) == 'STOPPED'
        else:
            try:
                hp1.finish(folder, result)
            except RuntimeError:
                assert (folder/'result.txt').read_text() == 'FAIL'
            else:
                raise AssertionError(result)
    with patch.object(hp1,'monitor',side_effect=KeyboardInterrupt):
        result = hp1.execute(folder, [sys.executable,'-c','import time;time.sleep(6)'], 'engine')
        assert result['lifecycle'] == 'INTERRUPTED' and result['cleanup'] == 'UNKNOWN'
        assert not life.has_children()


if __name__ == "__main__":
    unittest.main()
