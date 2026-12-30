#!/usr/bin/env python3
"""Fail when the documented Slack E2E matrix drifts from executable tests or runner scenarios."""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MATRIX = ROOT / "docs/mock-slack-test-matrix.md"
CATALOG = ROOT / "docs/slack-e2e-scenarios.md"
RUNBOOK = ROOT / "docs/live-slack-e2e-runbook.md"
ISSUE_392_COVERAGE = ROOT / "docs/slack-e2e-issue-392-coverage.md"
RUNNER = ROOT / "app/desktop/src/main/kotlin/dev/mariusz/sphinx/desktop/SlackLiveE2ERunner.kt"
SLACK_API = ROOT / "app/desktop/src/main/kotlin/dev/mariusz/sphinx/desktop/SlackApplicationApi.kt"
SLACK_SENDER = ROOT / "connectors/slack/src/main/kotlin/dev/mariusz/sphinx/connectors/slack/PlaywrightSlackMessageSource.kt"
MCP_ADAPTER = ROOT / "app/desktop/src/main/kotlin/dev/mariusz/sphinx/desktop/SlackMcpProviderModule.kt"
TEST_ROOTS = [ROOT / "core", ROOT / "connectors", ROOT / "app", ROOT / "infrastructure"]
TICK = chr(96)


def fail(message: str) -> None:
    print(f"FAIL: {message}", file=sys.stderr)
    raise SystemExit(1)


def scenario_matrix_rows(markdown: str) -> list[str]:
    marker = "## Scenario → executable test → invariant"
    start = markdown.find(marker)
    if start < 0:
        fail(f"Missing '{marker}' section in {MATRIX.relative_to(ROOT)}")
    tail = markdown[start + len(marker):]
    next_heading = re.search(r"^## ", tail, flags=re.MULTILINE)
    if next_heading:
        tail = tail[:next_heading.start()]
    return [
        line for line in tail.splitlines()
        if line.startswith("|") and not re.match(r"^\|\s*[-: ]+\|", line)
    ][1:]


def find_test_source(class_name: str) -> Path | None:
    matches: list[Path] = []
    for root in TEST_ROOTS:
        if root.exists():
            matches.extend(root.glob(f"**/src/test/**/{class_name}.kt"))
    return matches[0] if len(matches) == 1 else None


def check_offline_matrix(markdown: str) -> int:
    rows = scenario_matrix_rows(markdown)
    if not rows:
        fail("Offline scenario matrix contains no scenario rows.")
    checked = 0
    reference_pattern = re.compile(
        re.escape(TICK) + r"([A-Za-z0-9_]+Test)\.([^" + re.escape(TICK) + r"]+)" + re.escape(TICK)
    )
    for row_number, row in enumerate(rows, start=1):
        references = reference_pattern.findall(row)
        if not references:
            fail(f"Offline matrix scenario row {row_number} has no explicit ClassTest.method reference.")

        for class_name, method_text in references:
            source = find_test_source(class_name)
            if source is None:
                fail(f"Referenced test class {class_name} is missing or ambiguous (matrix row {row_number}).")
            contents = source.read_text(encoding="utf-8")
            method_text = method_text.strip()
            if method_text not in contents:
                fail(
                    f"Referenced test method '{class_name}.{method_text}' no longer exists "
                    f"(matrix row {row_number}, file {source.relative_to(ROOT)})."
                )
            checked += 1
    print(f"PASS: {len(rows)} offline scenario rows map to {checked} existing test references.")
    return checked


def check_live_catalog(catalog: str, runbook: str, runner: str, sender: str) -> int:
    live_rows = [line for line in catalog.splitlines() if line.startswith("| LIVE-")]
    if not live_rows:
        fail("Live scenario catalog contains no LIVE-* rows.")

    support_block = re.search(
        r"private val supportedScenarios = setOf\((.*?)\n    \)",
        runner,
        flags=re.DOTALL,
    )
    if not support_block:
        fail("Could not find supportedScenarios in the live runner.")
    supported = set(re.findall(r'"([a-z][a-z-]+)"', support_block.group(1)))

    checked = 0
    for line in live_rows:
        cells = [cell.strip() for cell in line.strip("|").split("|")]
        if len(cells) < 4:
            fail(f"Malformed live catalog row: {line}")
        scenario_id, _title, runner_cell, _requirements = cells[:4]
        runner_scenarios = re.findall(re.escape(TICK) + r"([a-z][a-z-]+)" + re.escape(TICK), runner_cell)
        if len(runner_scenarios) != 1:
            fail(f"{scenario_id} must map to exactly one runner scenario.")
        scenario = runner_scenarios[0]
        if scenario not in supported:
            fail(f"{scenario_id} maps to '{scenario}', which is not supported by SlackLiveE2ERunner.")
        checked += 1

    sequence_start = runner.find('"send-and-thread-reply" -> {')
    if sequence_start < 0:
        fail("The send-and-thread-reply scenario is missing from SlackLiveE2ERunner.")
    sequence_end = runner.find('"thread-reply" -> {', sequence_start)
    if sequence_end < 0:
        fail("Could not isolate the send-and-thread-reply scenario implementation.")
    sequence = runner[sequence_start:sequence_end]
    if sequence.count("api.sendMessage(") != 2:
        fail("send-and-thread-reply must contain exactly two one-shot application sends.")
    for required in (
        'options.boolean("authorize-thread-reply")',
        "api.supportsThreadSend()",
        "buildSlackLiveE2EThreadReplyCommand(",
        "sentReply.thread?.rootMessage == rootReference",
    ):
        if required not in sequence:
            fail(f"send-and-thread-reply is missing required safety/verification logic: {required}")

    # The resolver's historical snapshot is not trusted to supply a Group DM member list.
    # The live sender must require the captured participant selectors and read the complete
    # participant set from the exact active conversation before it can send a thread reply.
    thread_sender_start = sender.find("private suspend fun sendThreadReplyFromActiveConversation(")
    thread_sender_end = sender.find("\n    private fun resolveThreadSendTarget(", thread_sender_start)
    if thread_sender_start < 0 or thread_sender_end < 0:
        fail("Could not isolate the live Playwright thread-reply sender for its Group DM safety check.")
    thread_sender = sender[thread_sender_start:thread_sender_end]
    for required in (
        "supportsGroupDirectMessageParticipantEvidence",
        "destination is MessagingDestination.GroupDirectMessage",
    ):
        if required not in thread_sender:
            fail(f"Live thread sender is missing Group DM safety evidence: {required}")
    if "readGroupDirectMessageParticipantIds(page, conversationId) ?: return null" not in sender:
        fail("Live sender no longer fails closed when exact Group DM participant IDs are unavailable.")

    required_mcp_tools = {
        "sphinx_search_users": "resolve-user",
        "sphinx_resolve_destination": "resolve",
        "sphinx_recent_messages": "recent",
        "sphinx_conversation_history": "history",
        "sphinx_message_by_permalink": "message-permalink",
        "sphinx_thread_by_permalink": "thread-permalink",
        "sphinx_threads_view": "threads-view",
        "sphinx_unread_conversations": "read-state",
        "sphinx_navigate_threads_view": "navigate-threads",
        "sphinx_send_message": "send",
        "sphinx_modify_emoji_reaction": "reaction",
    }
    for tool, scenario in required_mcp_tools.items():
        if tool not in runbook:
            fail(f"Live runbook no longer documents {tool}.")
        if scenario not in supported:
            fail(f"Live runner does not cover the runbook operation {tool} ({scenario}).")

    print(f"PASS: {len(live_rows)} live scenario rows map to supported runner scenarios.")
    print(f"PASS: all {len(required_mcp_tools)} documented MCP operation families have a local runner path.")
    return checked


def check_issue_392_scenario_ids(coverage: str) -> int:
    # Stable checklist IDs and counts from GitHub issue #392 (2026-12-29).
    expected_counts = {"A": 19, "B": 15, "C": 19, "D": 14, "E": 11, "G": 11, "K": 6}
    rows = [
        line for line in coverage.splitlines()
        if re.match(r"^\|\s*[ABCDEGK]\d{2}\s*\|", line)
    ]
    parsed: list[tuple[str, str, str]] = []
    for line in rows:
        cells = [cell.strip() for cell in line.strip("|").split("|")]
        if len(cells) < 4:
            fail(f"Malformed issue #392 coverage row: {line}")
        parsed.append((cells[0], cells[2], cells[3]))

    ids = [row[0] for row in parsed]
    if len(ids) != len(set(ids)):
        fail("Issue #392 coverage contains duplicate checkbox IDs.")

    expected_ids = {
        f"{section}{index:02d}"
        for section, count in expected_counts.items()
        for index in range(1, count + 1)
    }
    missing = sorted(expected_ids - set(ids))
    extra = sorted(set(ids) - expected_ids)
    if missing:
        fail("Issue #392 checkboxes missing from coverage: " + ", ".join(missing))
    if extra:
        fail("Unexpected issue #392 checkbox IDs: " + ", ".join(extra))
    if len(rows) != sum(expected_counts.values()):
        fail("Issue #392 coverage row count does not match the source checklist.")

    reference_pattern = re.compile(
        re.escape(TICK) + r"([A-Za-z0-9_]+Test)\.([^" + re.escape(TICK) + r"]+)" + re.escape(TICK)
    )
    checked_refs = 0
    for scenario_id, disposition, evidence in parsed:
        references = reference_pattern.findall(evidence)
        if disposition.startswith("TEST EXISTS") and not references:
            fail(f"{scenario_id} claims an existing test but has no ClassTest.method reference.")
        if disposition.startswith("NOT RUN") and references:
            fail(f"{scenario_id} is marked NOT RUN but lists test evidence as though executed.")
        for class_name, method_text in references:
            source = find_test_source(class_name)
            if source is None:
                fail(f"{scenario_id} references missing or ambiguous test class {class_name}.")
            if method_text.strip() not in source.read_text(encoding="utf-8"):
                fail(f"{scenario_id} references missing test method {class_name}.{method_text.strip()}.")
            checked_refs += 1

    print(
        f"PASS: all {len(ids)} issue #392 checkboxes have a disposition "
        f"({checked_refs} executable test references; expected sections A/B/C/D/E/G/K)."
    )
    return len(ids)


def check_shared_application_boundary(runner: str, facade: str, mcp_adapter: str) -> None:
    # Live E2E and MCP must go through the same in-process facade; only composition
    # code at the top of the MCP adapter/runtime may receive the concrete connector.
    forbidden_runner_symbols = ("SlackMessagingConnector", "slackConnector")
    for symbol in forbidden_runner_symbols:
        if symbol in runner:
            fail(f"Live runner bypasses SlackApplicationApi through {symbol}.")

    helper_start = mcp_adapter.find("private suspend fun callUnreadConversations(")
    if helper_start < 0:
        fail("Could not locate MCP operation handlers for the application-boundary audit.")
    if "SlackMessagingConnector" in mcp_adapter[helper_start:]:
        fail("MCP operation handlers depend directly on SlackMessagingConnector instead of SlackApplicationApi.")

    required_facade_methods = {
        "getRecentMessages",
        "getConversationHistory",
        "resolveDestination",
        "sendMessage",
        "modifyReaction",
        "readMessageByPermalink",
        "readThreadByPermalink",
        "readConversationReadStatesNow",
        "inspectGlobalThreadsViewNow",
        "navigateGlobalThreadsViewNow",
        "searchUserDirectory",
        "outboundDecision",
        "canPrepareManualApproval",
        "supportsThreadSend",
    }
    missing = sorted(method for method in required_facade_methods if not re.search(rf"\b{method}\s*\(", facade))
    if missing:
        fail("SlackApplicationApi is missing facade operations: " + ", ".join(missing))
    print("PASS: MCP handlers and live E2E use the shared SlackApplicationApi; connector remains behind the facade.")


def main() -> None:
    for path in (MATRIX, CATALOG, RUNBOOK, ISSUE_392_COVERAGE, RUNNER, SLACK_API, SLACK_SENDER, MCP_ADAPTER):
        if not path.is_file():
            fail(f"Required E2E coverage file is missing: {path.relative_to(ROOT)}")

    offline_count = check_offline_matrix(MATRIX.read_text(encoding="utf-8"))
    catalog = CATALOG.read_text(encoding="utf-8")
    runbook = RUNBOOK.read_text(encoding="utf-8")
    runner = RUNNER.read_text(encoding="utf-8")
    facade = SLACK_API.read_text(encoding="utf-8")
    sender = SLACK_SENDER.read_text(encoding="utf-8")
    mcp_adapter = MCP_ADAPTER.read_text(encoding="utf-8")
    live_count = check_live_catalog(catalog, runbook, runner, sender)
    issue_count = check_issue_392_scenario_ids(ISSUE_392_COVERAGE.read_text(encoding="utf-8"))
    check_shared_application_boundary(runner, facade, mcp_adapter)
    print(
        f"PASS: E2E coverage audit complete "
        f"(offline references={offline_count}, live scenarios={live_count}, issue #392 IDs={issue_count})."
    )


if __name__ == "__main__":
    main()
