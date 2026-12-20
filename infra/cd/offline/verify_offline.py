"""Read-only checks for a staged offline demo inventory."""
import argparse
from datetime import datetime, timezone
import hashlib
from ipaddress import ip_address
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import sys
from urllib.parse import urlsplit
from uuid import uuid4

# Share the CP1 parser's duplicate-member rejection and sanitized errors.
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "release"))
from validate import read_json

BACKENDS = ("order", "inventory", "payment")
ARTIFACTS = (*BACKENDS, "frontend", "frontend-lockfile")
IMAGES = {
    "postgres": "postgres:16",
    "rabbitmq": "rabbitmq:4.4.1-management@sha256:096d7dbf919aa460f19c26ae553e2fd970cc3f468710402a4a980a8944de6173",
    "rabbitmq-bootstrap": "python:3.13-alpine@sha256:2d9aefe2fef018a7eb2c13064c89c71929800fd2e5dccdbf52ea5da5bb8d929a",
}
LOCAL = ("config", "tls-certificate", "tls-ca", "tls-key", "seed")
SHA = "[0-9a-f]{40}"
SUM = "[0-9a-f]{64}"
DIGEST = "sha256:" + SUM
SOURCE = r"(?:local-build|source-tree):[0-9a-f]{40}|actions:[1-9][0-9]*/[1-9][0-9]*"
DOCKER = ("docker", "--host", "unix:///var/run/docker.sock")


def matches(value, pattern):
    return isinstance(value, str) and re.fullmatch(pattern, value) is not None


def fields(value, names):
    if not isinstance(value, dict) or value.keys() != set(names.split()):
        raise ValueError("inventory fields do not match the documented shape")


def validate(data):
    fields(data, "kind baseline candidate build_mode frontend_mode artifacts images local project endpoint cache")
    if data["kind"] not in ("fixture", "observed") or not matches(data["baseline"], SHA):
        raise ValueError("invalid inventory kind or baseline SHA")
    fields(data["candidate"], "sha source")
    candidate = data["candidate"]
    if not matches(candidate["sha"], SHA) or (candidate["source"] is not None
            and not matches(candidate["source"], r"github-issue-comment:[1-9][0-9]*")):
        raise ValueError("invalid candidate revision or confirmation reference")
    if data["frontend_mode"] not in ("REAL", "MOCK") or data["build_mode"] not in ("prebuilt", "rebuild"):
        raise ValueError("invalid preparation mode")
    fields(data["artifacts"], " ".join(ARTIFACTS))
    for artifact in data["artifacts"].values():
        fields(artifact, "path sha256 revision source")
        for key, pattern in (("sha256", SUM), ("revision", SHA), ("source", SOURCE)):
            if artifact[key] is not None and not matches(artifact[key], pattern):
                raise ValueError("invalid artifact checksum, revision or source")
    fields(data["images"], " ".join(IMAGES))
    for name, image in data["images"].items():
        fields(image, "reference digest platform")
        pinned = IMAGES[name].partition("@")[2]
        if (image["reference"] != IMAGES[name]
                or (pinned and image["digest"] != pinned)
                or (image["digest"] is not None and not matches(image["digest"], DIGEST))
                or not matches(image["platform"], r"linux/(?:amd64|arm64)")):
            raise ValueError("invalid infrastructure image reference, digest or platform")
    fields(data["local"], " ".join(LOCAL))
    fields(data["cache"], "maven npm")
    for value in (*data["local"].values(), *data["cache"].values(),
                  *(entry["path"] for entry in data["artifacts"].values())):
        if value is not None and (not matches(value, r"[A-Za-z0-9_. /-]+")
                or Path(value).is_absolute() or ".." in Path(value).parts or value in ("", ".")):
            raise ValueError("paths must be stage-relative without traversal")
    if data["project"] is not None and not matches(data["project"], r"[a-z0-9][a-z0-9_-]{0,62}"):
        raise ValueError("invalid Compose project name")
    if data["endpoint"] is not None:
        try:
            endpoint = urlsplit(data["endpoint"])
            valid = (endpoint.scheme == "https" and ip_address(endpoint.hostname).is_loopback
                     and endpoint.port and not endpoint.username and not endpoint.password
                     and endpoint.path in ("", "/") and not endpoint.query and not endpoint.fragment)
        except (TypeError, ValueError, AttributeError):
            valid = False
        if not valid:
            raise ValueError("endpoint must be a loopback HTTPS origin with a port")


def staged(root, name):
    if name is None:
        return None
    path = (root / name).resolve()
    if path == root or not path.is_relative_to(root):
        raise ValueError("file resolves outside staging root")
    return path


def file_sha(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def tree_sha(path):
    files = []
    for directory, dirs, names in os.walk(path):
        for name in dirs + names:
            if (Path(directory) / name).is_symlink():
                raise ValueError("frontend artifact contains a symlink")
        for name in names:
            child = Path(directory) / name
            if not child.is_file():
                raise ValueError("frontend artifact contains a non-regular file")
            files.append(child)
    if not (path / "index.html").is_file():
        raise ValueError("frontend artifact is missing index.html")
    files.sort(key=lambda child: child.relative_to(path).as_posix())
    listing = [[child.relative_to(path).as_posix(), file_sha(child)] for child in files]
    return hashlib.sha256(json.dumps(listing, separators=(",", ":"), ensure_ascii=True).encode()).hexdigest()


def docker(*args):
    # Use the local socket explicitly. Never query a configured remote context,
    # publish, pull or start an image. Subprocess output is not copied to reports.
    return subprocess.run((*DOCKER, *args), capture_output=True, text=True, timeout=10,
                          env={"PATH": "/usr/local/bin:" + os.defpath, "LANG": "C.UTF-8"}, check=False)


def inspect_image(name, entry, record):
    metadata = '[{{json .Id}},{{json .RepoDigests}},{{json .Os}},{{json .Architecture}}]'
    result = docker("image", "inspect", "--format", metadata, entry["reference"])
    if result.returncode:
        missing = "no such image" in result.stderr.lower()
        record(name, "BLOCKED", "local image metadata", "image not preloaded" if missing else "inspect unavailable")
        return
    payload = json.loads(result.stdout)
    if not isinstance(payload, list) or len(payload) != 4:
        raise ValueError("invalid image metadata")
    image_id, refs, os_name, architecture = payload
    if refs is not None and (not isinstance(refs, list) or not all(isinstance(ref, str) for ref in refs)):
        raise ValueError("invalid repository digests")
    repository = IMAGES[name].split(":", 1)[0]
    official_names = {repository, "docker.io/library/" + repository}
    digests = set()
    for ref in refs or []:
        observed_repo, _, digest = ref.partition("@")
        if not observed_repo or not matches(digest, DIGEST):
            raise ValueError("invalid repository digest")
        if observed_repo in official_names:
            digests.add(digest)
    actual_platform = (f"{os_name}/{architecture}"
                       if all(matches(part, r"[a-z0-9]+") for part in (os_name, architecture)) else None)
    expected = {"reference": entry["reference"], "digest": entry["digest"], "platform": entry["platform"]}
    actual = {"repo_digests": sorted(digests),
              "image_id": image_id if matches(image_id, DIGEST) else None,
              "platform": actual_platform}
    if ((actual_platform and actual_platform != entry["platform"])
            or (entry["digest"] and digests and entry["digest"] not in digests)):
        record(name, "FAIL", expected, actual, "docker image inspect", "digest or platform mismatch")
    elif not all((entry["digest"], digests, actual["image_id"], actual_platform)):
        record(name, "BLOCKED", expected, actual, "docker image inspect", "missing expected or observed identity")
    else:
        record(name, "PASS", expected, actual, "docker image inspect")


def verify(data, root, with_docker=False):
    report = {"issue": 69, "run_id": uuid4().hex, "at": datetime.now(timezone.utc).isoformat(),
              "environment": {"kind": "offline-check", "os": platform.system(), "architecture": platform.machine()},
              "checks": [], "runtime": "NOT_RUN"}

    def record(component, status, expected, actual, source="local inventory", blocker=None):
        report["checks"].append(dict(component=component, status=status, expected=expected, actual=actual,
                                     evidence_source=source, blocker=blocker))

    try:
        validate(data)
        root = root.resolve()
        paths = {key: staged(root, data["artifacts"][key]["path"]) for key in ARTIFACTS}
        local = {key: staged(root, data["local"][key]) for key in LOCAL}
        cache = {key: staged(root, data["cache"][key]) for key in ("maven", "npm")}
    except (ValueError, OSError, RuntimeError):
        record("inventory-schema", "FAIL", "valid inventory and contained paths", "invalid shape, value or path")
        return finish(report)

    revision = data["candidate"]["sha"]
    report.update(baseline=data["baseline"], revision=revision, kind=data["kind"],
                  frontend_mode=data["frontend_mode"], build_mode=data["build_mode"])
    record("inventory-schema", "PASS", "valid inventory shape", "valid")
    confirmation = data["candidate"]["source"]
    record("candidate", "PASS" if confirmation and data["kind"] == "observed" else "BLOCKED",
           "confirmed candidate reference", confirmation, blocker=None if confirmation else "candidate not confirmed")
    backend_paths = set()
    backend_hashes = set()
    for name, path in paths.items():
        entry = data["artifacts"][name]
        expected = {key: entry[key] for key in ("sha256", "revision")}
        is_frontend = name == "frontend"
        if path is None or not (path.is_dir() if is_frontend else path.is_file()):
            record(name, "BLOCKED", expected, "artifact unavailable")
            continue
        try:
            actual = tree_sha(path) if is_frontend else file_sha(path)
        except (ValueError, OSError):
            record(name, "FAIL", expected, "artifact unreadable or invalid")
            continue
        if name in BACKENDS:
            duplicate = path in backend_paths or actual in backend_hashes
            backend_paths.add(path)
            backend_hashes.add(actual)
            if duplicate:
                record(name, "FAIL", expected, actual, blocker="duplicate backend artifact path or content")
                continue
        if (entry["sha256"] and actual != entry["sha256"]) or (entry["revision"] and entry["revision"] != revision):
            record(name, "FAIL", expected, actual, blocker="checksum or revision mismatch")
        elif (not all((entry["sha256"], entry["revision"], entry["source"])) or data["kind"] == "fixture"
              or (not entry["source"].startswith("actions:") and entry["source"].split(":")[1] != revision)
              or (name in BACKENDS and entry["source"].startswith("source-tree:"))):
            record(name, "BLOCKED", expected, actual, blocker="missing matching build provenance or fixture")
        else:
            record(name, "PASS", expected, actual, entry["source"])

    for name, path in local.items():
        present = path is not None and path.is_file()
        record(name, "PASS" if present else "BLOCKED", "local file exists",
               "present (contents unchecked)" if present else "missing")
    for name in ("project", "endpoint"):
        record(name, "PASS" if data[name] else "BLOCKED", "valid isolated configuration",
               "declared (not exercised)" if data[name] else "missing")
    for name, path in cache.items():
        if data["build_mode"] == "prebuilt":
            record(name, "NOT_RUN", "optional for prebuilt execution", "not required")
        else:
            try:
                present = path is not None and path.is_dir() and any(path.iterdir())
            except OSError:
                present = False
            record(name, "BLOCKED", "verified offline dependency closure",
                   "cache present; offline build not verified" if present else "cache missing")

    available = False
    if with_docker:
        try:
            available = docker("info", "--format", "{{.Driver}}").returncode == 0
        except (OSError, subprocess.SubprocessError):
            pass
    record("docker", ("PASS" if available else "BLOCKED") if with_docker else "NOT_RUN",
           "local daemon for preload check", "reachable" if available else "unavailable" if with_docker else "not requested")
    for name, entry in data["images"].items():
        if not available:
            record(name, "BLOCKED" if with_docker else "NOT_RUN", entry["reference"], "not inspected")
            continue
        try:
            inspect_image(name, entry, record)
        except (ValueError, TypeError, KeyError, OSError, subprocess.SubprocessError):
            record(name, "BLOCKED", entry["reference"], "image metadata unavailable")
    return finish(report)


def finish(report):
    pending = any(row["status"] == "NOT_RUN" and row["component"] not in ("maven", "npm")
                  for row in report["checks"])
    results = {row["status"] for row in report["checks"]}
    report["status"] = "FAIL" if "FAIL" in results else (
        "BLOCKED" if "BLOCKED" in results or pending else "PASS")
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inventory", type=Path)
    parser.add_argument("--stage", type=Path, required=True)
    parser.add_argument("--docker", action="store_true", help="inspect locally cached images only")
    args = parser.parse_args()
    try:
        data = read_json(args.inventory)
    except ValueError:
        data = None
    report = verify(data, args.stage, args.docker)
    print(json.dumps(report, indent=2))
    return {"PASS": 0, "FAIL": 1, "BLOCKED": 2}[report["status"]]


if __name__ == "__main__":
    raise SystemExit(main())
