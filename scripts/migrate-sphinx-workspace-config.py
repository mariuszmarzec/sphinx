#!/usr/bin/env python3
"""Extract workspace-owned settings from a legacy Sphinx sphinx.json.

The command is dry-run by default. It never edits or deletes the source file.
Use --apply to write the workspace-only configuration.
"""
from __future__ import annotations

import argparse
import json
import os
import shutil
import stat
import sys
import tempfile
from datetime import datetime, timezone
from pathlib import Path
from typing import Any


WORKSPACE_FIELDS = {
    "name": "workspaceName",
    "id": "workspaceId",
    "url": "workspaceUrl",
    "currentUserId": "currentUserId",
    "browserProfileDirectory": "profileDirectory",
    "initialConversationUrl": "initialConversationUrl",
    "readOnlyNavigationAttestationWorkspaceId": "readOnlyNavigationAttestationWorkspaceId",
    "leaveUnseenMessagesUnreadPreferenceConfirmed": "leaveUnseenMessagesUnreadPreferenceConfirmed",
}
INTAKE_FIELDS = {
    "includeDirectMessages": True,
    "includeGroupDirectMessages": True,
    "includeHereMentions": True,
}


def migrate_document(source: dict[str, Any]) -> dict[str, Any]:
    """Return only workspace, intake preference, and workspace-scoped security data."""
    slack = source.get("slack")
    if not isinstance(slack, dict):
        raise ValueError("Legacy config must contain an object at 'slack'.")

    workspace: dict[str, Any] = {"provider": "slack"}
    for target, legacy in WORKSPACE_FIELDS.items():
        if legacy in slack:
            workspace[target] = slack[legacy]

    for required in ("name", "id", "url", "currentUserId"):
        value = workspace.get(required)
        if not isinstance(value, str) or not value.strip():
            legacy = WORKSPACE_FIELDS[required]
            raise ValueError(f"Missing required workspace value: slack.{legacy}")

    intake = {
        key: slack.get(key, default)
        for key, default in INTAKE_FIELDS.items()
    }

    outbound = source.get("outbound", {})
    if outbound is None:
        outbound = {}
    if not isinstance(outbound, dict):
        raise ValueError("'outbound' must be a JSON object.")

    allowlist = outbound.get("allowlistRegex", [])
    name_allowlist = outbound.get("slackNameAllowlist", [])
    if not isinstance(allowlist, list) or not all(isinstance(item, str) for item in allowlist):
        raise ValueError("'outbound.allowlistRegex' must be an array of strings.")
    if not isinstance(name_allowlist, list) or not all(isinstance(item, dict) for item in name_allowlist):
        raise ValueError("'outbound.slackNameAllowlist' must be an array of objects.")

    return {
        "schemaVersion": 1,
        "workspace": workspace,
        "intake": intake,
        "security": {
            "outboundAllowlistRegex": allowlist,
            "slackNameAllowlist": name_allowlist,
        },
    }


def atomic_write(destination: Path, document: dict[str, Any], force: bool) -> Path | None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    backup: Path | None = None
    if destination.exists():
        if not force:
            raise FileExistsError(
                f"Destination already exists: {destination} (use --force to back it up and replace it)"
            )
        stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        backup = destination.with_name(destination.name + f".bak.{stamp}")
        shutil.copy2(destination, backup)

    payload = json.dumps(document, indent=2, ensure_ascii=False) + "\n"
    fd, temporary_name = tempfile.mkstemp(prefix=f".{destination.name}.", dir=destination.parent)
    temporary = Path(temporary_name)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(payload)
            handle.flush()
            os.fsync(handle.fileno())
        os.chmod(temporary, stat.S_IRUSR | stat.S_IWUSR)
        os.replace(temporary, destination)
    except Exception:
        temporary.unlink(missing_ok=True)
        raise
    return backup


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    home = Path.home()
    parser.add_argument(
        "--source",
        type=Path,
        default=home / ".config/sphinx/sphinx.json",
        help="legacy Sphinx config (default: ~/.config/sphinx/sphinx.json)",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=home / ".config/sphinx/workspace.json",
        help="workspace-only destination (default: ~/.config/sphinx/workspace.json)",
    )
    parser.add_argument("--apply", action="store_true", help="write the new file; without this flag only preview")
    parser.add_argument("--force", action="store_true", help="back up and replace an existing destination")
    args = parser.parse_args(argv)

    try:
        with args.source.open("r", encoding="utf-8") as handle:
            legacy = json.load(handle)
        if not isinstance(legacy, dict):
            raise ValueError("Legacy config root must be a JSON object.")
        migrated = migrate_document(legacy)
        rendered = json.dumps(migrated, indent=2, ensure_ascii=False)
        print(f"Source:      {args.source}")
        print(f"Destination: {args.output}")
        print("Mode:        APPLY" if args.apply else "Mode:        DRY RUN (source is unchanged)")
        print("Migrated workspace-only configuration:")
        print(rendered)
        if args.apply:
            backup = atomic_write(args.output, migrated, args.force)
            print(f"Wrote: {args.output}")
            if backup:
                print(f"Previous destination backed up to: {backup}")
            print("The legacy source file was not modified.")
        else:
            print("Run again with --apply to write the destination.")
        return 0
    except (OSError, ValueError, json.JSONDecodeError) as error:
        print(f"Migration failed: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
