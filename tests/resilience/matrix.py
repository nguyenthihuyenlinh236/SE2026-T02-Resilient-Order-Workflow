"""Validate issue #33 acceptance evidence against executable source IDs."""

from collections import Counter
import json
from pathlib import Path
import re
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
AC_DOC = "docs/architecture/12-acceptance-criteria.md"
MQ_DOC = "docs/architecture/16-rabbitmq-design.md"
AC_IDS = {
    f"AC-{group:02}.{number}"
    for group, count in enumerate((4, 3, 2, 2, 4, 4, 4, 4, 4, 3, 6, 1, 5), 1)
    for number in range(1, count + 1)
}
MQ_IDS = {f"MQ-{number:02}" for number in range(1, 17)}
STATUSES = {"NOT_RUN", "BLOCKED", "PASS", "FAIL"}
SCOPE = "cross-service-runtime"
# Register exact argv per requirement only when its runtime executor is implemented
# and reviewed. The current checkpoint exposes planning and blocked runners only.
RUNTIME_COMMANDS: dict[str, frozenset[tuple[str, ...]]] = {}


def source_requirements(root=ROOT):
    ac = (root / AC_DOC).read_text(encoding="utf-8")
    mq = (root / MQ_DOC).read_text(encoding="utf-8")
    # An unnumbered AC heading describes a group. Only AC-13 is approved.
    headings = re.findall(r"^#{1,6}\s+(AC-\d+(?:\.\d+)?)\b", ac, re.M)
    if headings.count("AC-13") != 1:
        raise ValueError("expected exactly one AC-13 group heading")
    headings.remove("AC-13")
    mq_rows = re.findall(r"^\|\s*(MQ-\d+)\s*\|", mq, re.M)
    if Counter(headings) != Counter(AC_IDS) or Counter(mq_rows) != Counter(MQ_IDS):
        raise ValueError("source requirement IDs changed or are duplicated")
    return {**dict.fromkeys(headings, AC_DOC), **dict.fromkeys(mq_rows, MQ_DOC)}


def verify_execution(row, evidence_root):
    reference = row["evidence"]
    if not isinstance(reference, str) or not reference:
        raise ValueError("missing execution evidence")
    path = (evidence_root / reference).resolve()
    if Path(reference).is_absolute() or not path.is_relative_to(evidence_root.resolve()):
        raise ValueError("execution evidence must be inside the evidence directory")
    manifest = json.loads(path.read_text(encoding="utf-8"))
    for key in ("scope", "sha", "seed", "config", "command", "actual"):
        if manifest.get(key) != row[key]:
            raise ValueError(f"execution evidence mismatch for {key}")
    if (
        not re.fullmatch(r"[0-9a-f]{40}", row["sha"] or "")
        or type(row["seed"]) is not int
        or not isinstance(row["config"], dict)
        or not row["config"]
        or not isinstance(row["command"], list)
        or not row["command"]
        or not all(isinstance(arg, str) and arg.strip() for arg in row["command"])
        or not isinstance(row["actual"], str)
        or not row["actual"].strip()
        or row["actual"].strip().upper() in {"PASS", "FAIL", "TBD", "N/A", "NOT_RUN", "BLOCKED"}
        or manifest.get("executed") is not True
        or manifest.get("status") != row["status"]
        or type(manifest.get("exit_code")) is not int
        or (manifest["exit_code"] == 0) != (row["status"] == "PASS")
    ):
        raise ValueError("incomplete execution metadata")
    if tuple(row["command"]) not in RUNTIME_COMMANDS.get(row["id"], ()):
        raise ValueError("unsupported runtime execution command")
    assertions = manifest.get("assertions", [])
    matching = [item for item in assertions if item.get("requirement") == row["id"]]
    if not matching or any(
        type(item.get("passed")) is not bool
        or not isinstance(item.get("observed"), str)
        or not item["observed"].strip()
        or not isinstance(item.get("expected"), str)
        or not item["expected"].strip()
        for item in matching
    ) or all(item["passed"] for item in matching) != (row["status"] == "PASS"):
        raise ValueError("missing or inconsistent requirement assertions")


def validate(rows, sources, evidence_root):
    if Counter(row["id"] for row in rows) != Counter(sources.keys()):
        raise ValueError("matrix IDs differ from the sources or are duplicated")
    for row in rows:
        try:
            for key in ("scenario", "expected", "invariant", "owner", "entrypoint"):
                if not isinstance(row[key], str) or not row[key].strip():
                    raise ValueError(f"missing {key}")
            if row["source"] != sources[row["id"]] or row["scope"] != SCOPE:
                raise ValueError("incorrect source or acceptance scope")
            if row["status"] not in STATUSES:
                raise ValueError("invalid status")
            if not isinstance(row["dependencies"], list) or not row["dependencies"]:
                raise ValueError("missing dependencies")
            if row["status"] in {"PASS", "FAIL"}:
                if row["status"] == "PASS" and row["blocker"]:
                    raise ValueError("PASS with an unresolved blocker")
                verify_execution(row, evidence_root)
            elif any(row[key] is not None for key in ("seed", "config", "sha", "command", "actual", "evidence")):
                raise ValueError("unexecuted row contains execution metadata")
            if row["status"] == "BLOCKED" and not row["blocker"]:
                raise ValueError("blocked row requires a reason")
        except (KeyError, ValueError, OSError, TypeError, AttributeError) as exc:
            raise ValueError(f'{row["id"]}: {exc}') from exc


def load_matrix():
    rows = json.loads((HERE / "matrix.json").read_text(encoding="utf-8"))
    validate(rows, source_requirements(), HERE / "evidence")
    return rows


if __name__ == "__main__":
    try:
        rows = load_matrix()
        for prefix in ("AC-", "MQ-"):
            counts = Counter(row["status"] for row in rows if row["id"].startswith(prefix))
            print(prefix[:-1], {status: counts[status] for status in sorted(STATUSES)})
    except (ValueError, OSError, KeyError, TypeError) as exc:
        sys.exit(str(exc))
