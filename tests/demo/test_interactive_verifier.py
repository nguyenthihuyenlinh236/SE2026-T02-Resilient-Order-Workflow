import os
import json
import hashlib
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import hp1


class InteractiveVerifier(unittest.TestCase):

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)

        self.root = Path(tmp.name)
        self.driver = self.root / hp1.DRIVER
        self.driver.parent.mkdir(parents=True)
        self.driver.write_text("test.browser.checkout")

        self.commit = "a" * 40
        self.tree = "b" * 40
        self.payment_tree = "c" * 40

        self.env = {
            "ROW_INTERACTIVE_COMMIT": self.commit,
            "ROW_INTERACTIVE_TREE": self.tree,
            "ROW_INTERACTIVE_DRIVER_SHA256":
                hashlib.sha256(self.driver.read_bytes()).hexdigest(),
            "ROW_D01_TREE": self.payment_tree
        }

        self.dirty = False
        self.changed = ""

        self.enterContext(patch.dict(os.environ, self.env))
        self.enterContext(patch.object(hp1, "ROOT", self.root))
        self.enterContext(patch.object(hp1, "INTERACTIVE", True))
        self.enterContext(patch.object(hp1, "WITH_HP2", False))
        self.enterContext(patch.object(hp1, "run", self.fake_git))

    def fake_git(self, *args):
        if "status" in args:
            return " M changed" if self.dirty else ""
        if "rev-parse" in args:
            return {
                "HEAD": self.commit,
                "HEAD^{tree}": self.tree,
                hp1.D01_COMMIT + "^{tree}": self.payment_tree
            }[args[-1]]
        if "merge-base" in args:
            return ""
        if "diff" in args:
            return self.changed if self.changed in args else ""
        raise AssertionError(args)

    def test_valid(self):
        result = hp1.interactive_provenance()
        self.assertEqual(result["profile"], "interactive-d01")

    def test_dirty(self):
        self.dirty = True
        with self.assertRaises(RuntimeError):
            hp1.interactive_provenance()

    def test_invalid_bindings(self):
        for key in self.env:
            with self.subTest(key=key):
                with patch.dict(os.environ, {key: "0" * len(self.env[key])}):
                    with self.assertRaises(RuntimeError):
                        hp1.interactive_provenance()

    def test_missing_bindings(self):
        for key in self.env:
            with self.subTest(key=key):
                with patch.dict(os.environ, {key: ""}):
                    with self.assertRaises(RuntimeError):
                        hp1.interactive_provenance()

    def test_driver_modified(self):
        self.driver.write_text("changed")
        with self.assertRaises(RuntimeError):
            hp1.interactive_provenance()

    def test_payment_modified(self):
        self.changed = "payment-service"
        with self.assertRaises(RuntimeError):
            hp1.interactive_provenance()

    def test_frontend_modified(self):
        self.changed = "frontend"
        with self.assertRaises(RuntimeError):
            hp1.interactive_provenance()

    def test_hp2_incompatible(self):
        with patch.object(hp1, "WITH_HP2", True):
            with self.assertRaises(RuntimeError):
                hp1.interactive_provenance()

    def test_stale_manifest(self):
        manifest = self.root / "manifest.json"
        manifest.write_text(json.dumps({
            "profile": "interactive-d01",
            "commit": "old"
        }))

        with patch.object(hp1, "MANIFEST", manifest), \
             patch.object(hp1, "inventory", return_value={
                 "profile": "interactive-d01",
                 "commit": self.commit
             }):
            with self.assertRaises(RuntimeError):
                hp1.verify()

    def test_missing_manifest(self):
        with patch.object(hp1, "MANIFEST", self.root / "missing"):
            with self.assertRaises(RuntimeError):
                hp1.verify()


if __name__ == "__main__":
    unittest.main()
