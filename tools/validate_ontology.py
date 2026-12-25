#!/usr/bin/env python3
"""Validate docs/ontology.jsonl against the repository tree.

Standard library only. Checks:
  - every line is valid JSON with a known "type"
  - entity names are unique and carry entityType / paths / observations
  - every path in an entity exists in the repository
  - relation endpoints refer to declared entities
  - relationType is in the allowed set

Usage:
  python3 tools/validate_ontology.py [path/to/ontology.jsonl]

Paths inside the ontology are resolved relative to the repository root,
which is inferred as the parent of the docs/ directory containing the
ontology file (or the current directory for other layouts).
Exit code 0 on success, 1 on any validation error.
"""

import json
import sys
from pathlib import Path

ALLOWED_RELATION_TYPES = {
    "calls",
    "depends-on",
    "produces",
    "consumes",
    "persisted-to",
    "validated-by",
    "tested-by",
    "requires-device-test",
}


def repo_root_for(ontology_path: Path) -> Path:
    parent = ontology_path.resolve().parent
    if parent.name == "docs":
        return parent.parent
    return Path.cwd()


def main(argv: list[str]) -> int:
    ontology_path = Path(argv[1]) if len(argv) > 1 else Path("docs/ontology.jsonl")
    if not ontology_path.is_file():
        print(f"error: ontology file not found: {ontology_path}", file=sys.stderr)
        return 1
    root = repo_root_for(ontology_path)

    errors: list[str] = []
    entities: dict[str, int] = {}
    relations: list[tuple[int, dict]] = []

    lines = ontology_path.read_text(encoding="utf-8").splitlines()
    for lineno, line in enumerate(lines, start=1):
        if not line.strip():
            continue
        try:
            record = json.loads(line)
        except json.JSONDecodeError as exc:
            errors.append(f"line {lineno}: invalid JSON: {exc}")
            continue
        if not isinstance(record, dict):
            errors.append(f"line {lineno}: record is not a JSON object")
            continue
        record_type = record.get("type")
        if record_type == "entity":
            name = record.get("name")
            if not isinstance(name, str) or not name:
                errors.append(f"line {lineno}: entity without a name")
                continue
            if name in entities:
                errors.append(
                    f"line {lineno}: duplicate entity name {name!r} "
                    f"(first declared on line {entities[name]})"
                )
                continue
            entities[name] = lineno
            if not isinstance(record.get("entityType"), str) or not record["entityType"]:
                errors.append(f"line {lineno}: entity {name!r} without entityType")
            paths = record.get("paths")
            if not isinstance(paths, list) or not paths:
                errors.append(f"line {lineno}: entity {name!r} without paths")
            else:
                for path in paths:
                    if not isinstance(path, str) or not (root / path).exists():
                        errors.append(
                            f"line {lineno}: entity {name!r} path does not exist: {path!r}"
                        )
            observations = record.get("observations")
            if not isinstance(observations, list) or not all(
                isinstance(item, str) for item in observations
            ):
                errors.append(
                    f"line {lineno}: entity {name!r} observations must be a list of strings"
                )
        elif record_type == "relation":
            relations.append((lineno, record))
        else:
            errors.append(f"line {lineno}: unknown record type: {record_type!r}")

    for lineno, record in relations:
        relation_type = record.get("relationType")
        if relation_type not in ALLOWED_RELATION_TYPES:
            errors.append(
                f"line {lineno}: relationType not allowed: {relation_type!r} "
                f"(allowed: {', '.join(sorted(ALLOWED_RELATION_TYPES))})"
            )
        for endpoint in ("from", "to"):
            target = record.get(endpoint)
            if target not in entities:
                errors.append(
                    f"line {lineno}: relation {endpoint} is not a declared entity: {target!r}"
                )

    if errors:
        for error in errors:
            print(f"error: {error}", file=sys.stderr)
        print(
            f"ontology validation FAILED: {len(errors)} error(s) "
            f"({len(entities)} entities, {len(relations)} relations)",
            file=sys.stderr,
        )
        return 1
    print(
        f"ontology OK: {len(entities)} entities, {len(relations)} relations "
        f"({ontology_path})"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
