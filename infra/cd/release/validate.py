"""Validate CP1 preparation files without Docker, registry or network access."""

import argparse
from datetime import datetime
import json
from pathlib import Path
import re
import sys

HERE = Path(__file__).resolve().parent
PLAN_FIELDS = {"status", "services", "verification", "publication", "evidence", "cleanup"}


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate JSON member")
        result[key] = value
    return result


def read_json(path):
    try:
        return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_object)
    except (OSError, UnicodeError, ValueError) as exc:
        raise ValueError("cannot read JSON or duplicate member present") from exc


def check_schema(value, schema, field):
    """Evaluate the closed set of JSON Schema keywords used by the CP1 schema."""
    if schema.keys() - {"$schema", "title", "type", "properties", "required",
                        "additionalProperties", "const", "enum", "pattern"}:
        raise ValueError("unsupported manifest schema keyword")
    if "const" in schema and (type(value) is not type(schema["const"]) or value != schema["const"]):
        raise ValueError(f"{field}: required constant does not match")
    if "enum" in schema and value not in schema["enum"]:
        raise ValueError(f"{field}: invalid enum value")
    if schema.get("type") == "string":
        if not isinstance(value, str) or not re.fullmatch(schema["pattern"], value):
            raise ValueError(f"{field}: invalid string format")
    if schema.get("type") == "object":
        if not isinstance(value, dict):
            raise ValueError(f"{field}: expected object")
        properties = schema["properties"]
        missing = set(schema["required"]) - value.keys()
        if missing:
            raise ValueError(f"{field}: missing {', '.join(sorted(missing))}")
        if value.keys() - properties.keys():
            raise ValueError(f"{field}: unexpected member")
        for key, item in value.items():
            check_schema(item, properties[key], f"{field}.{key}")


def validate_manifest(manifest):
    check_schema(manifest, read_json(HERE / "manifest.schema.json"), "manifest")
    try:
        datetime.strptime(manifest["builtAt"], "%Y-%m-%dT%H:%M:%SZ")
    except ValueError as exc:
        raise ValueError("manifest.builtAt: invalid UTC timestamp") from exc
    if manifest.get("previousReleaseId") == manifest["releaseId"]:
        raise ValueError("manifest.previousReleaseId: must reference a different release")
    for service, image in manifest["services"].items():
        if image["shaTag"] != manifest["sourceCommit"]:
            raise ValueError(f"{service}: tag must match full source SHA")
        if image["imageReference"] != image["imageRepository"] + "@" + image["digest"]:
            raise ValueError(f"{service}: image reference must match repository and digest")
    if len({image["imageRepository"] for image in manifest["services"].values()}) != 3:
        raise ValueError("manifest.services: each service must have its own image repository")


def validate_template(path):
    for candidate in (path.absolute(), path.resolve()):
        if any(pair == (".github", "workflows")
               for pair in zip(candidate.parts, candidate.parts[1:])):
            raise ValueError("template must remain outside .github/workflows")
    if not path.name.endswith(".yml.example"):
        raise ValueError("template must retain its .yml.example suffix")
    template = read_json(path)
    if not isinstance(template, dict) or template.keys() != {
        "name", "on", "permissions", "jobs", "x-release-plan"
    }:
        raise ValueError("template has unexpected workflow fields")
    if template["on"] != {} or template["jobs"] != {}:
        raise ValueError("template must have no triggers or executable jobs")
    if template["permissions"] != {"contents": "read"}:
        raise ValueError("template permissions must be contents: read only")
    plan = template["x-release-plan"]
    if not isinstance(plan, dict) or plan.keys() != PLAN_FIELDS:
        raise ValueError("template plan has unexpected fields")
    services = read_json(HERE / "manifest.schema.json")["properties"]["services"]["required"]
    if plan["services"] != services or plan["status"] != "PROPOSED / NOT EXECUTED":
        raise ValueError("template plan scope or status does not match CP1")
    for field in (PLAN_FIELDS - {"services", "status"}):
        if not isinstance(plan[field], str) or not plan[field].strip():
            raise ValueError(f"template plan.{field}: expected nonempty prose")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, default=HERE / "manifest.synthetic.json")
    parser.add_argument("--template", type=Path, default=HERE / "backend-release.yml.example")
    args = parser.parse_args()
    try:
        manifest = read_json(args.manifest)
        validate_manifest(manifest)
        validate_template(args.template)
    except ValueError as exc:
        print(f"CP1 offline validation failed: {exc}", file=sys.stderr)
        return 1
    print("CP1 structure and consistency PASS. Registry evidence and release eligibility not verified.")
    if manifest["evidenceKind"] == "synthetic":
        print("SYNTHETIC FIXTURE / EXAMPLE ONLY")
    return 0


if __name__ == "__main__":
    sys.exit(main())
