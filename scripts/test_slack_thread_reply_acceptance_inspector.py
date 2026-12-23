"""Tests for the read-only interrupted thread-reply acceptance inspector."""
from __future__ import annotations

import hashlib
import json
import os
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("inspect-slack-thread-reply-acceptance.py")
WORKSPACE = "T0CJ373PAR1"
CHANNEL = "C0CK3QVB8AC"
ROOT = "1794935682.674949"
REQUEST = "sphinx-thread-acceptance-20261220T194500Z"
REPLY_BODY = "Sphinx thread-reply acceptance 20261220T194500Z"
MESSAGE_ID = "1794935999.123456"


class ThreadReplyAcceptanceInspectorTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="sphinx-thread-inspector-test-")
        self.root_dir = Path(self.temp.name)
        self.output = self.root_dir / "thread-reply-acceptance"
        self.output.mkdir()
        self.database = self.root_dir / "inbox.db"
        self.lock = self.output / "thread-reply-acceptance-one-shot.lock"
        with sqlite3.connect(self.database) as connection:
            connection.execute(
                """CREATE TABLE outbound_audit_records (
                    occurred_at TEXT, provider TEXT, workspace_id TEXT, destination_kind TEXT,
                    destination_id TEXT, operation_type TEXT, outcome TEXT, provider_message_id TEXT,
                    thread_root_message_id TEXT, matched_rule_index INTEGER, id TEXT
                )"""
            )

        self.env = os.environ.copy()
        self.env["HOME"] = str(self.root_dir / "home")
        self.env["LOCALAPPDATA"] = str(self.root_dir / "localappdata")
        Path(self.env["HOME"]).mkdir()

    def tearDown(self):
        self.temp.cleanup()

    def write_evidence(self, filename: str, **fields):
        record = {
            "schemaVersion": 1,
            "workspaceId": WORKSPACE,
            "target": {"channelId": CHANNEL, "rootMessageTimestamp": ROOT},
            **fields,
        }
        path = self.output / filename
        path.write_text(json.dumps(record), encoding="utf-8")
        return path

    def write_lock(self):
        self.lock.write_text(
            json.dumps({
                "workspaceId": WORKSPACE,
                "channelId": CHANNEL,
                "rootMessageTimestamp": ROOT,
                "requestId": REQUEST,
                "claimedAt": "2026-12-20T19:45:00Z",
            }),
            encoding="utf-8",
        )

    def insert_audit(self, *, message_id=MESSAGE_ID, root=ROOT, outcome="SENT", record_id="audit-1",
                     destination_kind="channel"):
        with sqlite3.connect(self.database) as connection:
            connection.execute(
                """INSERT INTO outbound_audit_records (
                    occurred_at, provider, workspace_id, destination_kind, destination_id,
                    operation_type, outcome, provider_message_id, thread_root_message_id,
                    matched_rule_index, id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    "2026-12-20T19:45:10Z", "slack", WORKSPACE, destination_kind, CHANNEL,
                    "MANUAL", outcome, message_id, root, 0, record_id,
                ),
            )

    def run_inspector(self, *extra: str) -> subprocess.CompletedProcess:
        return subprocess.run(
            [
                sys.executable, str(SCRIPT),
                "--output-dir", str(self.output),
                "--audit-db", str(self.database),
                "--lock-path", str(self.lock),
                *extra,
            ],
            text=True,
            capture_output=True,
            timeout=10,
            check=False,
            env=self.env,
        )

    def test_correlates_inflight_failure_lock_and_sent_audit_without_writing(self):
        self.write_evidence(
            "thread-reply-acceptance-dry-run.json",
            mode="DRY_RUN",
            status="DRY_RUN_READY",
            sendAttempted=False,
            startedAt="2026-12-20T19:44:00Z",
        )
        self.write_evidence(
            "thread-reply-acceptance-in-flight.json",
            mode="EXECUTE",
            status="SEND_IN_FLIGHT",
            sendAttempted=True,
            requestId=REQUEST,
            replyBody=REPLY_BODY,
            startedAt="2026-12-20T19:45:00Z",
        )
        self.write_evidence(
            "thread-reply-acceptance-failure.json",
            mode="EXECUTE",
            status="SEND_UNVERIFIED_NO_RETRY",
            sendAttempted=True,
            requestId=REQUEST,
            replyBody=REPLY_BODY,
            afterVerification={
                "targetRootVisible": True,
                "latestReplyMessageId": MESSAGE_ID,
                "latestReplyMatchesExpectedBody": True,
                "latestReplyMatchesExpectedAuthor": True,
                "latestReplyNewerThanBaseline": True,
                "returnedMessageIdMatches": True,
            },
            startedAt="2026-12-20T19:45:00Z",
        )
        self.write_evidence(
            "thread-reply-acceptance-other-thread.json",
            mode="EXECUTE",
            status="PASS",
            sendAttempted=True,
            target={"channelId": "COTHER", "rootMessageTimestamp": ROOT},
        )
        self.write_lock()
        self.insert_audit()

        database_before = hashlib.sha256(self.database.read_bytes()).hexdigest()
        lock_before = self.lock.read_bytes()
        evidence_before = {
            path.name: path.read_bytes()
            for path in self.output.glob("thread-reply-acceptance-*.json")
        }

        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)

        self.assertEqual("READ_ONLY", report["inspection"])
        self.assertEqual("PRESENT_MATCHING_TARGET", report["oneShotLock"]["state"])
        self.assertEqual(REQUEST, report["oneShotLock"]["requestId"])
        self.assertEqual(3, len(report["evidence"]["validArtifacts"]))
        self.assertEqual(1, report["evidence"]["ignoredForOtherTarget"])
        self.assertEqual("READ_OK", report["audit"]["state"])
        self.assertEqual(1, len(report["audit"]["rows"]))
        self.assertEqual("SENT", report["audit"]["rows"][0]["outcome"])
        self.assertEqual(MESSAGE_ID, report["audit"]["rows"][0]["providerMessageId"])

        assessment = report["assessment"]
        self.assertEqual("SENT_AUDIT_MATCHES_EVIDENCE", assessment["disposition"])
        self.assertEqual([MESSAGE_ID], assessment["matchingMessageIds"])
        self.assertFalse(assessment["retryAllowed"])
        self.assertTrue(assessment["manualSlackThreadCheckRequired"])
        failed_artifact = next(
            item for item in report["evidence"]["validArtifacts"]
            if item["status"] == "SEND_UNVERIFIED_NO_RETRY"
        )
        self.assertEqual(REPLY_BODY, failed_artifact["replyMarker"])
        self.assertEqual([MESSAGE_ID], failed_artifact["messageIds"])
        self.assertEqual(MESSAGE_ID, failed_artifact["latestObservedReplyMessageId"])
        self.assertFalse(failed_artifact["verification"]["returnedMessageIdAvailable"])
        self.assertIsNone(failed_artifact["verification"]["returnedMessageIdMatches"])

        self.assertEqual(database_before, hashlib.sha256(self.database.read_bytes()).hexdigest())
        self.assertEqual(lock_before, self.lock.read_bytes())
        self.assertEqual(
            evidence_before,
            {path.name: path.read_bytes() for path in self.output.glob("thread-reply-acceptance-*.json")},
        )

    def test_unchanged_baseline_reply_is_not_attributed_to_the_send_attempt(self):
        self.write_evidence(
            "thread-reply-acceptance-baseline-unchanged.json",
            mode="EXECUTE",
            status="SEND_UNVERIFIED_NO_RETRY",
            sendAttempted=True,
            requestId=REQUEST,
            replyBody=REPLY_BODY,
            before={"latestReplyMessageId": "1794935694.518399"},
            afterVerification={
                "targetRootVisible": True,
                "latestReplyMessageId": "1794935694.518399",
                "latestReplyMatchesExpectedBody": False,
                "latestReplyMatchesExpectedAuthor": True,
                "latestReplyNewerThanBaseline": False,
                "returnedMessageIdMatches": True,
            },
            sendResponseError=(
                "MCP tool sphinx_send_message returned error: THREAD_REPLY_POST_SEND_UNVERIFIED"
            ),
            startedAt="2026-12-20T19:45:00Z",
        )
        self.write_lock()

        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)
        artifact = report["evidence"]["validArtifacts"][0]

        self.assertEqual([], artifact["messageIds"])
        self.assertIsNone(artifact["sendResultMessageId"])
        self.assertEqual("1794935694.518399", artifact["latestObservedReplyMessageId"])
        self.assertEqual("1794935694.518399", artifact["baselineLatestReplyMessageId"])
        self.assertFalse(artifact["verification"]["returnedMessageIdAvailable"])
        self.assertIsNone(artifact["verification"]["returnedMessageIdMatches"])
        self.assertEqual("THREAD_REPLY_POST_SEND_UNVERIFIED", artifact["sendResponseErrorCode"])
        self.assertEqual(
            "SEND_ATTEMPT_POSSIBLE_OUTCOME_UNRESOLVED",
            report["assessment"]["disposition"],
        )
        self.assertFalse(report["assessment"]["retryAllowed"])

    def test_lock_without_artifacts_or_audit_stays_unresolved_and_never_allows_retry(self):
        self.write_lock()

        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)

        self.assertEqual("SEND_ATTEMPT_POSSIBLE_OUTCOME_UNRESOLVED", report["assessment"]["disposition"])
        self.assertTrue(report["oneShotLock"]["present"])
        self.assertEqual(0, report["assessment"]["sendAttemptArtifacts"])
        self.assertFalse(report["assessment"]["retryAllowed"])
        self.assertTrue(report["assessment"]["manualSlackThreadCheckRequired"])

    def test_other_thread_audit_rows_are_not_returned(self):
        self.insert_audit(root="1794935000.000001")

        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)

        self.assertEqual([], report["audit"]["rows"])
        self.assertEqual(0, report["assessment"]["auditRowsForExactThread"])

    def test_lowercase_channel_kind_is_matched(self):
        """Production audit rows persist lowercase 'channel'; the inspector must find them."""
        self.insert_audit(destination_kind="channel", record_id="audit-lower")

        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)

        self.assertEqual("READ_OK", report["audit"]["state"])
        self.assertEqual(1, len(report["audit"]["rows"]))
        self.assertEqual(MESSAGE_ID, report["audit"]["rows"][0]["providerMessageId"])

    def test_uppercase_channel_kind_is_matched(self):
        """Legacy/canonical uppercase 'CHANNEL' rows must also be found for compatibility."""
        self.insert_audit(destination_kind="CHANNEL", record_id="audit-upper")

        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)

        self.assertEqual("READ_OK", report["audit"]["state"])
        self.assertEqual(1, len(report["audit"]["rows"]))
        self.assertEqual(MESSAGE_ID, report["audit"]["rows"][0]["providerMessageId"])

    def test_mixed_casing_rows_all_returned(self):
        """Both lowercase and uppercase rows coexist and are all returned."""
        self.insert_audit(destination_kind="channel", record_id="audit-lower", message_id="msg-lower")
        self.insert_audit(destination_kind="CHANNEL", record_id="audit-upper", message_id="msg-upper")

        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)

        self.assertEqual("READ_OK", report["audit"]["state"])
        self.assertEqual(2, len(report["audit"]["rows"]))
        message_ids = {row["providerMessageId"] for row in report["audit"]["rows"]}
        self.assertEqual({"msg-lower", "msg-upper"}, message_ids)

    def test_non_channel_kind_is_excluded(self):
        """Rows with a different destination kind (e.g. 'dm') must not be returned."""
        self.insert_audit(destination_kind="dm", record_id="audit-dm", message_id="msg-dm")

        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)

        self.assertEqual("READ_OK", report["audit"]["state"])
        self.assertEqual([], report["audit"]["rows"])

    def test_invalid_evidence_is_reported_by_filename_without_aborting(self):
        bad = self.output / "thread-reply-acceptance-corrupt.json"
        bad.write_text("{", encoding="utf-8")

        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)

        self.assertEqual([bad.name], report["evidence"]["unreadableFiles"])
        self.assertEqual("NO_SEND_ATTEMPT_FOUND_IN_LOCAL_EVIDENCE", report["assessment"]["disposition"])

    def test_missing_database_reports_incomplete_without_network_or_mutation(self):
        missing = self.root_dir / "missing.db"
        result = self.run_inspector("--audit-db", str(missing))
        self.assertEqual(2, result.returncode)
        report = json.loads(result.stdout)

        self.assertEqual("MISSING", report["audit"]["state"])
        self.assertFalse(report["assessment"]["retryAllowed"])
        self.assertTrue(report["assessment"]["manualSlackThreadCheckRequired"])

    # ── Typed thread composer preflight code recognition (issue #331, REQ-AUTO-003) ──

    def test_typed_thread_composer_prefault_codes_are_recognized(self):
        """Each of the 10 new typed codes written to sendResponseError is surfaced by the inspector."""
        for idx, code in enumerate(_TYPED_PREFAULT_CODES, start=1):
            filename = f"thread-reply-acceptance-prefault-code-{idx:02d}.json"
            self.write_evidence(
                filename,
                mode="EXECUTE",
                status="SEND_FAILED",
                sendAttempted=True,
                requestId=REQUEST,
                replyBody=REPLY_BODY,
                sendResponseError=f"MCP tool sphinx_send_message returned error: {code}",
                startedAt="2026-12-20T19:45:00Z",
            )

        self.write_lock()
        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)

        # Artifacts are in filename-sorted order; the evidence filenames sort as
        # prefault-code-01 … prefault-code-10, matching _TYPED_PREFAULT_CODES order.
        artifacts = report["evidence"]["validArtifacts"]
        self.assertEqual(10, len(artifacts))
        for idx, code in enumerate(_TYPED_PREFAULT_CODES):
            with self.subTest(code=code):
                self.assertEqual(code, artifacts[idx]["sendResponseErrorCode"])
                self.assertEqual("SEND_FAILED", artifacts[idx]["status"])
                self.assertTrue(artifacts[idx]["sendAttempted"])

        # Read-only invariants
        self.assertEqual("READ_ONLY", report["inspection"])
        self.assertFalse(report["assessment"]["retryAllowed"])
        self.assertTrue(report["assessment"]["manualSlackThreadCheckRequired"])

    def test_success_code_thread_composer_ready_is_not_recognized(self):
        """THREAD_REPLY_COMPOSER_READY is a success code, not a safe error; sendResponseErrorCode is None."""
        self.write_evidence(
            "thread-reply-acceptance-prefault-success.json",
            mode="EXECUTE",
            status="SEND_FAILED",
            sendAttempted=True,
            requestId=REQUEST,
            replyBody=REPLY_BODY,
            sendResponseError=(
                "MCP tool sphinx_send_message returned error: THREAD_REPLY_COMPOSER_READY"
            ),
            startedAt="2026-12-20T19:45:00Z",
        )
        self.write_lock()

        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)
        artifact = report["evidence"]["validArtifacts"][0]

        self.assertIsNone(artifact["sendResponseErrorCode"])
        self.assertEqual("READ_ONLY", report["inspection"])
        self.assertFalse(report["assessment"]["retryAllowed"])
        self.assertTrue(report["assessment"]["manualSlackThreadCheckRequired"])

    def test_unknown_code_fails_closed_to_none(self):
        """An unrecognized code such as THREAD_REPLY_UNEXPECTED_BOGUS is not surfaced."""
        self.write_evidence(
            "thread-reply-acceptance-prefault-bogus.json",
            mode="EXECUTE",
            status="SEND_FAILED",
            sendAttempted=True,
            requestId=REQUEST,
            replyBody=REPLY_BODY,
            sendResponseError=(
                "MCP tool sphinx_send_message returned error: THREAD_REPLY_UNEXPECTED_BOGUS"
            ),
            startedAt="2026-12-20T19:45:00Z",
        )
        self.write_lock()

        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)
        artifact = report["evidence"]["validArtifacts"][0]

        self.assertIsNone(artifact["sendResponseErrorCode"])
        self.assertEqual("READ_ONLY", report["inspection"])
        self.assertFalse(report["assessment"]["retryAllowed"])
        self.assertTrue(report["assessment"]["manualSlackThreadCheckRequired"])

    def test_legacy_combined_code_is_still_recognized(self):
        """THREAD_COMPOSER_NOT_EMPTY_OR_UNSYNCHRONIZED remains in the safe-code set for old evidence."""
        self.write_evidence(
            "thread-reply-acceptance-prefault-legacy.json",
            mode="EXECUTE",
            status="SEND_FAILED",
            sendAttempted=True,
            requestId=REQUEST,
            replyBody=REPLY_BODY,
            sendResponseError=(
                "MCP tool sphinx_send_message returned error: "
                "THREAD_COMPOSER_NOT_EMPTY_OR_UNSYNCHRONIZED"
            ),
            startedAt="2026-12-20T19:45:00Z",
        )
        self.write_lock()

        result = self.run_inspector()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        report = json.loads(result.stdout)
        artifact = report["evidence"]["validArtifacts"][0]

        self.assertEqual(
            "THREAD_COMPOSER_NOT_EMPTY_OR_UNSYNCHRONIZED",
            artifact["sendResponseErrorCode"],
        )
        self.assertEqual("READ_ONLY", report["inspection"])
        self.assertFalse(report["assessment"]["retryAllowed"])
        self.assertTrue(report["assessment"]["manualSlackThreadCheckRequired"])


# Module-level constant used by test_typed_thread_composer_prefault_codes_are_recognized;
# resolved at call time, so it may appear after the class definition.
_TYPED_PREFAULT_CODES = [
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
]


if __name__ == "__main__":
    unittest.main(verbosity=2)
