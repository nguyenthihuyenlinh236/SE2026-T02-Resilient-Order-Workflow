import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from validate import HERE, read_json, validate_manifest, validate_template


class ManifestTests(unittest.TestCase):
    def setUp(self):
        self.manifest = read_json(HERE / "manifest.synthetic.json")
        self.image = self.manifest["services"]["order-service"]

    def test_valid_fixture(self):
        validate_manifest(self.manifest)
        self.assertEqual(self.manifest["evidenceKind"], "synthetic")

    def test_missing_required_field(self):
        del self.manifest["workflowRunId"]
        with self.assertRaisesRegex(ValueError, "missing workflowRunId"):
            validate_manifest(self.manifest)

    def test_bad_sha_and_timestamp(self):
        self.manifest["sourceCommit"] = "abc"
        with self.assertRaisesRegex(ValueError, "sourceCommit"):
            validate_manifest(self.manifest)
        self.manifest["sourceCommit"] = self.image["shaTag"]
        self.manifest["builtAt"] = "2026-02-31T00:00:00Z"
        with self.assertRaisesRegex(ValueError, "builtAt"):
            validate_manifest(self.manifest)

    def test_tag_must_match_commit(self):
        for tag in ("latest", "b" * 40):
            with self.subTest(tag=tag):
                self.image["shaTag"] = tag
                with self.assertRaisesRegex(ValueError, "shaTag|full source SHA"):
                    validate_manifest(self.manifest)

    def test_digest_and_reference(self):
        self.image["digest"] = "sha256:abc"
        with self.assertRaisesRegex(ValueError, "digest"):
            validate_manifest(self.manifest)
        self.image["digest"] = "sha256:" + "f" * 64
        with self.assertRaisesRegex(ValueError, "reference must match"):
            validate_manifest(self.manifest)
        self.image["imageReference"] = self.image["imageRepository"] + ":latest"
        with self.assertRaisesRegex(ValueError, "imageReference"):
            validate_manifest(self.manifest)

    def test_required_service_set(self):
        services = self.manifest["services"]
        del services["order-service"]
        with self.assertRaisesRegex(ValueError, "missing order-service"):
            validate_manifest(self.manifest)
        services["order-service"] = self.image
        services["notification-service"] = self.image
        with self.assertRaisesRegex(ValueError, "unexpected member"):
            validate_manifest(self.manifest)

    def test_failed_or_unrun_checks(self):
        for field in ("verify", "smoke"):
            for result in ("FAIL", "NOT_RUN"):
                with self.subTest(field=field, result=result):
                    self.manifest[field] = result
                    with self.assertRaisesRegex(ValueError, field):
                        validate_manifest(self.manifest)
                    self.manifest[field] = "PASS"

    def test_duplicate_service_member_and_bad_json(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "manifest.json"
            for invalid in ('{"services":{"order-service":{},"order-service":{}}}', '{'):
                with self.subTest(invalid=invalid):
                    path.write_text(invalid)
                    with self.assertRaises(ValueError):
                        read_json(path)

    def test_cli_fail_closed_without_echoing_input(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "manifest.json"
            self.manifest["extra"] = "sensitive-test-marker"
            path.write_text(json.dumps(self.manifest))
            result = subprocess.run(
                [sys.executable, "-B", str(HERE / "validate.py"), "--manifest", str(path)],
                capture_output=True, text=True,
            )
            self.assertEqual(result.returncode, 1)
            self.assertIn("unexpected member", result.stderr)
            self.assertNotIn("sensitive-test-marker", result.stderr)


class TemplateTests(unittest.TestCase):
    def test_inert_template(self):
        validate_template(HERE / "backend-release.yml.example")

    def test_active_location_and_extension(self):
        template = HERE / "backend-release.yml.example"
        with tempfile.TemporaryDirectory() as folder:
            active = Path(folder) / ".github" / "workflows"
            active.mkdir(parents=True)
            for path in (active / template.name, Path(folder) / "release.yml"):
                path.write_bytes(template.read_bytes())
                with self.assertRaises(ValueError):
                    validate_template(path)

    def test_reject_triggers_jobs_and_write_permissions(self):
        template = HERE / "backend-release.yml.example"
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / template.name
            for key, value in (
                ("on", {"push": {"branches": ["dev"]}}),
                ("on", {"workflow_dispatch": {}}),
                ("jobs", {"publish": {"steps": [{"run": "docker push example"}]}}),
                ("permissions", {"contents": "read", "packages": "write"}),
            ):
                with self.subTest(key=key, value=value):
                    data = read_json(template)
                    data[key] = value
                    path.write_text(json.dumps(data))
                    with self.assertRaises(ValueError):
                        validate_template(path)
