"""Local Linux rehearsal for #66. No production credentials or shared volumes."""
import argparse
import tempfile
from datetime import datetime
import fcntl
import http.client
import re
import shlex
import lifecycle as life
import ssl
import uuid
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
REAPER_WAIT = 30
WITH_HP2 = False
INTERACTIVE = False
SHOW_BALANCE = False
UNIFIED = False
FAST = False


def dispatch_config(fast, unified, mode):
    require(mode == ("fast" if fast else "default"), "Dispatcher mode mismatch")
    require(not fast or unified, "Fast requires unified checkout")
    return {"dispatch_mode": mode, "dispatch_seconds": 2 if fast else 20}

HP2_BROKER = "rabbitmq@sha256:096d7dbf919aa460f19c26ae553e2fd970cc3f468710402a4a980a8944de6173"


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


DRIVER = "order-service/src/test/java/com/example/orderworkflow/order/RealForwardWorkflowIntegrationTests.java"

D01_COMMIT = "18c4e9ac7f8666795dfcf0e3d4a7d0f76aae400b"

def interactive_provenance():
    require(INTERACTIVE and not WITH_HP2,
            "Invalid interactive profile")

    current = revision()

    commit = current["commit"]
    tree = current["tree"]

    expected_commit = os.environ.get("ROW_INTERACTIVE_COMMIT", "")
    expected_tree = os.environ.get("ROW_INTERACTIVE_TREE", "")
    expected_driver = os.environ.get("ROW_INTERACTIVE_DRIVER_SHA256", "")
    expected_d01_tree = os.environ.get("ROW_D01_TREE", "")

    require(re.fullmatch(r"[0-9a-f]{40}", expected_commit)
            and commit == expected_commit,
            "Interactive commit mismatch")

    require(re.fullmatch(r"[0-9a-f]{40}", expected_tree)
            and tree == expected_tree,
            "Interactive tree mismatch")

    driver = ROOT / DRIVER

    require(driver.is_file() and not driver.is_symlink(),
            "Invalid interactive driver")

    digest = hashlib.sha256(driver.read_bytes()).hexdigest()

    require(re.fullmatch(r"[0-9a-f]{64}", expected_driver)
            and digest == expected_driver,
            "Interactive driver checksum mismatch")

    d01_tree = run("git", "rev-parse", D01_COMMIT + "^{tree}")

    require(re.fullmatch(r"[0-9a-f]{40}", expected_d01_tree)
            and d01_tree == expected_d01_tree,
            "D01 tree mismatch")

    run("git", "merge-base", "--is-ancestor", D01_COMMIT, commit)

    require(not run("git", "diff", "--name-only",
                    D01_COMMIT, commit, "--", "payment-service"),
            "Payment D01 source mismatch")

    require(not run("git", "diff", "--name-only",
                    "origin/dev", commit, "--", "frontend"),
            "Interactive frontend differs from origin/dev")

    return dict(
        profile="interactive-d01",
        show_balance=SHOW_BALANCE,
        **({"unified": True} if UNIFIED else {}),
        integration_commit=commit,
        integration_tree=tree,
        driver_sha256=digest,
        payment_commit=D01_COMMIT,
        payment_tree=d01_tree
    )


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
    if WITH_HP2:
        probe = ROOT / "notification-service/target/test-classes/h08/Hp2Probe.class"
        require(probe.is_file() and not probe.is_symlink(),
                "Missing Notification HP2 probe")
        jars[str(probe.relative_to(ROOT))] = hashlib.sha256(probe.read_bytes()).hexdigest()
    provenance = interactive_provenance() if INTERACTIVE else {}
    if UNIFIED:
        worker = ROOT / "tests/demo/recovery.cjs"
        require(worker.is_file() and not worker.is_symlink(), "Missing recovery worker")
        run("git", "cat-file", "-e", "c9b90e73bd835b2e22e8d4639d972ac557ef5138^{commit}")
        provenance.update(dispatch_config(FAST, UNIFIED, os.getenv("ROW_DEMO_MODE", "default")))
        provenance["recovery_sha256"] = hashlib.sha256(worker.read_bytes()).hexdigest()
        provenance["payment_subtree"] = run("git", "rev-parse", "HEAD:payment-service")
        require(provenance["payment_subtree"] == "2e176d74227c4d86097643a2eb357db673336728",
                "Unexpected Payment subtree")

    return dict(**revision(), **provenance,
                tools=tools(), jars=jars, images=images,
                frontend=tree_sha(FRONT / "dist"),
                lock=hashlib.sha256((FRONT / "package-lock.json").read_bytes()).hexdigest())


def prepare():
    revision()
    if INTERACTIVE:
        interactive_provenance()
    tools()
    MANIFEST.unlink(missing_ok=True)
    for name in IMAGES:
        run("docker", "pull", name, show=True, timeout=300)
    for args in (("ci",), ("run", "build"), ("run", "lint"), ("test",)):
        run("npm", *args, cwd=FRONT, timeout=120, show=True)
    run("mvn", "-B", "-ntp", "-pl", ",".join(SERVICES), "clean", "package",
        "-DskipTests", timeout=900, show=True)
    # Warm Surefire/JUnit without launching the opt-in business flow.
    run("mvn", "-B", "-ntp", "-pl", "order-service", "-Dtest=OrderServiceTests", "test",
        timeout=180, show=True)
    run("mvn", "-o", "-B", "-ntp", "-pl", "order-service", "-Dtest=OrderServiceTests", "test",
        timeout=180, show=True)
    data = inventory()
    tmp = MANIFEST.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, indent=2) + "\n")
    tmp.replace(MANIFEST)
    print("Manifest", MANIFEST)


def verify():
    require(MANIFEST.is_file(), "Thiếu manifest. Chạy prepare khi có mạng.")
    require(not MANIFEST.is_symlink(), "Invalid manifest")
    expected = json.loads(MANIFEST.read_text())
    require(isinstance(expected, dict), "Invalid manifest content")
    actual = inventory()

    if INTERACTIVE:
        require(expected.get("profile") == "interactive-d01",
                "Interactive manifest profile mismatch")
        require(expected == actual,
                "Interactive manifest stale or modified")
    else:
        require("profile" not in expected,
                "Unexpected interactive manifest")

    changed = [k for k in actual if actual[k] != expected.get(k)]
    require(not changed, "Sai lệch " + ", ".join(changed) + ". Đối soát rồi prepare lại.")
    print("Đã kiểm lại SHA, JAR, dist, lock, images và toolchain", actual["commit"])
    require((FRONT / "e2e/hp1.mjs").is_file() and (FRONT / "dist/src/checkout/real.js").is_file(),
            "BLOCKED: thiếu checkout thật #249. Không chạy mock.")
    driver = "order-service/src/test/java/com/example/orderworkflow/order/RealForwardWorkflowIntegrationTests.java"
    if INTERACTIVE:
        interactive_provenance()
    else:
        require(not run("git", "diff", "--name-only", "origin/dev", "HEAD", "--", "frontend", driver),
                "BLOCKED: checkout hoặc driver chưa khớp origin/dev")
    require("test.browser.checkout" in (ROOT / driver).read_text(), "Thiếu adapter H08/#249")


def active():
    pointer = STATE / "current"
    require(not pointer.is_symlink(), "Sai current")
    if pointer.exists():
        name = pointer.read_text().partition(" ")[0]
        require(re.fullmatch("run-[0-9a-f]{32}", name), "Run ID không hợp lệ")
        folder = STATE / name
        require(folder.is_dir() and not folder.is_symlink()
                and folder.stat().st_uid == os.getuid() and not folder.stat().st_mode & 0o077, "Thư mục run không hợp lệ")
        return folder


def screen(folder):
    path = folder / "screen.json"
    return json.loads(path.read_text()) if path.is_file() else {}


def status():
    folder = active()
    if not folder:
        print("Không có run")
        return
    print(folder.name)
    result = folder / "result.txt"
    if result.is_file():
        print(life.verified(folder))
        if (folder / "evidence.txt").is_file():
            print((folder / "evidence.txt").read_text().strip())
        return
    info = screen(folder)
    print(info.get("phase", "Đang đợi JVM, PostgreSQL, Order và Inventory"), info.get("orderId", ""))
    if info.get("origin"):
        print(info["origin"])
    if info.get("phase") in ("LOGIN", "CUSTOMER", "PENDING"):
        # Never follow a status file to a remote address.
        require(re.fullmatch(r"https://127\.0\.0\.1:[0-9]{1,5}", info["origin"]), "Sai origin")
        context = ssl.create_default_context(cafile=str(folder / "frontend.pem"))
        connection = http.client.HTTPSConnection(info["origin"][8:], timeout=4, context=context)
        try:
            connection.request("GET", "/api/v1/auth/csrf")
            require(connection.getresponse().status == 200, "Order/CSRF không sẵn sàng")
        finally:
            connection.close()
        print("Frontend → Order HTTPS 200. Xem readiness Payment bên dưới sau Reserve.")
    progress(folder)


def progress(folder):
    logs = list(folder.glob("private-*/junit-*/workflow.log"))
    if logs:
        for line in logs[0].read_text(errors="replace").splitlines():
            if line.startswith("forward45 ") and ("readiness=200" in line or "Gate=ACCEPTED" in line):
                print(line)


def hp2_evidence(output, lines, order):
    raw, = [line.removeprefix("h08 scoped ")
            for line in output.splitlines()
            if line.startswith("h08 scoped ")]
    data = json.loads(raw)
    hp1 = data["hp1"]
    event = hp1["event_id"]
    trace = hp1["correlation_id"]

    if not (
        hp1["source"] == "cross-service-runtime"
        and hp1["order_id"] == order
        and hp1["status"] == "CONFIRMED"
        and hp1["replay_unchanged"] is True
        and all(type(hp1[k]) is int and hp1[k] == 1
                for k in ("debits", "commits", "outbox_count"))
        and sum(s.startswith(f"forward45 event={event} ")
                for s in lines) == 1
        and sum(s.startswith(
            f"forward45 CONFIRMED trace={trace} order={order} ")
                for s in lines) == 1
    ):
        raise ValueError("HP2 Order identity mismatch")

    delivery, commit, ack = (
        data[k] for k in ("delivery", "intake_commit", "ack"))
    channel = data["channel"]

    if not (
        data["confirm_ack"] is True
        and data["returned"] is False
        and delivery["event_id"] == event
        and all(delivery[k] == commit[k] == ack[k]
                for k in ("event_id", "channel_session", "tag"))
        and delivery["channel_session"] == channel["session"]
        and all(type(p[k]) is int and p[k] > 0
                for p in (delivery, commit, ack)
                for k in ("tag", "seq"))
        and delivery["seq"] < commit["seq"] < ack["seq"]
        and ack["multiple"] is False
        and all(type(channel[k]) is int and channel[k] == 1
                for k in ("ack", "deliver"))
    ):
        raise ValueError("HP2 internal ACK mismatch")

    if not (
        data["states"] == ["PENDING", "UNKNOWN", "SENT"]
        and [a["outcome"] for a in data["history"]]
            == ["UNKNOWN", "SENT"]
        and isinstance(data["receipt"], dict)
        and data["receipt"]
        and data["receipt"]["notification_id"]
            == data["notification_id"]
            == f"notification:{event}:OrderConfirmed:internal"
    ):
        raise ValueError("HP2 recovery mismatch")

    return (f"HP2 internal-only order={order} event={event} "
            "publisher_confirm=true commit_before_ack=true "
            "PENDING -> UNKNOWN -> SENT receipt=true")


def interactive_business(folder, code):
    output = (folder / "maven.log").read_text(errors="replace")

    if code != 0:
        return False

    if "BUILD SUCCESS" not in output:
        return False

    if "Tests run: 1, Failures: 0, Errors: 0, Skipped: 0" not in output:
        return False

    lines = output.splitlines()
    if UNIFIED:
        modes = [line for line in lines if line.startswith("forward45 D01 DISPATCH_SECONDS=")]
        if modes != [f"forward45 D01 DISPATCH_SECONDS={2 if FAST else 20}"]:
            return False

    terminal = [
        line for line in lines
        if line == "forward45 D01 UI SESSION PASS orders=3"
    ]

    if len(terminal) != 1:
        return False

    pattern = re.compile(
        r"forward45 D01 MULTI PASS round=(\d+) "
        r"order=(ORD-[a-f0-9-]{36}) "
        r"quantity=(\d+) balance=(\d+\.\d{2}) "
        r"sold=(\d+) debits=(\d+) "
        r"admissions=(\d+) outbox=(\d+)"
    )

    rows = [
        match for line in lines
        if (match := pattern.fullmatch(line))
    ]

    if len(rows) != 3:
        return False

    from decimal import Decimal

    identities = set()
    sold = 0
    evidence = []

    for n, row in enumerate(rows, 1):
        number, order, quantity, balance, stock, debit, admission, outbox = row.groups()

        if int(number) != n or order in identities:
            return False

        identities.add(order)

        quantity = int(quantity)

        if quantity <= 0:
            return False

        sold += quantity

        if sold > 10 or int(stock) != sold:
            return False

        expected = Decimal("1000.00") - Decimal("100.00") * sold

        if Decimal(balance) != expected:
            return False

        if any(int(x) != n for x in (debit, admission, outbox)):
            return False

        path = folder / f"order-{n}.json"

        if not path.is_file() or path.is_symlink():
            return False

        info = json.loads(path.read_text())

        if not (
            info["phase"] == "GET/UI CONFIRMED"
            and type(info["round"]) is int
            and info["round"] == n
            and info["orderId"] == order
            and info["pendingShot"] is True
            and info["confirmedShot"] is True
        ):
            return False

        for phase in ("PENDING", "CONFIRMED"):
            image = folder / f"order-{n}-{phase}.png"

            if not image.is_file() or image.is_symlink():
                return False

            if not image.read_bytes().startswith(b"\x89PNG\r\n\x1a\n"):
                return False

        evidence.append(row.group(0))

    if UNIFIED:
        losses = 0
        event_ids = set()
        for n, row in enumerate(rows, 1):
            proof = json.loads((folder / f"order-{n}-proof.json").read_text())
            if not (proof["orderId"] == row.group(2) and proof["round"] == n
                    and proof["quantity"] == int(row.group(3))
                    and proof["balance"] == row.group(4)
                    and proof["sold"] == int(row.group(5))
                    and proof["debits"] == proof["outbox"] == n
                    and proof["eventId"] not in event_ids
                    and proof["visibleBalance"]
                    and type(proof["replayedAfterLoss"]) is bool):
                return False
            event_ids.add(proof["eventId"])
            if proof["replayedAfterLoss"] != (n == 2):
                return False
            if proof["replayedAfterLoss"]:
                for phase in ("BEFORE-LOSS", "LOST-202"):
                    if not (folder / f"order-{n}-{phase}.png").read_bytes().startswith(b"\x89PNG\r\n\x1a\n"):
                        return False
                losses += 1
                evidence.append(f"Unified replay order={row.group(2)} event={proof['eventId']} trace={proof['trace']}")
        if not (folder / "queue.json").is_file():
            return False
        if (folder / "queue.json").is_file():
            queue = json.loads((folder / "queue.json").read_text())
            if queue != [2, 3, 4, 0, 1, 5]:
                return False
            results = json.loads((folder / "batch.json").read_text())
            if (folder / "worker-exit.txt").read_text() != "0" or not results or len(results) != len(queue):
                return False
            for k, item in zip(queue, results):
                if item["result"] != "PASS" or item["screens"] != "OK" or not re.fullmatch("run-[a-zA-Z0-9_-]+",item["run"]):
                    return False
                path = folder / "recovery" / item["run"]
                if hashlib.sha256((path/"SHA256SUMS").read_bytes()).hexdigest() != item["checksum"]:
                    return False
                meta = json.loads((path/"run.json").read_text())
                manifest = json.loads((folder / "manifest.json").read_text())
                if (meta.get("screens") != "OK" or meta["commit"] != manifest["commit"]
                        or meta["tree"] != manifest["tree"] or meta["script"] != manifest["recovery_sha256"]
                        or not (path / "final.png").read_bytes().startswith(b"\x89PNG\r\n\x1a\n")):
                    return False
                if meta["id"] != k or meta["result"] != "PASS" or meta["exit"] != 0:
                    return False
                evidence.append(item["scenario"] + " PASS " + item["run"])
        if losses == 0:
            return False

    evidence.extend(terminal)

    (folder / "evidence.txt").write_text(
        "\n".join(evidence) + "\n"
    )

    return True


def business(folder, code):
    if INTERACTIVE:
        return interactive_business(folder, code)
    output = (folder / "maven.log").read_text(errors="replace")
    lines = [line for line in output.splitlines() if line.startswith("forward45 ")
             and not line.startswith("forward45 browser ")]
    info = screen(folder)
    order = info.get("orderId", "")
    passed = (code == 0 and info.get("phase") == "GET/UI CONFIRMED" and order
              and "Tests run: 1, Failures: 0, Errors: 0, Skipped: 0" in output
              and any("CONFIRMED trace=" in s and f"order={order} " in s for s in lines)
              and any("autonomous Order restart unchanged" in s for s in lines))
    if passed and WITH_HP2:
        lines.append(hp2_evidence(output, lines, order))
    if passed:
        created = datetime.fromisoformat(info["createdAt"])
        event = next(line for line in lines if line.startswith("forward45 event="))
        confirmed = datetime.fromisoformat(event.split(" confirmed=")[1].split()[0])
        lines.append(f"Create → DB CONFIRMED: {(confirmed - created).total_seconds():.2f}s")
        lines.append(f"Create → UI CONFIRMED: {info['time']/1000 - created.timestamp():.2f}s")
        (folder / "evidence.txt").write_text("\n".join(lines) + "\n")
    return bool(passed)


def monitor(folder, proc, engine, facts, bootstrap=100, runtime=320):
    before = time.monotonic()
    phase = None
    worker = None
    done = False
    while proc.poll() is None:
        if (folder / "stop").exists():
            return "STOP_REQUESTED"
        age = time.monotonic() - before
        info = screen(folder)
        if info.get("phase") != phase:
            phase = info.get("phase")
            if UNIFIED and str(phase).startswith("FAIL:"):
                print("reason",info.get("reason","UNKNOWN"),flush=True)
            print(f"{age:.1f}s", phase, info.get("origin", ""), info.get("orderId", ""), flush=True)
        if UNIFIED and not done and (folder / "queue.json").is_file():
            if worker is None:
                with (folder / "recovery.log").open("w") as log:
                    worker = subprocess.Popen(["node", str(ROOT / "tests/demo/recovery.cjs"), str(folder)],
                        cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
            if worker.poll() is not None:
                life.atomic(folder / "worker-exit.txt", str(worker.returncode))
                done = True
        if age > runtime:
            return "RUNTIME_TIMEOUT"
        if not phase and age > bootstrap:
            return "BOOTSTRAP_TIMEOUT"
        if not facts.get("binding"):
            output = (folder / "maven.log").read_text(errors="replace")
            if life.RYUK.search(output):
                facts["binding"] = life.bind(output, engine)
        time.sleep(.25)
    return "EXIT"


def execute(folder, argv, engine, **limits):
    proc = None
    facts = dict(cleanup="UNKNOWN", lifecycle="LAUNCH_ERROR", business="INCOMPLETE")
    errors = (OSError, ValueError, RuntimeError, subprocess.SubprocessError)
    try:
        with (folder / "maven.log").open("w") as log:
            proc = subprocess.Popen(argv, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT,
                                    start_new_session=True)
            facts.update(launcher=proc.pid, ticks=life.identity(proc.pid)[1], lifecycle="INSPECTION_ERROR")
            facts["lifecycle"] = monitor(folder, proc, engine, facts, **limits)
    except KeyboardInterrupt:
        facts["lifecycle"] = "INTERRUPTED"
    except errors as error:
        facts["error"] = type(error).__name__
    finally:
        try:
            if proc:
                life.drain(proc)
                facts.update(exit=proc.returncode, children="DRAINED")
                binding = facts.get("binding")
                output = (folder / "maven.log").read_text(errors="replace")
                require(binding and set(life.RYUK.findall(output)) == {binding["ryuk"]},
                        "Thiếu binding Ryuk duy nhất")
                # Ryuk may still be waiting for reconnection after the JVM exits.
                life.empty(binding, wait=REAPER_WAIT)
                require(not life.has_children(), "Còn tiến trình")
                if "error" not in facts:
                    facts["cleanup"] = "PASS"
        except errors as error:
            facts["inspection"] = str(error) if isinstance(error, RuntimeError) else type(error).__name__
        finally:
            (folder / "login.json").unlink(missing_ok=True)
    return facts


def finish(folder, facts):
    label = "BLOCKED"
    if facts["lifecycle"] == "EXIT":
        facts["business"] = "FAIL"
        try:
            if business(folder, facts["exit"]):
                facts["business"] = "PASS"
        except (KeyError, ValueError, OSError, StopIteration, IndexError, TypeError):
            facts["error"] = "Incomplete oracle"
    if facts["cleanup"] == "PASS":
        label = "STOPPED" if facts["lifecycle"] in ("STOP_REQUESTED", "INTERRUPTED") else "FAIL"
        if facts["business"] == "PASS" and INTERACTIVE:
            label = "PASS"
        elif facts["business"] == "PASS":
            info = screen(folder)
            if all(info.get(flag) is True and (folder / name).is_file()
                   and not (folder / name).is_symlink() and (folder / name).stat().st_size
                   for flag, name in (("pendingShot", "PENDING.png"), ("confirmedShot", "CONFIRMED.png"))):
                label = "PASS"
            else:
                facts["error"] = "Missing screenshot"
    life.publish(folder, label, **facts)
    print(label, facts["lifecycle"], "cleanup", facts["cleanup"], facts.get("inspection", facts.get("error", "")))
    require(label in ("PASS", "STOPPED"), f"Kiểm tra cleanup.json và log riêng tại {folder}")


def start():
    require(not active(), "Cần xác minh cleanup và reset --confirm trước")
    verify()
    life.supervise()
    engine = life.daemon()
    require(os.getenv("DISPLAY"), "Cần phiên đồ họa Linux X11 (DISPLAY)")
    folder = STATE / ("run-" + uuid.uuid4().hex)
    folder.mkdir()
    shutil.copyfile(MANIFEST, folder / "manifest.json")
    # The #249 driver clears ambient variables. Pass only the local X11 display to the observer.
    launcher = folder / "present"
    auth = os.environ.get("XAUTHORITY", str(Path.home() / ".Xauthority"))
    argv = ["env", f"DISPLAY={os.environ['DISPLAY']}", f"XAUTHORITY={auth}", f"ROW_RUN={folder}",
            shutil.which("node"), str(ROOT / "tests/demo/manual.mjs")]
    if INTERACTIVE:
        argv.append("--interactive")
        if SHOW_BALANCE:
            argv.append("--show-balance")
            if UNIFIED:
                argv.append("--unified")
    launcher.write_text("#!/bin/sh\nexec " + shlex.join(argv) + "\n")
    launcher.chmod(0o700)
    life.atomic(STATE / "current", folder.name)
    print(f"Run {folder}. Đợi LOGIN rồi mở login.json riêng tư. Không chiếu mật khẩu.", flush=True)
    work = tempfile.mkdtemp(dir=folder, prefix="private-")
    facts = execute(folder, ["mvn", "-o", "-B", "-ntp", "-pl", "order-service",
        "-Dtest=" + TEST, "-Dtest.real.forward.workflow=true", "-Dtest.browser.checkout=true",
        *(["-Dtest.demo.unified=true", "-Dtest.demo.dispatch=" + ("fast" if FAST else "default")]
          if UNIFIED else []),
        *(["-Dtest.demo.balance=true"] if SHOW_BALANCE else []),
        *(["-Dtest.demo.interactive=true"] if INTERACTIVE else []),
        *(["-Dtest.h08.internal=true", "-Dtest.h08.scope=internal-only"]
          if WITH_HP2 else []),
        "-Dcheckout.node=" + str(launcher), f'-DargLine="-Djava.io.tmpdir={work}"', "test"],
        engine, runtime=4600 if UNIFIED else 900 if INTERACTIVE else (480 if WITH_HP2 else 320))
    if facts["cleanup"] == "PASS":
        shutil.rmtree(work)
    finish(folder, facts)


def stop():
    folder = active()
    if not folder:
        print("Không có run")
        return
    if not (folder / "result.txt").exists():
        life.atomic(folder / "stop", "")
        # Cover process drain, Ryuk cleanup and the bounded Docker inspections.
        for _ in range(120):
            if " " in (STATE / "current").read_text():
                break
            time.sleep(.5)
    result = life.verified(folder)
    print(result, "cleanup PASS")
    require(result != "FAIL", "Run thất bại, xem cleanup.json")


def reset():
    folder = active()
    if folder:
        life.verified(folder)
        (STATE / "current").unlink()
    print("Đã bỏ chọn run cũ, giữ evidence. Start tiếp theo tạo DB mới.")


def main():
    global WITH_HP2, INTERACTIVE, SHOW_BALANCE, UNIFIED, SERVICES, IMAGES, MANIFEST
    global FAST
    parser = argparse.ArgumentParser(allow_abbrev=False)
    actions = dict(prepare=prepare, verify=verify, start=start, status=status, stop=stop, reset=reset)
    parser.add_argument("action", choices=actions)
    parser.add_argument("--confirm", action="store_true")
    parser.add_argument("--with-hp2", action="store_true")
    parser.add_argument("--interactive", action="store_true")
    parser.add_argument("--show-balance", action="store_true")
    parser.add_argument("--unified", action="store_true")
    parser.add_argument("--fast", action="store_true")
    args = parser.parse_args()
    FAST = args.fast
    dispatch_config(FAST, args.unified, os.getenv("ROW_DEMO_MODE", "default"))
    UNIFIED = args.unified
    if UNIFIED:
        require(args.interactive and args.show_balance, "Cần --interactive --show-balance")
    SHOW_BALANCE = args.show_balance
    if SHOW_BALANCE and not args.interactive:
        parser.error("--show-balance requires --interactive")
    WITH_HP2 = args.with_hp2
    INTERACTIVE = args.interactive

    if INTERACTIVE and WITH_HP2:
        parser.error("Interactive D01 and HP2 must run separately")

    if INTERACTIVE:
        MANIFEST = STATE / ("manifest-unified.json" if UNIFIED else "manifest-interactive.json")

    if UNIFIED:
        IMAGES = (*IMAGES, HP2_BROKER)
    if WITH_HP2:
        SERVICES = (*SERVICES, "notification-service")
        IMAGES = (*IMAGES, HP2_BROKER)
        MANIFEST = STATE / "manifest-hp2.json"
    os.umask(0o077)
    STATE.mkdir(parents=True, exist_ok=True)
    require(STATE.is_absolute() and not STATE.is_symlink() and STATE.stat().st_uid == os.getuid()
            and STATE.stat().st_mode & 0o077 == 0, "Cần thư mục state riêng mode 700")
    started = time.monotonic()
    try:
        require(args.action != "reset" or args.confirm, "Dùng reset --confirm sau stop")
        require(not (STATE / "lock").is_symlink(), "Sai lock")
        with (STATE / "lock").open("a") as lock:
            if args.action not in ("status", "stop"):
                try:
                    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError:
                    raise RuntimeError("Đã có phiên prepare/start. Xem status hoặc stop.")
            actions[args.action]()
    finally:
        print(f"{args.action}: {time.monotonic() - started:.1f}s")


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, ValueError, OSError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
