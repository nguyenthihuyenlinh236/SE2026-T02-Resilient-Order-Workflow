"""Validate scoped evidence references without changing runtime acceptance."""

from collections import Counter
import json
import re
import sys
from urllib.parse import urlsplit

from matrix import HERE, source_requirements

SCOPES = {"component", "fixture", "scoped-http", "environment", "diagnostic", "infrastructure"}
PROVENANCE = {"independent-log", "accepted-handoff", "reported", "direct-artifact"}
TEXT_FIELDS = {"id", "owner", "source", "test", "expected", "actual", "limitations", "blocker"}


def validate_registry(records, requirements):
    seen = set()
    for record in records:
        for field in TEXT_FIELDS:
            value = record[field]
            if not isinstance(value, str) or not value.strip():
                raise ValueError(f"registry: missing {field}")
        if record["id"] in seen:
            raise ValueError("registry: duplicate evidence ID")
        seen.add(record["id"])
        ids = record["requirements"]
        if not isinstance(ids, list) or not ids or len(ids) != len(set(ids)) or set(ids) - requirements.keys():
            raise ValueError("registry: unknown or duplicate requirement reference")
        if record["scope"] not in SCOPES or record["provenance"] not in PROVENANCE:
            raise ValueError("registry: invalid scope or provenance")
        if record["status"] not in {"PASS", "FAIL", "BLOCKED", "NOT_RUN"}:
            raise ValueError("registry: invalid status")
        if record["scope"] == "environment" and record["status"] != "BLOCKED":
            raise ValueError("registry: environment evidence must remain BLOCKED")
        if not re.fullmatch(r"[0-9a-f]{40}", record["source_sha"]):
            raise ValueError("registry: invalid source SHA")
        for field in ("tested_base", "tested_checkout", "tested_checkout_prefix"):
            if field in record and not re.fullmatch(r"[0-9a-f]{7,40}", record[field]):
                raise ValueError(f"registry: invalid {field}")
        url = urlsplit(record["evidence_url"])
        if (url.scheme, url.netloc) != ("https", "github.com") or not url.path or url.query:
            raise ValueError("registry: expected a GitHub evidence link")
    return records


def load_registry():
    records = json.loads((HERE / "evidence-registry.json").read_text(encoding="utf-8"))
    return validate_registry(records, source_requirements())


if __name__ == "__main__":
    try:
        records = load_registry()
        print(json.dumps({
            "records": len(records),
            "by_scope": Counter(record["scope"] for record in records),
            "by_provenance": Counter(record["provenance"] for record in records),
            "runtime_acceptance": "reported separately by matrix.py",
        }, indent=2, sort_keys=True))
    except (OSError, KeyError, TypeError, ValueError) as exc:
        sys.exit(str(exc))
