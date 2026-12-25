#!/usr/bin/env python3
"""Run the one-shot, fail-closed Sphinx Lab thread-reply acceptance.

This script talks only to the loopback Sphinx MCP host. It never navigates Slack,
never retries a send, and verifies the exact reply plus its durable audit record.
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import re
import sqlite3
import sys
import time
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlparse
from urllib.request import Request, urlopen

WORKSPACE_ID = "T0CJ373PAR1"
CHANNEL_ID = "C0CK3QVB8AC"
ROOT_TIMESTAMP = "1794935682.674949"
MARKER_PREFIX = "Sphinx thread-reply acceptance "
SLACK_TS_RE = re.compile(r"^\d{10}\.\d{6}$")


class AcceptanceError(RuntimeError):
    pass


def default_config_path() -> Path:
    if os.name == "nt" and os.environ.get("LOCALAPPDATA"):
        return Path(os.environ["LOCALAPPDATA"]) / "Sphinx" / "sphinx.json"
    return Path.home() / ".config" / "sphinx" / "sphinx.json"


def default_app_dir() -> Path:
    if os.name == "nt" and os.environ.get("LOCALAPPDATA"):
        return Path(os.environ["LOCALAPPDATA"]) / "Sphinx"
    return Path.home() / ".local" / "share" / "sphinx"


def load_config(path: Path) -> dict:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError as exc:
        raise AcceptanceError(f"Sphinx config not found: {path}") from exc
    except (OSError, json.JSONDecodeError) as exc:
        raise AcceptanceError(f"Could not read Sphinx config {path}: {exc}") from exc
    if not isinstance(value, dict):
        raise AcceptanceError("Sphinx config root must be a JSON object")
    return value


def validate_config(config: dict, *, require_send: bool) -> tuple[str, str, Path]:
    slack = config.get("slack")
    if not isinstance(slack, dict):
        raise AcceptanceError("Config has no slack object")
    if slack.get("workspaceId") != WORKSPACE_ID:
        raise AcceptanceError(f"Refusing non-Sphinx-Lab workspace; expected {WORKSPACE_ID}")
    workspace_url = slack.get("workspaceUrl", "")
    parsed = urlparse(workspace_url)
    allowed_url = parsed.scheme == "https" and (
        parsed.hostname == "sphinx-lab.slack.com"
        or (parsed.hostname == "app.slack.com" and re.fullmatch(rf"/client/{WORKSPACE_ID}(?:/.*)?", parsed.path) is not None)
    )
    if not allowed_url:
        raise AcceptanceError("workspaceUrl must point to the synthetic Sphinx Lab workspace")
    operator_id = slack.get("currentUserId", "")
    if not isinstance(operator_id, str) or not re.fullmatch(r"U[A-Z0-9]{4,30}", operator_id):
        raise AcceptanceError("slack.currentUserId must be the configured Sphinx Lab test-user ID")

    mcp = config.get("mcp") or {}
    if not isinstance(mcp, dict) or mcp.get("enabled", False) is not True:
        raise AcceptanceError("Sphinx local MCP must be enabled in the active config")
    port = mcp.get("port", 38700)
    endpoint = mcp.get("endpointPath", "/mcp")
    if not isinstance(port, int) or not (1 <= port <= 65535):
        raise AcceptanceError("mcp.port must be a valid TCP port")
    if not isinstance(endpoint, str) or not re.fullmatch(r"/[A-Za-z0-9._/-]*", endpoint) or ".." in endpoint:
        raise AcceptanceError("mcp.endpointPath is invalid")

    db_path = default_app_dir() / "inbox.db"
    if require_send:
        if slack.get("sendMessagesEnabled") is not True:
            raise AcceptanceError("For this test config, set slack.sendMessagesEnabled=true")
        if slack.get("threadRepliesEnabled") is not True:
            raise AcceptanceError("For this test config, set slack.threadRepliesEnabled=true")
        canonical = f"slack://{WORKSPACE_ID}/channel/{CHANNEL_ID}"
        exact_rule = f"^{re.escape(canonical)}$"
        outbound = config.get("outbound")
        if not isinstance(outbound, dict) or outbound.get("allowlistRegex") != [exact_rule]:
            raise AcceptanceError(
                "Refusing to send: outbound.allowlistRegex must contain only this exact Sphinx Lab channel rule: "
                + exact_rule
            )
        if outbound.get("slackNameAllowlist", []) != []:
            raise AcceptanceError("Refusing to send: slackNameAllowlist must be empty in the dedicated test config")
        selectors = slack.get("selectors") or {}
        required_selectors = (
            "sendComposerRootSelector", "sendComposerSelector", "sendComposerConversationIdAttribute",
            "sendComposerEditorSelector", "sendButtonSelector", "sendButtonLabelAttribute",
            "directMessagePeerRowSelector", "directMessagePeerMemberSelector",
            "directMessagePeerMemberIdAttribute",
        )
        missing = [key for key in required_selectors if not selectors.get(key)]
        if not selectors.get("sendButtonExactLabels"):
            missing.append("sendButtonExactLabels")
        if missing:
            raise AcceptanceError("Send selector profile is incomplete: " + ", ".join(missing))
    return operator_id, f"http://127.0.0.1:{port}{endpoint}", db_path


def parse_http_payload(raw: bytes, content_type: str) -> dict | None:
    if not raw:
        return None
    text = raw.decode("utf-8", errors="replace").strip()
    if "text/event-stream" in content_type or text.startswith("event:") or text.startswith("data:"):
        data_lines = [line[5:].strip() for line in text.splitlines() if line.startswith("data:")]
        if not data_lines:
            return None
        text = data_lines[-1]
    try:
        value = json.loads(text)
    except json.JSONDecodeError as exc:
        raise AcceptanceError(f"MCP returned a non-JSON response: {text[:300]}") from exc
    if not isinstance(value, dict):
        raise AcceptanceError("MCP response must be a JSON object")
    return value


class McpClient:
    def __init__(self, endpoint: str, timeout: float = 25.0):
        self.endpoint = endpoint
        self.timeout = timeout
        self.session_id: str | None = None
        self.protocol_version = "2025-03-26"
        self.next_id = 1

    def _post(self, payload: dict, *, notification: bool = False) -> dict | None:
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
        }
        if self.session_id:
            headers["Mcp-Session-Id"] = self.session_id
            headers["MCP-Protocol-Version"] = self.protocol_version
        request = Request(self.endpoint, data=json.dumps(payload).encode("utf-8"), headers=headers, method="POST")
        try:
            with urlopen(request, timeout=self.timeout) as response:
                raw = response.read()
                content_type = response.headers.get("Content-Type", "")
                return parse_http_payload(raw, content_type)
        except HTTPError as exc:
            details = exc.read().decode("utf-8", errors="replace")[:300]
            raise AcceptanceError(f"MCP HTTP {exc.code}: {details}") from exc
        except (URLError, TimeoutError, OSError) as exc:
            raise AcceptanceError(f"MCP transport failed: {exc}") from exc

    def initialize(self) -> None:
        payload = {
            "jsonrpc": "2.0", "id": self.next_id, "method": "initialize",
            "params": {
                "protocolVersion": self.protocol_version,
                "capabilities": {},
                "clientInfo": {"name": "sphinx-thread-reply-acceptance", "version": "1.0.0"},
            },
        }
        self.next_id += 1
        request = Request(
            self.endpoint,
            data=json.dumps(payload).encode("utf-8"),
            headers={"Content-Type": "application/json", "Accept": "application/json, text/event-stream"},
            method="POST",
        )
        try:
            with urlopen(request, timeout=self.timeout) as response:
                self.session_id = response.headers.get("Mcp-Session-Id")
                envelope = parse_http_payload(response.read(), response.headers.get("Content-Type", ""))
        except HTTPError as exc:
            details = exc.read().decode("utf-8", errors="replace")[:300]
            raise AcceptanceError(f"MCP initialize HTTP {exc.code}: {details}") from exc
        except (URLError, TimeoutError, OSError) as exc:
            raise AcceptanceError(f"Could not connect to Sphinx MCP at {self.endpoint}: {exc}") from exc
        if not self.session_id:
            raise AcceptanceError("Sphinx MCP did not return an MCP session ID")
        if not envelope or "error" in envelope:
            raise AcceptanceError(f"MCP initialize failed: {envelope}")
        negotiated = (envelope.get("result") or {}).get("protocolVersion")
        if isinstance(negotiated, str):
            self.protocol_version = negotiated
        self._post({"jsonrpc": "2.0", "method": "notifications/initialized"}, notification=True)

    def rpc(self, method: str, params: dict | None = None) -> dict:
        request_id = self.next_id
        self.next_id += 1
        envelope = {"jsonrpc": "2.0", "id": request_id, "method": method}
        if params is not None:
            envelope["params"] = params
        response = self._post(envelope)
        if not response:
            raise AcceptanceError(f"MCP returned no response for {method}")
        if "error" in response:
            raise AcceptanceError(f"MCP {method} failed: {response['error']}")
        if response.get("id") != request_id:
            raise AcceptanceError(f"MCP response ID mismatch for {method}")
        result = response.get("result")
        if not isinstance(result, dict):
            raise AcceptanceError(f"MCP {method} returned no result object")
        return result

    def list_tools(self) -> set[str]:
        result = self.rpc("tools/list")
        return {tool.get("name") for tool in result.get("tools", []) if isinstance(tool, dict)}

    def call_tool(self, name: str, arguments: dict) -> dict:
        result = self.rpc("tools/call", {"name": name, "arguments": arguments})
        if result.get("isError") is True:
            error_payload = result.get("structuredContent")
            if not isinstance(error_payload, dict):
                for item in result.get("content", []):
                    if not isinstance(item, dict) or item.get("type") != "text":
                        continue
                    try:
                        decoded = json.loads(item.get("text", ""))
                    except (TypeError, json.JSONDecodeError):
                        continue
                    if isinstance(decoded, dict):
                        error_payload = decoded
                        break
            error_code = error_payload.get("error") if isinstance(error_payload, dict) else None
            if isinstance(error_code, str) and re.fullmatch(r"[A-Z][A-Z0-9_]{2,63}", error_code):
                raise AcceptanceError(f"MCP tool {name} returned error: {error_code}")
            raise AcceptanceError(f"MCP tool {name} returned an error")
        structured = result.get("structuredContent")
        if isinstance(structured, dict):
            return structured
        for item in result.get("content", []):
            if isinstance(item, dict) and item.get("type") == "text":
                text = item.get("text", "")
                try:
                    decoded = json.loads(text)
                except json.JSONDecodeError:
                    raise AcceptanceError(f"MCP tool {name} returned: {text[:500]}")
                if isinstance(decoded, dict):
                    return decoded
        raise AcceptanceError(f"MCP tool {name} returned no structured JSON content")

    def close(self) -> None:
        if not self.session_id:
            return
        request = Request(
            self.endpoint,
            data=b"",
            headers={"Mcp-Session-Id": self.session_id, "MCP-Protocol-Version": self.protocol_version},
            method="DELETE",
        )
        try:
            with urlopen(request, timeout=3.0):
                pass
        except Exception:
            pass
        self.session_id = None


def threads_snapshot(client: McpClient) -> dict:
    return client.call_tool("sphinx_threads_view", {"providerId": "slack", "workspaceId": WORKSPACE_ID})


def target_entry(snapshot: dict) -> dict:
    entries = [
        entry for entry in snapshot.get("entries", [])
        if entry.get("conversationId") == CHANNEL_ID and entry.get("rootMessageTs") == ROOT_TIMESTAMP
    ]
    if len(entries) != 1:
        raise AcceptanceError(f"Expected exactly one visible target thread; found {len(entries)}")
    return entries[0]


def audit_record(database: Path, message_id: str) -> dict | None:
    uri = f"file:{quote(str(database.resolve()))}?mode=ro"
    with sqlite3.connect(uri, uri=True, timeout=5.0) as connection:
        connection.row_factory = sqlite3.Row
        row = connection.execute(
            """
            SELECT occurred_at, provider, workspace_id, destination_kind, destination_id,
                   operation_type, outcome, provider_message_id, thread_root_message_id,
                   matched_rule_index
            FROM outbound_audit_records
            WHERE provider = 'slack' AND workspace_id = ? AND destination_kind = 'CHANNEL'
              AND destination_id = ? AND provider_message_id = ?
              AND thread_root_message_id = ? AND outcome = 'SENT'
            ORDER BY occurred_at DESC, id DESC LIMIT 1
            """,
            (WORKSPACE_ID, CHANNEL_ID, message_id, ROOT_TIMESTAMP),
        ).fetchone()
        return dict(row) if row else None


def refuse_previous_send(output_dir: Path) -> None:
    """Prevent a second acceptance send after a verified or ambiguous first attempt."""
    lock_path = default_app_dir() / "thread-reply-acceptance" / "thread-reply-acceptance-one-shot.lock"
    if lock_path.exists():
        raise AcceptanceError(
            "The one-shot acceptance lock already exists for this exact thread; "
            "inspect Slack and the audit before any further action. No retry is supported."
        )
    if not output_dir.is_dir():
        return
    terminal_send_states = {
        "PASS", "SEND_UNVERIFIED_NO_RETRY", "SEND_UNCERTAIN",
        "AUDIT_RECORD_MISSING", "SEND_RESULT_MISMATCH",
    }
    for artifact in sorted(output_dir.glob("thread-reply-acceptance-*.json")):
        try:
            record = json.loads(artifact.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            continue
        target = record.get("target") or {}
        if (target.get("channelId") == CHANNEL_ID
                and target.get("rootMessageTimestamp") == ROOT_TIMESTAMP
                and (record.get("sendAttempted") is True or record.get("status") in terminal_send_states)):
            raise AcceptanceError(
                f"A prior send attempt for this exact thread is {record.get('status')} "
                f"({artifact.name}); inspect Slack and the audit before any further action. "
                "This runner deliberately does not support a force/retry option."
            )


def claim_one_shot_lock(output_dir: Path, request_id: str) -> Path:
    """Atomically reserve the only live-send attempt for this fixed target."""
    lock_directory = default_app_dir() / "thread-reply-acceptance"
    lock_directory.mkdir(parents=True, exist_ok=True)
    path = lock_directory / "thread-reply-acceptance-one-shot.lock"
    payload = {
        "workspaceId": WORKSPACE_ID,
        "channelId": CHANNEL_ID,
        "rootMessageTimestamp": ROOT_TIMESTAMP,
        "requestId": request_id,
        "claimedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
    }
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    except FileExistsError as exc:
        raise AcceptanceError(
            "The one-shot acceptance lock already exists for this exact thread; "
            "inspect Slack and the audit before any further action. No retry is supported."
        ) from exc
    with os.fdopen(fd, "w", encoding="utf-8") as handle:
        handle.write(json.dumps(payload, indent=2) + "\n")
        handle.flush()
        os.fsync(handle.fileno())
    return path


def write_evidence(output_dir: Path, evidence: dict) -> Path:
    output_dir.mkdir(parents=True, exist_ok=True)
    stamp = dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    path = output_dir / f"thread-reply-acceptance-{stamp}.json"
    encoded = json.dumps(evidence, indent=2, ensure_ascii=False).encode("utf-8") + b"\n"
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as handle:
        handle.write(encoded)
    return path


def confirm_exact_reply(body: str) -> str:
    """Require the operator to retype the exact one-shot target and generated body in a TTY."""
    if not sys.stdin.isatty():
        raise AcceptanceError(
            "Exact-body approval requires an interactive terminal; refusing non-interactive execution."
        )
    approval_phrase = f"SEND {WORKSPACE_ID}/{CHANNEL_ID}/{ROOT_TIMESTAMP} {body}"
    print("Review the exact Sphinx Lab reply shown above.", flush=True)
    print("To authorize this single send, type this exact line:", flush=True)
    print(f"Exact approval phrase: {approval_phrase}", flush=True)
    try:
        confirmation = input("Approval: ")
    except EOFError as exc:
        raise AcceptanceError(
            "No exact-body approval was received; refusing to send. No one-shot lock was claimed."
        ) from exc
    if confirmation != approval_phrase:
        raise AcceptanceError(
            "Exact-body approval did not match the displayed workspace, channel, root and body; refusing to send."
        )
    return dt.datetime.now(dt.timezone.utc).isoformat()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--execute", action="store_true", help="Send exactly one authorized synthetic reply after strict preflight")
    parser.add_argument("--config", type=Path, default=default_config_path(), help="Sphinx config (defaults to the active user config)")
    parser.add_argument("--audit-db", type=Path, default=default_app_dir() / "inbox.db", help="Sphinx SQLite audit database")
    parser.add_argument("--output-dir", type=Path, default=default_app_dir() / "thread-reply-acceptance")
    args = parser.parse_args()

    evidence = {
        "schemaVersion": 1,
        "startedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
        "workspaceId": WORKSPACE_ID,
        "target": {"channelId": CHANNEL_ID, "rootMessageTimestamp": ROOT_TIMESTAMP},
        "mode": "EXECUTE" if args.execute else "DRY_RUN",
        "status": "NOT_RUN",
    }
    client: McpClient | None = None
    send_attempted = False
    try:
        config = load_config(args.config.expanduser())
        operator_id, endpoint, _configured_db = validate_config(config, require_send=args.execute)
        evidence["operatorUserId"] = operator_id
        if args.execute and args.audit_db.expanduser().resolve() != _configured_db.resolve():
            # Custom audit locations are permitted, but the explicit path must already exist.
            if not args.audit_db.expanduser().is_file():
                raise AcceptanceError(f"Audit database not found: {args.audit_db}")
        audit_db = args.audit_db.expanduser()
        if args.execute:
            refuse_previous_send(args.output_dir.expanduser())
        if args.execute and not audit_db.is_file():
            raise AcceptanceError(f"Sphinx audit database not found: {audit_db}")
        client = McpClient(endpoint)
        client.initialize()
        available = client.list_tools()
        required_tools = {"sphinx_threads_view", "sphinx_send_message"}
        missing_tools = required_tools - available
        if missing_tools:
            raise AcceptanceError("Sphinx MCP is missing required tools: " + ", ".join(sorted(missing_tools)))

        before_snapshot = threads_snapshot(client)
        before_entry = target_entry(before_snapshot)
        before_latest = before_entry.get("latestReply")
        baseline_id = before_latest.get("messageId") if isinstance(before_latest, dict) else None
        if not isinstance(baseline_id, str) or not SLACK_TS_RE.fullmatch(baseline_id):
            raise AcceptanceError("Target thread has no valid latest-reply baseline; refusing to send")
        if isinstance(before_latest, dict) and str(before_latest.get("text", "")).startswith(MARKER_PREFIX):
            raise AcceptanceError("The target already ends with a Sphinx acceptance marker; refusing a duplicate run")
        evidence["before"] = {
            "capturedAt": before_snapshot.get("capturedAt"),
            "rootMessageTimestamp": ROOT_TIMESTAMP,
            "latestReplyMessageId": baseline_id,
            "latestReplySenderId": before_latest.get("senderId"),
        }
        if not args.execute:
            evidence["status"] = "DRY_RUN_READY"
            path = write_evidence(args.output_dir.expanduser(), evidence)
            print(f"DRY RUN READY — exact Sphinx Lab thread is visible; no message was sent.\nEvidence: {path}")
            return 0

        stamp = dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
        body = MARKER_PREFIX + stamp
        request_id = "sphinx-thread-acceptance-" + stamp
        evidence["requestId"] = request_id
        evidence["replyBody"] = body
        print("Sending one synthetic acceptance reply to:")
        print(f"  workspace: {WORKSPACE_ID}")
        print(f"  channel:   {CHANNEL_ID}")
        print(f"  root:      {ROOT_TIMESTAMP}")
        print(f"  body:      {body}")
        print("No navigation or send retry will be performed.", flush=True)

        # Require a fresh, exact one-shot authorization after showing the generated
        # destination and body, but before claiming the irreversible one-shot lock.
        evidence["operatorExactBodyConfirmation"] = {
            "confirmedAt": confirm_exact_reply(body),
            "workspaceId": WORKSPACE_ID,
            "channelId": CHANNEL_ID,
            "rootMessageTimestamp": ROOT_TIMESTAMP,
        }

        # Claim the fixed-target lock with O_EXCL before any provider request.
        # This also closes the race where two runner processes start together.
        one_shot_lock = claim_one_shot_lock(args.output_dir.expanduser(), request_id)
        send_attempted = True
        evidence["sendAttempted"] = True
        evidence["status"] = "SEND_IN_FLIGHT"
        # Persist a separate evidence record after claiming the atomic lock. If the
        # process is killed mid-request, the lock still prevents any second send.
        lock_path = write_evidence(args.output_dir.expanduser(), evidence)
        print(f"Atomic one-shot lock recorded: {one_shot_lock}")
        print(f"Send-attempt evidence recorded: {lock_path}")
        try:
            send_result = client.call_tool(
                "sphinx_send_message",
                {
                    "providerId": "slack",
                    "workspaceId": WORKSPACE_ID,
                    "destinationKind": "CHANNEL",
                    "destinationId": CHANNEL_ID,
                    "body": body,
                    "requestId": request_id,
                    "threadRootTimestamp": ROOT_TIMESTAMP,
                    "threadConversationKind": "PUBLIC_CHANNEL",
                },
            )
            evidence["sendResult"] = send_result
        except Exception as exc:
            # The request may have reached Slack even when the response was lost. Never retry it.
            evidence["sendResponseError"] = str(exc)
            send_result = None

        if send_result is not None and send_result.get("status") != "SENT":
            evidence["status"] = str(send_result.get("status") or "SEND_NOT_CONFIRMED")
            path = write_evidence(args.output_dir.expanduser(), evidence)
            print(f"NOT ACCEPTED — sender returned {evidence['status']}; no retry.\nEvidence: {path}")
            return 3

        returned_message_id = send_result.get("messageId") if isinstance(send_result, dict) else None
        after_entry = None
        verified_reply = None
        after_snapshot = None
        for attempt in range(8):
            try:
                after_snapshot = threads_snapshot(client)
                after_entry = target_entry(after_snapshot)
                latest = after_entry.get("latestReply")
                if isinstance(latest, dict):
                    candidate_id = latest.get("messageId")
                    exact_match = (
                        latest.get("text") == body
                        and latest.get("senderId") == operator_id
                        and isinstance(candidate_id, str)
                        and SLACK_TS_RE.fullmatch(candidate_id)
                        and candidate_id > baseline_id
                        and (returned_message_id is None or candidate_id == returned_message_id)
                    )
                    if exact_match:
                        verified_reply = latest
                        break
            except AcceptanceError:
                pass
            if attempt < 7:
                time.sleep(1.5)

        if verified_reply is None:
            evidence["status"] = "SEND_UNVERIFIED_NO_RETRY"
            # Never persist the complete global Threads snapshot here: it can include
            # text from unrelated conversations. Keep only the exact target metadata.
            failed_latest = after_entry.get("latestReply") if isinstance(after_entry, dict) else None
            evidence["afterVerification"] = {
                "capturedAt": after_snapshot.get("capturedAt") if isinstance(after_snapshot, dict) else None,
                "targetRootVisible": isinstance(after_entry, dict),
                "latestReplyMessageId": failed_latest.get("messageId") if isinstance(failed_latest, dict) else None,
                "latestReplySenderId": failed_latest.get("senderId") if isinstance(failed_latest, dict) else None,
                "latestReplyMatchesExpectedBody": (
                    isinstance(failed_latest, dict) and failed_latest.get("text") == body
                ),
                "latestReplyMatchesExpectedAuthor": (
                    isinstance(failed_latest, dict) and failed_latest.get("senderId") == operator_id
                ),
                "latestReplyNewerThanBaseline": (
                    isinstance(failed_latest, dict)
                    and isinstance(failed_latest.get("messageId"), str)
                    and SLACK_TS_RE.fullmatch(failed_latest["messageId"]) is not None
                    and failed_latest["messageId"] > baseline_id
                ),
                "returnedMessageIdAvailable": (
                    isinstance(returned_message_id, str) and bool(returned_message_id)
                ),
                "returnedMessageIdMatches": (
                    None
                    if not isinstance(returned_message_id, str) or not returned_message_id
                    else isinstance(failed_latest, dict) and failed_latest.get("messageId") == returned_message_id
                ),
            }
            path = write_evidence(args.output_dir.expanduser(), evidence)
            print(f"SEND OUTCOME UNVERIFIED — inspect Slack and the audit; do not resend.\nEvidence: {path}")
            return 4

        message_id = verified_reply["messageId"]
        evidence["after"] = {
            "capturedAt": after_snapshot.get("capturedAt") if after_snapshot else None,
            "rootMessageTimestamp": ROOT_TIMESTAMP,
            "replyMessageId": message_id,
            "senderId": verified_reply.get("senderId"),
            "exactBodyVisible": verified_reply.get("text") == body,
            "newerThanBaseline": message_id > baseline_id,
        }
        if returned_message_id is not None and returned_message_id != message_id:
            evidence["status"] = "SEND_RESULT_MISMATCH"
            path = write_evidence(args.output_dir.expanduser(), evidence)
            print(f"SEND RESULT MISMATCH — no retry. Evidence: {path}")
            return 5

        audit = audit_record(audit_db, message_id)
        evidence["audit"] = audit
        if not audit:
            evidence["status"] = "AUDIT_RECORD_MISSING"
            path = write_evidence(args.output_dir.expanduser(), evidence)
            print(f"REPLY VERIFIED BUT AUDIT RECORD MISSING — no retry. Evidence: {path}")
            return 6

        evidence["status"] = "PASS"
        evidence["completedAt"] = dt.datetime.now(dt.timezone.utc).isoformat()
        path = write_evidence(args.output_dir.expanduser(), evidence)
        print("PASS — exact reply is visible under the intended root and the durable audit record matches.")
        print(f"Reply message ID: {message_id}")
        print(f"Audit outcome: {audit.get('outcome')} / {audit.get('operation_type')}")
        print(f"Evidence: {path}")
        return 0
    except AcceptanceError as exc:
        evidence["status"] = "SEND_UNCERTAIN" if send_attempted else "PREFLIGHT_BLOCKED"
        evidence["sendAttempted"] = send_attempted
        evidence["error"] = str(exc)
        try:
            path = write_evidence(args.output_dir.expanduser(), evidence)
            print(f"BLOCKED — {exc}\nEvidence: {path}", file=sys.stderr)
        except Exception:
            print(f"BLOCKED — {exc}", file=sys.stderr)
        return 2
    except Exception as exc:
        evidence["status"] = "SEND_UNCERTAIN" if send_attempted else "FAILED"
        evidence["sendAttempted"] = send_attempted
        evidence["error"] = f"{type(exc).__name__}: {exc}"
        try:
            path = write_evidence(args.output_dir.expanduser(), evidence)
            print(f"FAILED — {evidence['error']}\nEvidence: {path}", file=sys.stderr)
        except Exception:
            print(f"FAILED — {evidence['error']}", file=sys.stderr)
        return 7
    finally:
        if client:
            client.close()


if __name__ == "__main__":
    raise SystemExit(main())
