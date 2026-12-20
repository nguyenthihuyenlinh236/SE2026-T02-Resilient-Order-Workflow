import copy
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import verify_offline as offline


class InventoryTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.data = offline.read_json(Path(offline.__file__).with_name("inventory.example.json"))
        self.sha = self.data["candidate"]["sha"]
        self.data["kind"] = "observed"
        self.data["candidate"]["source"] = "github-issue-comment:123"
        self.data.update(project="demo-local", endpoint="https://127.0.0.1:3443")
        for name, entry in self.data["artifacts"].items():
            path = self.root / name
            if name == "frontend":
                path.mkdir()
                (path / "index.html").write_text("demo")
                digest = offline.tree_sha(path)
            else:
                path.write_text(name)
                digest = offline.file_sha(path)
            entry.update(path=name, sha256=digest, revision=self.sha, source="local-build:" + self.sha)
        for name in self.data["local"]:
            (self.root / name).write_text("DO_NOT_ECHO_SECRET")
            self.data["local"][name] = name
        self.data["images"]["postgres"]["digest"] = "sha256:" + "a" * 64

    def observed_docker(self, *args):
        if args[0] == "info":
            return subprocess.CompletedProcess(args, 0, "vfs", "")
        expected = next(image for image in self.data["images"].values() if image["reference"] == args[-1])
        return subprocess.CompletedProcess(args, 0, json.dumps([
            "sha256:" + "f" * 64, [expected["reference"].split(":")[0] + "@" + expected["digest"]], "linux", "amd64",
        ]), "")

    def run_checks(self, with_docker=True):
        with patch.object(offline, "docker", side_effect=self.observed_docker):
            return offline.verify(self.data, self.root, with_docker)

    def status(self, report, name):
        return next(row["status"] for row in report["checks"] if row["component"] == name)

    def test_complete_inventory_and_redacted_report(self):
        result = self.run_checks()
        self.assertEqual(result["status"], "PASS")
        self.assertEqual(result["runtime"], "NOT_RUN")
        self.assertNotIn(str(self.root), json.dumps(result))
        self.assertNotIn("DO_NOT_ECHO_SECRET", json.dumps(result))

    def test_backend_artifacts_must_be_distinct(self):
        original = self.data["artifacts"]["inventory"].copy()
        order = self.root / "order"
        (self.root / "alias").symlink_to(order)
        (self.root / "copy").write_bytes(order.read_bytes())
        self.assertEqual(self.run_checks()["status"], "PASS")
        for path in ("order", "alias", "copy"):
            with self.subTest(path=path):
                self.data["artifacts"]["inventory"] = original | {
                    "path": path, "sha256": self.data["artifacts"]["order"]["sha256"],
                }
                report = self.run_checks()
                self.assertEqual(self.status(report, "inventory"), "FAIL")
                self.assertEqual(report["status"], "FAIL")

    def test_frontend_tree_uses_posix_string_order(self):
        expected_order = [("a.txt", b"file"), ("a/z.js", b"script"), ("index.html", b"page")]
        listing = [[name, hashlib.sha256(content).hexdigest()] for name, content in expected_order]
        expected = hashlib.sha256(json.dumps(listing, separators=(",", ":"), ensure_ascii=True)
                                  .encode("utf-8")).hexdigest()
        for index, entries in enumerate((expected_order, list(reversed(expected_order)))):
            with self.subTest(index=index):
                root = self.root / f"tree-{index}"
                for name, content in entries:
                    file = root / name
                    file.parent.mkdir(parents=True, exist_ok=True)
                    file.write_bytes(content)
                self.assertEqual(offline.tree_sha(root), expected)
                (root / "a.txt").write_bytes(b"changed")
                self.assertNotEqual(offline.tree_sha(root), expected)

    def test_digest_must_belong_to_expected_repository(self):
        digest = self.data["images"]["postgres"]["digest"]
        different = "sha256:" + "b" * 64
        cases = (
            (["postgres@" + digest], "PASS"),
            (["docker.io/library/postgres@" + digest], "PASS"),
            (["postgres@" + different], "FAIL"),
            (["example@" + digest], "BLOCKED"),
            (["example.org/library/postgres@" + digest], "BLOCKED"),
            (["docker.io/elsewhere/postgres@" + digest], "BLOCKED"),
            (["example@" + digest, "postgres@" + different], "FAIL"),
            ([], "BLOCKED"),
            (7, "BLOCKED"),
        )
        for refs, expected in cases:
            with self.subTest(refs=refs):
                def inspect(*args):
                    if args[-1] != "postgres:16":
                        return self.observed_docker(*args)
                    return subprocess.CompletedProcess(args, 0, json.dumps([
                        "sha256:" + "f" * 64, refs, "linux", "amd64",
                    ]), "")
                with patch.object(offline, "docker", side_effect=inspect):
                    report = offline.verify(self.data, self.root, with_docker=True)
                self.assertEqual(self.status(report, "postgres"), expected)

    def test_bad_structure_and_invalid_checksum(self):
        for key, value in (("baseline", "bogus-sha"), ("endpoint", "https://example.org:3443")):
            with self.subTest(key=key):
                self.assertEqual(offline.verify(self.data | {key: value}, self.root)["status"], "FAIL")
        without_seed = copy.deepcopy(self.data)
        del without_seed["local"]["seed"]
        self.assertEqual(offline.verify(without_seed, self.root)["status"], "FAIL")
        self.data["artifacts"]["order"]["sha256"] = "bogus"
        self.assertEqual(self.run_checks()["status"], "FAIL")

    def test_file_only_does_not_start_subprocess_or_network(self):
        with patch.object(subprocess, "run") as process, patch("socket.socket") as network:
            report = offline.verify(self.data, self.root)
        process.assert_not_called()
        network.assert_not_called()
        self.assertEqual(report["status"], "BLOCKED")
        self.assertEqual(self.status(report, "order"), "PASS")
        self.assertEqual(self.status(report, "postgres"), "NOT_RUN")

    def test_file_checksum_missing_artifact_and_missing_provenance(self):
        (self.root / "order").write_text("changed")
        (self.root / "inventory").unlink()
        self.data["artifacts"]["payment"]["source"] = None
        report = self.run_checks()
        self.assertEqual(self.status(report, "order"), "FAIL")
        self.assertEqual(self.status(report, "inventory"), "BLOCKED")
        self.assertEqual(self.status(report, "payment"), "BLOCKED")

    def test_fixture_cannot_pass_and_rebuild_requires_cache_evidence(self):
        self.data["kind"] = "fixture"
        self.data["build_mode"] = "rebuild"
        (self.root / "seed").unlink()
        (self.root / "tls-ca").unlink()
        report = self.run_checks()
        self.assertEqual(report["status"], "BLOCKED")
        for key in ("candidate", "frontend", "maven", "npm", "seed", "tls-ca"):
            self.assertEqual(self.status(report, key), "BLOCKED")

    def test_daemon_unavailable_and_missing_image(self):
        with patch.object(offline, "docker", side_effect=FileNotFoundError):
            report = offline.verify(self.data, self.root, with_docker=True)
        self.assertEqual(self.status(report, "docker"), "BLOCKED")
        self.assertEqual(self.status(report, "rabbitmq"), "BLOCKED")

        def missing(*args):
            if args[0] == "info":
                return self.observed_docker(*args)
            return subprocess.CompletedProcess(args, 1, "", "No such image: DO_NOT_ECHO_SECRET")

        with patch.object(offline, "docker", side_effect=missing):
            report = offline.verify(self.data, self.root, with_docker=True)
        self.assertEqual(self.status(report, "rabbitmq"), "BLOCKED")
        self.assertNotIn("DO_NOT_ECHO_SECRET", json.dumps(report))

    def test_digest_and_platform_mismatch(self):
        def mismatch(*args):
            if args[0] == "info":
                return self.observed_docker(*args)
            return subprocess.CompletedProcess(args, 0, json.dumps([
                "sha256:" + "f" * 64, ["example@sha256:" + "b" * 64], "linux", "arm64",
            ]), "")

        with patch.object(offline, "docker", side_effect=mismatch):
            report = offline.verify(self.data, self.root, with_docker=True)
        self.assertEqual(self.status(report, "rabbitmq"), "FAIL")
        self.assertEqual(report["status"], "FAIL")

    def test_escape_via_symlink(self):
        with tempfile.TemporaryDirectory() as outside:
            (self.root / "escape").symlink_to(outside)
            self.data["local"]["seed"] = "escape/seed"
            self.assertEqual(self.run_checks()["status"], "FAIL")

    def test_image_references_match_compose(self):
        root = Path(offline.__file__).resolve().parents[3]
        compose = (root / "docker-compose.yml").read_text()
        for reference in offline.IMAGES.values():
            self.assertIn("image: " + reference + "\n", compose)
