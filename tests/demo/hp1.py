"""Local Linux rehearsal for #66. No production credentials or shared volumes."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "infra/cd/offline"))
from verify_offline import tree_sha

FRONT = ROOT / "frontend"
STATE = Path(os.environ.get("XDG_STATE_HOME", Path.home() / ".local/state")) / "row-hp1" / hashlib.sha256(os.fsencode(ROOT)).hexdigest()[:16]
MANIFEST = STATE / "manifest.json"
IMAGES = ("postgres:16-alpine", "testcontainers/ryuk:0.12.0")
SERVICES = ("order-service", "inventory-service", "payment-service")
TEST = "RealForwardWorkflowIntegrationTests#autonomousThreeServices"


def run(*cmd, cwd=ROOT, timeout=30, show=False):
    result = subprocess.run(cmd, cwd=cwd, check=True, timeout=timeout,
                            stdout=None if show else subprocess.PIPE, text=True)
    return result.stdout.strip() if result.stdout else ""


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def revision():
    require(not run("git", "status", "--porcelain"), "Checkout chưa sạch. Đối soát git status trước.")
    return dict(commit=run("git", "rev-parse", "HEAD"), tree=run("git", "rev-parse", "HEAD^{tree}"))


def tools():
    for name in ("mvn", "java", "javac", "keytool", "node", "npm", "openssl", "certutil", "docker", "chromium"):
        require(shutil.which(name), "Thiếu " + name)
    mvn = run("mvn", "-v").splitlines()
    require("Maven 3.9." in mvn[0] and any("Java version: 17." in line for line in mvn),
            "Cần Maven 3.9.x dùng Java 17")
    require(int(run("node", "-p", "process.versions.node.split('.')[0]")) >= 24, "Cần Node 24+")
    return dict(maven=mvn[:3], node=run("node", "-v"), npm=run("npm", "-v"),
                docker=run("docker", "version", "--format", "{{.Server.Version}}"),
                chromium=run("chromium", "--version"), openssl=run("openssl", "version"))


def inventory():
    images = {}
    for name in IMAGES:
        info = json.loads(run("docker", "image", "inspect", name))[0]
        require(info.get("RepoDigests"), "Thiếu registry digest " + name)
        images[name] = {key: info[key] for key in ("Id", "RepoDigests", "Architecture", "Os", "Size")}
    jars = {}
    for service in SERVICES:
        matches = list((ROOT / service / "target").glob("*-SNAPSHOT.jar"))
        require(len(matches) == 1 and not matches[0].is_symlink(), "Cần đúng một JAR " + service)
        jar = matches[0]
        jars[str(jar.relative_to(ROOT))] = hashlib.sha256(jar.read_bytes()).hexdigest()
    return dict(**revision(), tools=tools(), jars=jars, images=images,
                frontend=tree_sha(FRONT / "dist"),
                lock=hashlib.sha256((FRONT / "package-lock.json").read_bytes()).hexdigest())


def prepare():
    revision()
    tools()
    for name in IMAGES:
        run("docker", "pull", name, show=True, timeout=300)
    for args in (("ci",), ("run", "build"), ("run", "lint"), ("test",)):
        run("npm", *args, cwd=FRONT, timeout=120, show=True)
    run("mvn", "-B", "-ntp", "-pl", ",".join(SERVICES), "clean", "package",
        "-DskipTests", timeout=900, show=True)
    # Warm Surefire/JUnit without launching the opt-in business flow.
    run("mvn", "-B", "-ntp", "-pl", "order-service", "-Dtest=OrderServiceTests", "test",
        timeout=180, show=True)
    data = inventory()
    tmp = MANIFEST.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, indent=2) + "\n")
    tmp.replace(MANIFEST)
    print("Manifest", MANIFEST)


def verify():
    require(MANIFEST.is_file(), "Thiếu manifest. Chạy prepare khi có mạng.")
    expected = json.loads(MANIFEST.read_text())
    actual = inventory()
    changed = [k for k in actual if actual[k] != expected.get(k)]
    require(not changed, "Sai lệch " + ", ".join(changed) + ". Đối soát rồi prepare lại.")
    print("Đã kiểm lại SHA, JAR, dist, lock, images và toolchain", actual["commit"])
    require((FRONT / "e2e/hp1.mjs").is_file() and (FRONT / "dist/src/checkout/real.js").is_file(),
            "BLOCKED: thiếu checkout thật #249. Không chạy mock.")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["prepare", "verify"])
    args = parser.parse_args()
    os.umask(0o077)
    STATE.mkdir(parents=True, exist_ok=True)
    started = time.monotonic()
    try:
        {"prepare": prepare, "verify": verify}[args.action]()
    finally:
        print(f"{args.action}: {time.monotonic() - started:.1f}s")


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, ValueError, OSError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
