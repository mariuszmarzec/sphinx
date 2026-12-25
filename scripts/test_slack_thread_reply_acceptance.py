"""Integration tests for the one-shot Slack thread acceptance runner.

Uses a local fake MCP endpoint and SQLite database; never contacts Slack.
"""
from __future__ import annotations

import json
import os
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import unittest

if os.name != "nt":
    import pty
    import select
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

SCRIPT = Path(__file__).with_name("slack-thread-reply-acceptance.py")
WORKSPACE = "T0CJ373PAR1"
CHANNEL = "C0CK3QVB8AC"
ROOT = "1794935682.674949"
OPERATOR = "U0TEST12345"
BASELINE = "1794935694.518399"
SENT_ID = "1794935800.123456"


class FakeMcpState:
    def __init__(self, database: Path):
        self.database = database
        self.latest = {"messageId": BASELINE, "senderId": OPERATOR, "text": "existing test reply"}
        self.send_calls = 0
        self.send_status = "SENT"
        self.lose_send_response = False
        self.verification_text_override: str | None = None
        self.send_error_code: str | None = None
        self.send_lock_seen = False
        self.output_dir: Path | None = None
        self.tools_calls: list[str] = []


class AcceptanceMcpHandler(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        pass

    @property
    def state(self) -> FakeMcpState:
        return self.server.state  # type: ignore[attr-defined]

    def _respond(self, payload: dict, *, session: bool = False, status: int = 200):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        if session:
            self.send_header("Mcp-Session-Id", "fake-session")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        size = int(self.headers.get("Content-Length", "0"))
        request = json.loads(self.rfile.read(size) or b"{}")
        method = request.get("method")
        request_id = request.get("id")
        if method == "initialize":
            self._respond({"jsonrpc": "2.0", "id": request_id, "result": {
                "protocolVersion": "2025-03-26", "capabilities": {},
                "serverInfo": {"name": "acceptance-test-mcp", "version": "1"},
            }}, session=True)
            return
        if method == "notifications/initialized":
            self.send_response(202)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if method == "tools/list":
            result = {"tools": [{"name": "sphinx_threads_view"}, {"name": "sphinx_send_message"}]}
        elif method == "tools/call":
            name = request["params"]["name"]
            arguments = request["params"]["arguments"]
            self.state.tools_calls.append(name)
            if name == "sphinx_threads_view":
                data = {"capturedAt": "2026-12-20T14:00:00Z", "entries": [{
                    "conversationId": CHANNEL,
                    "rootMessageTs": ROOT,
                    "latestReply": dict(self.state.latest),
                }]}
            elif name == "sphinx_send_message":
                self.state.send_calls += 1
                lock_files = list(self.state.output_dir.glob("thread-reply-acceptance-*.json")) if self.state.output_dir else []
                self.state.send_lock_seen = any(
                    json.loads(path.read_text(encoding="utf-8")).get("status") == "SEND_IN_FLIGHT"
                    and json.loads(path.read_text(encoding="utf-8")).get("sendAttempted") is True
                    for path in lock_files
                )
                if self.state.send_error_code:
                    data = {"error": self.state.send_error_code}
                    tool_result = {
                        "content": [{"type": "text", "text": json.dumps(data)}],
                        "structuredContent": data,
                        "isError": True,
                    }
                    self._respond({"jsonrpc": "2.0", "id": request_id, "result": tool_result})
                    return
                if self.state.send_status == "PENDING_REVIEW":
                    data = {"status": "PENDING_REVIEW", "requestId": arguments["requestId"]}
                else:
                    body = arguments["body"]
                    data = {"status": "SENT", "messageId": SENT_ID,
                            "threadRootTimestamp": ROOT, "requestId": arguments["requestId"]}
                    self.state.latest = {
                        "messageId": SENT_ID,
                        "senderId": OPERATOR,
                        "text": self.state.verification_text_override or body,
                    }
                    with sqlite3.connect(self.state.database) as connection:
                        connection.execute(
                            """INSERT INTO outbound_audit_records (
                                occurred_at, provider, workspace_id, destination_kind, destination_id,
                                operation_type, outcome, provider_message_id, thread_root_message_id,
                                matched_rule_index, id
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                            ("2026-12-20T14:00:00Z", "slack", WORKSPACE, "CHANNEL", CHANNEL,
                             "MANUAL", "SENT", SENT_ID, ROOT, 0, "audit-1"),
                        )
                    if self.state.lose_send_response:
                        # Simulate the provider mutation succeeding while the HTTP response is lost.
                        self.close_connection = True
                        return
            else:
                raise AssertionError(f"Unexpected MCP tool: {name}")
            result = {"content": [{"type": "text", "text": json.dumps(data)}],
                      "structuredContent": data, "isError": False}
        else:
            raise AssertionError(f"Unexpected MCP method: {method}")
        self._respond({"jsonrpc": "2.0", "id": request_id, "result": result})

    def do_DELETE(self):
        self.send_response(200)
        self.send_header("Content-Length", "0")
        self.end_headers()


class ThreadReplyAcceptanceRunnerTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="sphinx-thread-acceptance-test-")
        self.root_dir = Path(self.temp.name)
        self.home = self.root_dir / "home"
        self.home.mkdir()
        self.env = os.environ.copy()
        self.env["HOME"] = str(self.home)
        self.env["LOCALAPPDATA"] = str(self.root_dir / "localappdata")
        self.database = self.root_dir / "inbox.db"
        with sqlite3.connect(self.database) as connection:
            connection.execute("""CREATE TABLE outbound_audit_records (
                occurred_at TEXT, provider TEXT, workspace_id TEXT, destination_kind TEXT,
                destination_id TEXT, operation_type TEXT, outcome TEXT, provider_message_id TEXT,
                thread_root_message_id TEXT, matched_rule_index INTEGER, id TEXT
            )""")
        self.state = FakeMcpState(self.database)
        self.server = HTTPServer(("127.0.0.1", 0), AcceptanceMcpHandler)
        self.server.state = self.state  # type: ignore[attr-defined]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        selectors = {key: "captured-selector" for key in (
            "sendComposerRootSelector", "sendComposerSelector", "sendComposerConversationIdAttribute",
            "sendComposerEditorSelector", "sendButtonSelector", "sendButtonLabelAttribute",
            "directMessagePeerRowSelector", "directMessagePeerMemberSelector",
            "directMessagePeerMemberIdAttribute",
        )}
        selectors["sendButtonExactLabels"] = ["Send message"]
        self.config = self.root_dir / "sphinx.json"
        self.config.write_text(json.dumps({
            "slack": {"workspaceId": WORKSPACE, "workspaceUrl": "https://sphinx-lab.slack.com",
                      "currentUserId": OPERATOR, "sendMessagesEnabled": True,
                      "threadRepliesEnabled": True, "selectors": selectors},
            "mcp": {"enabled": True, "port": self.server.server_port, "endpointPath": "/mcp"},
            "outbound": {"allowlistRegex": [f"^slack://{WORKSPACE}/channel/{CHANNEL}$"],
                         "slackNameAllowlist": []},
        }), encoding="utf-8")
        self.output = self.root_dir / "evidence"
        self.state.output_dir = self.output

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)
        self.temp.cleanup()

    def run_runner(self, *extra: str, approval: str | None = "approve") -> subprocess.CompletedProcess:
        command = [
            sys.executable, str(SCRIPT), "--config", str(self.config),
            "--audit-db", str(self.database), "--output-dir", str(self.output), *extra,
        ]
        if "--execute" not in extra:
            return subprocess.run(
                command, text=True, capture_output=True, timeout=30, check=False, env=self.env,
            )
        if os.name == "nt":
            self.skipTest("The interactive confirmation integration test requires a POSIX pseudo-terminal")

        master_fd, slave_fd = pty.openpty()
        process = None
        output = bytearray()
        approval_sent = False
        deadline = time.monotonic() + 30
        try:
            process = subprocess.Popen(
                command,
                stdin=slave_fd,
                stdout=slave_fd,
                stderr=slave_fd,
                close_fds=True,
                env=self.env,
            )
            os.close(slave_fd)
            slave_fd = -1
            marker = b"Exact approval phrase: "
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise subprocess.TimeoutExpired(command, 30)
                ready, _, _ = select.select([master_fd], [], [], remaining)
                if not ready:
                    raise subprocess.TimeoutExpired(command, 30)
                try:
                    chunk = os.read(master_fd, 4096)
                except OSError:
                    break
                if not chunk:
                    break
                output.extend(chunk)
                if not approval_sent and marker in output:
                    approval_output = output.split(marker, 1)[1]
                    if b"\n" not in approval_output:
                        continue
                    line = approval_output.split(b"\n", 1)[0].rstrip(b"\r")
                    expected_phrase = line.decode("utf-8")
                    if approval is None:
                        os.write(master_fd, b"\x04")
                    else:
                        response = expected_phrase if approval == "approve" else approval
                        os.write(master_fd, response.encode("utf-8") + b"\n")
                    approval_sent = True
            return_code = process.wait(timeout=max(1, deadline - time.monotonic()))
            return subprocess.CompletedProcess(
                command, return_code, output.decode("utf-8", errors="replace"), "",
            )
        finally:
            if process is not None and process.poll() is None:
                process.kill()
                process.wait(timeout=5)
            if slave_fd >= 0:
                os.close(slave_fd)
            os.close(master_fd)

    def evidence_files(self) -> list[Path]:
        return sorted(self.output.glob("thread-reply-acceptance-*.json"))

    def test_dry_run_checks_target_without_sending(self):
        result = self.run_runner()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("DRY RUN READY", result.stdout)
        self.assertEqual(0, self.state.send_calls)
        record = json.loads(self.evidence_files()[-1].read_text(encoding="utf-8"))
        self.assertEqual("DRY_RUN_READY", record["status"])
        self.assertFalse(record.get("sendAttempted", False))

    def test_execute_verifies_exact_reply_and_audit_and_refuses_duplicate(self):
        result = self.run_runner("--execute")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("PASS", result.stdout)
        self.assertEqual(1, self.state.send_calls)
        self.assertTrue(self.state.send_lock_seen, "The durable send lock must exist before MCP receives the send call")
        record = json.loads(self.evidence_files()[-1].read_text(encoding="utf-8"))
        self.assertEqual("PASS", record["status"])
        self.assertTrue(record["sendAttempted"])
        self.assertEqual(ROOT, record["after"]["rootMessageTimestamp"])
        self.assertEqual(SENT_ID, record["after"]["replyMessageId"])
        self.assertEqual("SENT", record["audit"]["outcome"])
        self.assertEqual(ROOT, record["audit"]["thread_root_message_id"])
        self.assertEqual(
            {
                "confirmedAt": record["operatorExactBodyConfirmation"]["confirmedAt"],
                "workspaceId": WORKSPACE,
                "channelId": CHANNEL,
                "rootMessageTimestamp": ROOT,
            },
            record["operatorExactBodyConfirmation"],
        )
        self.assertIn(
            f"Exact approval phrase: SEND {WORKSPACE}/{CHANNEL}/{ROOT} {record['replyBody']}",
            result.stdout,
        )

        alternate_output = self.root_dir / "alternate-evidence"
        duplicate = self.run_runner("--execute", "--output-dir", str(alternate_output))
        self.assertEqual(2, duplicate.returncode)
        self.assertIn("one-shot acceptance lock already exists", duplicate.stdout + duplicate.stderr)
        self.assertEqual(1, self.state.send_calls, "A second send must never be attempted, even with another evidence directory")

    def test_lost_send_response_is_verified_read_only_without_retry(self):
        self.state.lose_send_response = True
        result = self.run_runner("--execute")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("PASS", result.stdout)
        self.assertEqual(1, self.state.send_calls)
        self.assertTrue(self.state.send_lock_seen)
        record = json.loads(self.evidence_files()[-1].read_text(encoding="utf-8"))
        self.assertEqual("PASS", record["status"])
        self.assertIn("sendResponseError", record)
        self.assertEqual(SENT_ID, record["after"]["replyMessageId"])

        duplicate = self.run_runner("--execute")
        self.assertEqual(2, duplicate.returncode)
        self.assertEqual(1, self.state.send_calls, "A lost send response must never trigger another send")

    def test_pending_review_is_terminal_for_this_one_shot_runner(self):
        self.state.send_status = "PENDING_REVIEW"
        result = self.run_runner("--execute")
        self.assertEqual(3, result.returncode)
        self.assertEqual(1, self.state.send_calls)
        record = json.loads(self.evidence_files()[-1].read_text(encoding="utf-8"))
        self.assertEqual("PENDING_REVIEW", record["status"])
        self.assertTrue(record["sendAttempted"])

        duplicate = self.run_runner("--execute")
        self.assertEqual(2, duplicate.returncode)
        self.assertEqual(1, self.state.send_calls)

    def test_noninteractive_execute_refuses_before_claiming_lock_or_sending(self):
        command = [
            sys.executable, str(SCRIPT), "--config", str(self.config),
            "--audit-db", str(self.database), "--output-dir", str(self.output), "--execute",
        ]
        result = subprocess.run(
            command, input="", text=True, capture_output=True, timeout=30, check=False, env=self.env,
        )
        self.assertEqual(2, result.returncode, result.stdout + result.stderr)
        self.assertIn("Exact-body approval requires an interactive terminal", result.stderr)
        self.assertEqual(0, self.state.send_calls)
        self.assertFalse((self.home / ".local" / "share" / "sphinx" /
                          "thread-reply-acceptance" /
                          "thread-reply-acceptance-one-shot.lock").exists())
        record = json.loads(self.evidence_files()[-1].read_text(encoding="utf-8"))
        self.assertEqual("PREFLIGHT_BLOCKED", record["status"])
        self.assertFalse(record.get("sendAttempted", False))
        self.assertNotIn("sphinx_send_message", self.state.tools_calls)

    def test_wrong_exact_body_approval_refuses_before_claiming_lock_or_sending(self):
        result = self.run_runner("--execute", approval="SEND wrong-target wrong-body")
        self.assertEqual(2, result.returncode, result.stdout)
        self.assertIn("Exact-body approval did not match", result.stdout)
        self.assertEqual(0, self.state.send_calls)
        self.assertFalse((self.home / ".local" / "share" / "sphinx" /
                          "thread-reply-acceptance" /
                          "thread-reply-acceptance-one-shot.lock").exists())
        record = json.loads(self.evidence_files()[-1].read_text(encoding="utf-8"))
        self.assertEqual("PREFLIGHT_BLOCKED", record["status"])
        self.assertFalse(record.get("sendAttempted", False))
        self.assertNotIn("operatorExactBodyConfirmation", record)
        self.assertNotIn("sphinx_send_message", self.state.tools_calls)

    def test_missing_exact_body_approval_refuses_before_claiming_lock_or_sending(self):
        result = self.run_runner("--execute", approval=None)
        self.assertEqual(2, result.returncode, result.stdout)
        self.assertIn("No exact-body approval was received", result.stdout)
        self.assertEqual(0, self.state.send_calls)
        self.assertFalse((self.home / ".local" / "share" / "sphinx" /
                          "thread-reply-acceptance" /
                          "thread-reply-acceptance-one-shot.lock").exists())
        record = json.loads(self.evidence_files()[-1].read_text(encoding="utf-8"))
        self.assertEqual("PREFLIGHT_BLOCKED", record["status"])
        self.assertFalse(record.get("sendAttempted", False))
        self.assertNotIn("sphinx_send_message", self.state.tools_calls)

    def test_existing_one_shot_lock_refuses_before_any_mcp_call(self):
        state_dir = self.home / ".local" / "share" / "sphinx" / "thread-reply-acceptance"
        state_dir.mkdir(parents=True, exist_ok=True)
        (state_dir / "thread-reply-acceptance-one-shot.lock").write_text(
            json.dumps({"requestId": "previous-attempt"}), encoding="utf-8"
        )
        result = self.run_runner("--execute")
        self.assertEqual(2, result.returncode)
        self.assertIn("one-shot acceptance lock already exists", result.stdout + result.stderr)
        self.assertEqual(0, self.state.send_calls)
        self.assertEqual([], self.state.tools_calls)

    def test_send_error_does_not_claim_unchanged_baseline_as_returned_message_id(self):
        self.state.send_error_code = "THREAD_REPLY_POST_SEND_UNVERIFIED"
        result = self.run_runner("--execute")
        self.assertEqual(4, result.returncode, result.stdout + result.stderr)
        self.assertEqual(1, self.state.send_calls)
        record = json.loads(self.evidence_files()[-1].read_text(encoding="utf-8"))

        self.assertEqual("SEND_UNVERIFIED_NO_RETRY", record["status"])
        self.assertEqual(
            "MCP tool sphinx_send_message returned error: THREAD_REPLY_POST_SEND_UNVERIFIED",
            record["sendResponseError"],
        )
        self.assertEqual(BASELINE, record["afterVerification"]["latestReplyMessageId"])
        self.assertFalse(record["afterVerification"]["latestReplyNewerThanBaseline"])
        self.assertFalse(record["afterVerification"]["latestReplyMatchesExpectedBody"])
        self.assertFalse(record["afterVerification"]["returnedMessageIdAvailable"])
        self.assertIsNone(record["afterVerification"]["returnedMessageIdMatches"])
        with sqlite3.connect(self.database) as connection:
            sent_rows = connection.execute(
                "SELECT COUNT(*) FROM outbound_audit_records WHERE outcome = 'SENT'"
            ).fetchone()[0]
        self.assertEqual(0, sent_rows)

    def test_failed_verification_artifact_does_not_leak_threads_text(self):
        self.state.verification_text_override = "PRIVATE_UNRELATED_THREAD_TEXT"
        result = self.run_runner("--execute")
        self.assertEqual(4, result.returncode, result.stdout + result.stderr)
        self.assertEqual(1, self.state.send_calls)
        record = json.loads(self.evidence_files()[-1].read_text(encoding="utf-8"))
        self.assertEqual("SEND_UNVERIFIED_NO_RETRY", record["status"])
        self.assertFalse(record["afterVerification"]["latestReplyMatchesExpectedBody"])
        self.assertTrue(record["afterVerification"]["returnedMessageIdAvailable"])
        self.assertTrue(record["afterVerification"]["returnedMessageIdMatches"])
        self.assertNotIn("afterSnapshot", record)
        self.assertNotIn("PRIVATE_UNRELATED_THREAD_TEXT", json.dumps(record))

    def test_wrong_workspace_config_is_rejected_before_mcp(self):
        config = json.loads(self.config.read_text(encoding="utf-8"))
        config["slack"]["workspaceId"] = "TNOTSPHINX"
        self.config.write_text(json.dumps(config), encoding="utf-8")
        result = self.run_runner("--execute")
        self.assertEqual(2, result.returncode)
        self.assertIn("Refusing non-Sphinx-Lab workspace", result.stdout + result.stderr)
        self.assertEqual([], self.state.tools_calls)


if __name__ == "__main__":
    unittest.main(verbosity=2)
