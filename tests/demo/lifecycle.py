"""Linux-only, single-threaded supervisor for one dedicated hp1.py start."""
import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import tempfile
import time

BOOT = Path("/proc/sys/kernel/random/boot_id")
SESSION = "org.testcontainers.sessionId"
RYUK = re.compile(r"Container testcontainers/ryuk:0\.12\.0 is starting: ([0-9a-f]{64})\b")


def check(ok, message):
    if not ok:
        raise RuntimeError(message)


def atomic(path, data):
    with tempfile.NamedTemporaryFile(dir=path.parent, mode="w", delete=False) as tmp:
        tmp.write(data)
    os.replace(tmp.name, path)


def has_children():
    try:
        os.waitid(os.P_ALL, 0, os.WEXITED | os.WNOHANG | os.WNOWAIT)
        return True
    except ChildProcessError:
        return False


def children():
    for path in Path("/proc").iterdir():
        if not path.name.isdigit():
            continue
        pid = int(path.name)
        try:
            if identity(pid)[0] == os.getpid():
                yield pid
        except (FileNotFoundError, ProcessLookupError):
            continue


def supervise():
    # Even detached grandchildren get reparented here as their parents exit.
    check(not has_children() and len(list(Path("/proc/self/task").iterdir())) == 1,
          "Cần launcher riêng")
    with os.fdopen(os.pidfd_open(os.getpid()), "rb", buffering=0) as fd:
        signal.pidfd_send_signal(fd.fileno(), 0)
    check(ctypes.CDLL(None).prctl(36, 1, 0, 0, 0) == 0, "Thiếu Linux subreaper")


def identity(pid):
    fields = Path(f"/proc/{pid}/stat").read_bytes().rsplit(b")", 1)[1].split()
    return int(fields[1]), int(fields[19])  # parent, start ticks


def terminate(pid, sig):
    owner = identity(pid)
    with os.fdopen(os.pidfd_open(pid), "rb", buffering=0) as fd:
        check(owner[0] == os.getpid() and identity(pid) == owner, "Sai định danh tiến trình")
        signal.pidfd_send_signal(fd.fileno(), sig)


def drain(proc, grace=12, hard=5):
    # No other launches during drain. A live tree must have a direct child.
    for sig, budget in ((signal.SIGTERM, grace), (signal.SIGKILL, hard)):
        until = time.monotonic() + budget
        sent = set()
        while True:
            proc.poll()
            for pid in children():
                try:
                    if pid != proc.pid and os.waitpid(pid, os.WNOHANG)[0]:
                        continue
                    key = pid, identity(pid)
                    if key not in sent:
                        terminate(pid, sig)
                        sent.add(key)
                except (FileNotFoundError, ProcessLookupError):
                    continue
            if not has_children():
                return
            if time.monotonic() >= until:
                break
            time.sleep(.05)
    raise RuntimeError("Còn tiến trình của run")


def docker(*args):
    return subprocess.run(["docker", *args], check=True, timeout=2, text=True,
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL).stdout.strip()


def daemon():
    value = docker("info", "--format", "{{.ID}}")
    check(value and "<" not in value, "Thiếu Docker daemon ID")
    return value


def bind(log, engine):
    ids = set(RYUK.findall(log))
    check(len(ids) == 1, "Thiếu binding Ryuk duy nhất")
    rid = ids.pop()
    name = docker("container", "inspect", "--format", "{{.Name}}", rid)
    match = re.fullmatch(r"/testcontainers-ryuk-([a-f0-9-]{36})", name)
    check(match and daemon() == engine, "Sai binding Docker")
    return dict(engine=engine, ryuk=rid, session=match[1])


def empty(binding, wait=0):
    check(binding and re.fullmatch("[a-f0-9]{64}", binding["ryuk"])
          and re.fullmatch("[a-f0-9-]{36}", binding["session"]), "Thiếu binding Docker")
    until = time.monotonic() + wait
    check(daemon() == binding["engine"], "Docker daemon đã đổi")
    while True:
        # Read only. Include exited containers, even when Ryuk itself has no session label.
        if not any(docker("ps", "-aq", "--no-trunc", "--filter", selector) for selector in
                   ("label=" + SESSION + "=" + binding["session"], "id=" + binding["ryuk"])):
            check(daemon() == binding["engine"], "Docker daemon đã đổi")
            return
        check(time.monotonic() < until, "Còn container của run")
        time.sleep(.25)


def digest(data):
    return hashlib.sha256(data.encode()).hexdigest()


def publish(folder, label, **facts):
    data = json.dumps(dict(run=folder.name, boot=BOOT.read_text(), result=label, **facts))
    atomic(folder / "cleanup.json", data)
    atomic(folder / "result.txt", label)
    atomic(folder.parent / "current", folder.name + " " + digest(data))


def verified(folder):
    proof, result = folder / "cleanup.json", folder / "result.txt"
    check(all(p.is_file() and not p.is_symlink() for p in (proof, result)), "Chưa xác nhận cleanup")
    data = proof.read_text()
    check((folder.parent / "current").read_text() == folder.name + " " + digest(data),
          "Sai fingerprint cleanup")
    facts = json.loads(data)
    check(isinstance(facts, dict) and {"run", "boot", "cleanup", "result", "launcher",
          "ticks", "binding", "business", "lifecycle"} <= facts.keys(), "Thiếu evidence")
    check(facts["run"] == folder.name and facts["boot"] == BOOT.read_text()
          and facts.get("children") == "DRAINED" and facts["cleanup"] == "PASS"
          and facts["result"] in ("STOPPED", "PASS", "FAIL")
          and facts["result"] == result.read_text(), "Chưa xác nhận cleanup")
    if facts["result"] == "STOPPED":
        check(facts["lifecycle"] in ("STOP_REQUESTED", "INTERRUPTED") and
              facts["business"] == "INCOMPLETE", "Sai evidence stop")
    if facts["result"] == "PASS":
        check(facts["lifecycle"] == "EXIT" and facts["business"] == "PASS"
              and facts.get("exit") == 0, "Sai evidence PASS")
    # Recheck the original session as well as the recorded subreaper drain.
    sid = facts["launcher"]
    check(type(sid) is int and sid > 1 and facts["ticks"] > 0, "Thiếu launcher")
    for entry in Path("/proc").iterdir():
        if not entry.name.isdigit():
            continue
        path = entry / "stat"
        try:
            fields = path.read_bytes().rsplit(b")", 1)[1].split()
            check(int(fields[3]) != sid, "Session còn tồn tại hoặc ID đã tái sử dụng")
        except (FileNotFoundError, ProcessLookupError):
            continue
    empty(facts["binding"])
    return facts["result"]
