#!/usr/bin/env python3
"""Read-only recovery inspector for the fixed Sphinx Lab thread-reply acceptance.

This utility never connects to Slack or Sphinx MCP, never writes SQLite, never
changes evidence files, and never creates/removes the one-shot lock.
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import re
import sqlite3
import sys
from pathlib import Path
from urllib.parse import quote

WORKSPACE_ID = "T0CJ373PAR1"
CHANNEL_ID = "C0CK3QVB8AC"
ROOT_TIMESTAMP = "1794935682.674949"
MARKER_PREFIX = "Sphinx thread-reply acceptance "
LOCK_NAME = "thread-reply-acceptance-one-shot.lock"
EVIDENCE_PREFIX = "thread-reply-acceptance-"
SAFE_MCP_ERROR_CODES = frozenset({
    "THREAD_REPLY_POST_SEND_UNVERIFIED",
    "THREAD_REPLY_SEND_OUTCOME_UNKNOWN",
    "THREAD_REPLY_SEND_FAILED",
    "THREAD_COMPOSER_NOT_EMPTY_OR_UNSYNCHRONIZED",
    "THREAD_COMPOSER_DRAFT_NOT_SYNCHRONIZED",
    "THREAD_REPLY_TARGET_NOT_CONFIRMED",
    "THREAD_REPLY_EDITOR_NOT_CONFIRMED",
    "THREAD_SEND_CONTROL_NOT_CONFIRMED",
    "THREADS_VIEW_NOT_CONFIRMED",
    "THREAD_ROOT_NOT_FOUND",
    "THREAD_ROOT_AMBIGUOUS",
    "THREAD_BASELINE_LATEST_REPLY_UNAVAILABLE",
    # Typed thread composer preflight failures (SlackThreadReplyRenderingsAgreement):
    "THREAD_REPLY_COMPOSER_RENDERINGS_INVALID",
    "THREAD_REPLY_COMPOSER_EDITOR_VALUE_UNAVAILABLE",
    "THREAD_REPLY_COMPOSER_NOT_EMPTY",
    "THREAD_REPLY_COMPOSER_DRAFT_MISMATCH",
    "THREAD_REPLY_COMPOSER_MIRRORED_DRAFT_MISMATCH",
    "THREAD_REPLY_SEND_CONTROL_STATE_UNREADABLE",
    "THREAD_REPLY_SEND_CONTROL_STATE_MISMATCH",
    "THREAD_REPLY_SEND_READINESS_MISMATCH",
    "THREAD_REPLY_SEND_READY_WITH_EMPTY_COMPOSER",
    "THREAD_REPLY_SEND_DISABLED_AFTER_DRAFT",
})


def default_app_dir() -> Path:
    if os.name == "nt" and os.environ.get("LOCALAPPDATA"):
        return Path(os.environ["LOCALAPPDATA"]) / "Sphinx"
    return Path.home() / ".local" / "share" / "sphinx"


def is_target_record(record: dict) -> bool:
    target = record.get("target")
    return (
        isinstance(target, dict)
        and record.get("workspaceId") == WORKSPACE_ID
        and target.get("channelId") == CHANNEL_ID
        and target.get("rootMessageTimestamp") == ROOT_TIMESTAMP
    )


def safe_mcp_error_code(record: dict) -> str | None:
    raw_error = record.get("sendResponseError")
    if not isinstance(raw_error, str):
        return None
    for candidate in re.findall(r"\b[A-Z][A-Z0-9_]{2,63}\b", raw_error):
        if candidate in SAFE_MCP_ERROR_CODES:
            return candidate
    return None


def safe_evidence_summary(path: Path, record: dict) -> dict:
    send_result = record.get("sendResult")
    send_result = send_result if isinstance(send_result, dict) else {}
    after = record.get("after")
    after = after if isinstance(after, dict) else {}
    after_verification = record.get("afterVerification")
    after_verification = after_verification if isinstance(after_verification, dict) else {}

    returned_message_id = send_result.get("messageId")
    returned_message_id = returned_message_id if isinstance(returned_message_id, str) and returned_message_id else None
    verified_reply_message_id = after.get("replyMessageId")
    verified_reply_message_id = verified_reply_message_id if isinstance(verified_reply_message_id, str) and verified_reply_message_id else None
    latest_observed_reply_message_id = after_verification.get("latestReplyMessageId")
    latest_observed_reply_message_id = (
        latest_observed_reply_message_id
        if isinstance(latest_observed_reply_message_id, str) and latest_observed_reply_message_id
        else None
    )
    baseline = record.get("before")
    baseline = baseline if isinstance(baseline, dict) else {}
    baseline_latest_reply_message_id = baseline.get("latestReplyMessageId")
    baseline_latest_reply_message_id = (
        baseline_latest_reply_message_id
        if isinstance(baseline_latest_reply_message_id, str) and baseline_latest_reply_message_id
        else None
    )

    latest_reply_is_attempt_candidate = (
        after_verification.get("latestReplyMatchesExpectedBody") is True
        and after_verification.get("latestReplyMatchesExpectedAuthor") is True
        and after_verification.get("latestReplyNewerThanBaseline") is True
    )
    message_ids = []
    for value in (
        returned_message_id,
        verified_reply_message_id,
        latest_observed_reply_message_id if latest_reply_is_attempt_candidate else None,
    ):
        if isinstance(value, str) and value and value not in message_ids:
            message_ids.append(value)

    reply_body = record.get("replyBody")
    reply_marker = (
        reply_body
        if isinstance(reply_body, str) and reply_body.startswith(MARKER_PREFIX) and len(reply_body) <= 128
        else None
    )
    status = record.get("status")
    send_attempted = record.get("sendAttempted") is True or status in {
        "SEND_IN_FLIGHT",
        "PASS",
        "SEND_UNVERIFIED_NO_RETRY",
        "SEND_UNCERTAIN",
        "AUDIT_RECORD_MISSING",
        "SEND_RESULT_MISMATCH",
        "PENDING_REVIEW",
    }

    return {
        "file": path.name,
        "mode": record.get("mode") if isinstance(record.get("mode"), str) else None,
        "status": status if isinstance(status, str) else "UNKNOWN",
        "startedAt": record.get("startedAt") if isinstance(record.get("startedAt"), str) else None,
        "completedAt": record.get("completedAt") if isinstance(record.get("completedAt"), str) else None,
        "sendAttempted": send_attempted,
        "requestId": record.get("requestId") if isinstance(record.get("requestId"), str) else None,
        "replyMarker": reply_marker,
        "messageIds": message_ids,
        "sendResultMessageId": returned_message_id,
        "verifiedReplyMessageId": verified_reply_message_id,
        "latestObservedReplyMessageId": latest_observed_reply_message_id,
        "baselineLatestReplyMessageId": baseline_latest_reply_message_id,
        "verification": {
            "targetRootVisible": after_verification.get("targetRootVisible"),
            "latestReplyMatchesExpectedBody": after_verification.get("latestReplyMatchesExpectedBody"),
            "latestReplyMatchesExpectedAuthor": after_verification.get("latestReplyMatchesExpectedAuthor"),
            "latestReplyNewerThanBaseline": after_verification.get("latestReplyNewerThanBaseline"),
            "returnedMessageIdAvailable": returned_message_id is not None,
            "returnedMessageIdMatches": (
                None
                if returned_message_id is None
                else latest_observed_reply_message_id == returned_message_id
            ),
            "exactBodyVisible": after.get("exactBodyVisible"),
            "newerThanBaseline": after.get("newerThanBaseline"),
        },
        "sendResponseErrorPresent": isinstance(record.get("sendResponseError"), str),
        "sendResponseErrorCode": safe_mcp_error_code(record),
        "embeddedAuditOutcome": (
            record.get("audit", {}).get("outcome")
            if isinstance(record.get("audit"), dict)
            else None
        ),
    }


def inspect_evidence(output_dir: Path) -> dict:
    report = {
        "directoryExists": output_dir.is_dir(),
        "validArtifacts": [],
        "ignoredForOtherTarget": 0,
        "unreadableFiles": [],
    }
    if not output_dir.is_dir():
        return report

    for path in sorted(output_dir.glob(f"{EVIDENCE_PREFIX}*.json")):
        try:
            record = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            report["unreadableFiles"].append(path.name)
            continue
        if not isinstance(record, dict):
            report["unreadableFiles"].append(path.name)
            continue
        if not is_target_record(record):
            report["ignoredForOtherTarget"] += 1
            continue
        report["validArtifacts"].append(safe_evidence_summary(path, record))
    return report


def inspect_lock(lock_path: Path) -> dict:
    if not lock_path.exists():
        return {"present": False, "state": "MISSING", "matchesTarget": None}

    result = {
        "present": True,
        "state": "UNREADABLE",
        "matchesTarget": None,
        "file": lock_path.name,
    }
    try:
        lock = json.loads(lock_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return result

    if not isinstance(lock, dict):
        return result

    matches = (
        lock.get("workspaceId") == WORKSPACE_ID
        and lock.get("channelId") == CHANNEL_ID
        and lock.get("rootMessageTimestamp") == ROOT_TIMESTAMP
    )
    result.update({
        "state": "PRESENT_MATCHING_TARGET" if matches else "PRESENT_OTHER_OR_INCOMPLETE_TARGET",
        "matchesTarget": matches,
        "requestId": lock.get("requestId") if isinstance(lock.get("requestId"), str) else None,
        "claimedAt": lock.get("claimedAt") if isinstance(lock.get("claimedAt"), str) else None,
    })
    return result


def inspect_audit_database(database: Path) -> dict:
    if not database.is_file():
        return {"state": "MISSING", "file": database.name, "rows": []}

    result = {"state": "UNREADABLE", "file": database.name, "rows": []}
    uri = f"file:{quote(str(database.resolve()))}?mode=ro"
    try:
        with sqlite3.connect(uri, uri=True, timeout=5.0) as connection:
            connection.row_factory = sqlite3.Row
            connection.execute("PRAGMA query_only = ON")
            tables = {
                row["name"]
                for row in connection.execute(
                    "SELECT name FROM sqlite_master WHERE type = 'table'"
                ).fetchall()
            }
            if "outbound_audit_records" not in tables:
                result["state"] = "TABLE_MISSING"
                return result

            columns = {
                row["name"]
                for row in connection.execute("PRAGMA table_info(outbound_audit_records)").fetchall()
            }
            required = {
                "occurred_at", "provider", "workspace_id", "destination_kind", "destination_id",
                "operation_type", "outcome", "provider_message_id", "thread_root_message_id",
                "matched_rule_index",
            }
            if not required.issubset(columns):
                result["state"] = "SCHEMA_MISMATCH"
                return result

            order_clause = "occurred_at DESC"
            if "id" in columns:
                order_clause += ", id DESC"
            rows = connection.execute(
                f"""
                SELECT occurred_at, provider, workspace_id, destination_kind, destination_id,
                       operation_type, outcome, provider_message_id, thread_root_message_id,
                       matched_rule_index
                FROM outbound_audit_records
                WHERE provider = 'slack'
                  AND workspace_id = ?
                  AND destination_kind = 'CHANNEL' COLLATE NOCASE
                  AND destination_id = ?
                  AND thread_root_message_id = ?
                ORDER BY {order_clause}
                LIMIT 100
                """,
                (WORKSPACE_ID, CHANNEL_ID, ROOT_TIMESTAMP),
            ).fetchall()

            result["state"] = "READ_OK"
            result["rows"] = [
                {
                    "occurredAt": row["occurred_at"],
                    "operationType": row["operation_type"],
                    "outcome": row["outcome"],
                    "providerMessageId": row["provider_message_id"],
                    "threadRootMessageId": row["thread_root_message_id"],
                    "matchedRuleIndex": row["matched_rule_index"],
                }
                for row in rows
            ]
            return result
    except (OSError, sqlite3.Error):
        result["state"] = "QUERY_FAILED"
        return result


def build_assessment(evidence: dict, lock: dict, audit: dict) -> dict:
    artifacts = evidence["validArtifacts"]
    send_artifacts = [item for item in artifacts if item["sendAttempted"]]
    request_ids = sorted({item["requestId"] for item in send_artifacts if item["requestId"]})
    evidence_message_ids = sorted({
        message_id
        for item in send_artifacts
        for message_id in item["messageIds"]
    })
    audit_rows = audit.get("rows", [])
    sent_rows = [row for row in audit_rows if row.get("outcome") == "SENT"]
    sent_message_ids = sorted({
        row["providerMessageId"]
        for row in sent_rows
        if isinstance(row.get("providerMessageId"), str) and row["providerMessageId"]
    })
    matching_ids = sorted(set(evidence_message_ids).intersection(sent_message_ids))
    lock_request_id = lock.get("requestId") if isinstance(lock.get("requestId"), str) else None

    if matching_ids:
        disposition = "SENT_AUDIT_MATCHES_EVIDENCE"
    elif sent_rows:
        disposition = "SENT_AUDIT_ROWS_NEED_SLACK_BODY_CHECK"
    elif send_artifacts or lock.get("present"):
        disposition = "SEND_ATTEMPT_POSSIBLE_OUTCOME_UNRESOLVED"
    else:
        disposition = "NO_SEND_ATTEMPT_FOUND_IN_LOCAL_EVIDENCE"

    return {
        "disposition": disposition,
        "sendAttemptArtifacts": len(send_artifacts),
        "requestIds": request_ids,
        "oneShotLockRequestId": lock_request_id,
        "lockRequestIdMatchesEvidence": (
            lock_request_id in request_ids if lock_request_id and request_ids else None
        ),
        "evidenceMessageIds": evidence_message_ids,
        "sentAuditMessageIds": sent_message_ids,
        "matchingMessageIds": matching_ids,
        "auditRowsForExactThread": len(audit_rows),
        "sentAuditRowsForExactThread": len(sent_rows),
        "retryAllowed": False,
        "manualSlackThreadCheckRequired": True,
        "notes": [
            "The inspector is read-only and does not contact Slack or Sphinx MCP.",
            "A one-shot lock proves that the runner claimed its send slot, not that Slack received a message.",
            "A matching SENT audit row is supporting evidence; the exact reply body and root still require inspection in the synthetic Slack thread.",
            "Do not remove the lock or repeat the one-shot send while the outcome is uncertain.",
        ],
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", type=Path, default=default_app_dir() / "thread-reply-acceptance")
    parser.add_argument("--audit-db", type=Path, default=default_app_dir() / "inbox.db")
    parser.add_argument(
        "--lock-path",
        type=Path,
        default=default_app_dir() / "thread-reply-acceptance" / LOCK_NAME,
    )
    args = parser.parse_args()

    output_dir = args.output_dir.expanduser()
    audit_db = args.audit_db.expanduser()
    lock_path = args.lock_path.expanduser()
    evidence = inspect_evidence(output_dir)
    lock = inspect_lock(lock_path)
    audit = inspect_audit_database(audit_db)

    report = {
        "inspection": "READ_ONLY",
        "generatedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
        "target": {
            "workspaceId": WORKSPACE_ID,
            "channelId": CHANNEL_ID,
            "rootMessageTimestamp": ROOT_TIMESTAMP,
        },
        "evidence": evidence,
        "oneShotLock": lock,
        "audit": audit,
    }
    report["assessment"] = build_assessment(evidence, lock, audit)
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0 if audit["state"] == "READ_OK" else 2


if __name__ == "__main__":
    raise SystemExit(main())
