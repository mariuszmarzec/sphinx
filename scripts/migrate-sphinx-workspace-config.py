#!/usr/bin/env python3
"""Extract workspace-owned settings from a legacy Sphinx sphinx.json.

The command is dry-run by default. Use --apply to write the workspace-only
configuration. Use --prune-source only when you also want a timestamped backup
and removal of legacy Slack implementation/security fields from the app config.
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

    provider = "mock" if isinstance(slack.get("mockFixturePath"), str) and slack["mockFixturePath"].strip() else "slack"
    workspace: dict[str, Any] = {"provider": provider}
    boolean_fields = {"leaveUnseenMessagesUnreadPreferenceConfirmed"}
    string_fields = set(WORKSPACE_FIELDS) - {"leaveUnseenMessagesUnreadPreferenceConfirmed"}
    for target, legacy in WORKSPACE_FIELDS.items():
        if legacy not in slack:
            continue
        value = slack[legacy]
        if target in boolean_fields and type(value) is not bool:
            raise ValueError(f"Legacy config 'slack.{legacy}' must be a boolean.")
        if target in string_fields and value is not None and not isinstance(value, str):
            raise ValueError(f"Legacy config 'slack.{legacy}' must be a string or null.")
        workspace[target] = value
    if provider == "mock":
        # Synthetic fixtures do not use Slack team IDs, even if an old mock file
        # happened to contain a workspaceId-shaped value.
        workspace.pop("id", None)
        workspace.pop("initialConversationUrl", None)
        workspace.pop("readOnlyNavigationAttestationWorkspaceId", None)
        if "mockFixturePath" in slack:
            fixture_path = slack["mockFixturePath"]
            if not isinstance(fixture_path, str) or not fixture_path.strip():
                raise ValueError("Legacy config 'slack.mockFixturePath' must be a non-empty string.")
            workspace["fixturePath"] = fixture_path
    if provider == "slack" and not workspace.get("id"):
        url = workspace.get("url", "")
        import re
        match = re.search(r"/client/(T[A-Z0-9]{6,30})(?:/|$)", url)
        if match:
            workspace["id"] = match.group(1)

    required_fields = ("name", "url", "currentUserId")
    if provider == "slack":
        required_fields += ("id",)
    for required in required_fields:
        value = workspace.get(required)
        if not isinstance(value, str) or not value.strip():
            legacy = WORKSPACE_FIELDS.get(required, required)
            raise ValueError(f"Missing required workspace value: slack.{legacy}")

    intake = {}
    for key, default in INTAKE_FIELDS.items():
        value = slack.get(key, default)
        if type(value) is not bool:
            raise ValueError(f"Legacy config 'slack.{key}' must be a boolean.")
        intake[key] = value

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
        stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
        backup = destination.with_name(destination.name + f".bak.{stamp}")
        shutil.copy2(destination, backup)
        try:
            os.chmod(backup, stat.S_IRUSR | stat.S_IWUSR)
        except OSError:
            pass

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


def prune_legacy_source(source: dict[str, Any]) -> dict[str, Any]:
    """Remove old Slack implementation and workspace security fields, preserving app settings."""
    pruned = dict(source)
    pruned.pop("slack", None)
    outbound = pruned.get("outbound")
    if isinstance(outbound, dict):
        retained_outbound = dict(outbound)
        retained_outbound.pop("allowlistRegex", None)
        retained_outbound.pop("slackNameAllowlist", None)
        if retained_outbound:
            pruned["outbound"] = retained_outbound
        else:
            pruned.pop("outbound", None)
    return pruned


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
    parser.add_argument(
        "--prune-source",
        action="store_true",
        help="after writing workspace.json, back up the source and remove legacy Slack implementation/security fields",
    )
    parser.add_argument(
        "--prune-source-only",
        action="store_true",
        help="back up and prune only the source file; use when workspace.json was already migrated and verified",
    )
    args = parser.parse_args(argv)

    try:
        with args.source.open("r", encoding="utf-8") as handle:
            legacy = json.load(handle)
        if not isinstance(legacy, dict):
            raise ValueError("Legacy config root must be a JSON object.")
        if args.prune_source and args.prune_source_only:
            raise ValueError("Choose only one pruning mode.")
        if (args.prune_source or args.prune_source_only) and not args.apply:
            raise ValueError("Source pruning requires --apply.")
        if args.source.resolve() == args.output.resolve():
            raise ValueError("Source and destination must be different files.")
        if args.prune_source_only:
            if not args.output.is_file():
                raise FileNotFoundError(
                    f"Workspace destination does not exist: {args.output}; refusing to prune the only source copy."
                )
            with args.output.open("r", encoding="utf-8") as handle:
                existing_workspace = json.load(handle)
            migrated_workspace = migrate_document(legacy)
            if not isinstance(existing_workspace, dict):
                raise ValueError("Existing workspace destination must be a JSON object.")
            for section in ("workspace", "intake", "security"):
                actual_section = existing_workspace.get(section)
                if not isinstance(actual_section, dict):
                    raise ValueError(
                        f"Cannot prune source: existing workspace destination has no '{section}' object."
                    )
                for key, value in migrated_workspace[section].items():
                    if actual_section.get(key) != value:
                        raise ValueError(
                            f"Cannot prune source: workspace destination '{section}.{key}' "
                            "does not match the legacy source."
                        )
            backup = atomic_write(args.source, prune_legacy_source(legacy), force=True)
            print(f"Pruned legacy app config; original backed up to: {backup}")
            return 0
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
            if args.prune_source:
                backup = atomic_write(args.source, prune_legacy_source(legacy), force=True)
                print(f"Pruned legacy app config; original backed up to: {backup}")
            else:
                print("The legacy source file was not modified.")
        else:
            print("Run again with --apply to write the destination.")
        return 0
    except (OSError, ValueError, json.JSONDecodeError) as error:
        print(f"Migration failed: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
