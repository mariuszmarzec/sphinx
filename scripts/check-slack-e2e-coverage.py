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
ISSUE_392 = ROOT / "docs/prompts/issue-392-sphinx-mcp-only-e2e.md"
RUNNER = ROOT / "app/desktop/src/main/kotlin/dev/mariusz/sphinx/desktop/SlackLiveE2ERunner.kt"
SLACK_API = ROOT / "app/desktop/src/main/kotlin/dev/mariusz/sphinx/desktop/SlackApplicationApi.kt"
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


def check_live_catalog(catalog: str, runbook: str, runner: str) -> int:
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


def check_issue_392_scenario_ids(issue_prompt: str, catalog: str) -> int:
    issue_ids = set(re.findall(r"\\b[ABCDE]\\d{2}\\b", issue_prompt))
    catalog_rows = [
        line for line in catalog.splitlines()
        if re.match(r"^\\|\\s*[ABCDE]\\d{2}\\s*\\|", line)
    ]
    catalog_ids = {
        re.match(r"^\\|\\s*([ABCDE]\\d{2})\\s*\\|", line).group(1)
        for line in catalog_rows
    }
    missing = sorted(issue_ids - catalog_ids)
    extra = sorted(catalog_ids - issue_ids)
    if missing:
        fail("Issue #392 scenarios missing from the catalog: " + ", ".join(missing))
    if extra:
        fail("Catalog contains IDs not present in issue #392: " + ", ".join(extra))
    if len(catalog_rows) != len(issue_ids):
        fail("Issue #392 catalog contains duplicate or malformed scenario ID rows.")
    print(f"PASS: all {len(issue_ids)} issue #392 scenario IDs have an explicit disposition.")
    return len(issue_ids)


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
    }
    missing = sorted(method for method in required_facade_methods if not re.search(rf"\b{method}\s*\(", facade))
    if missing:
        fail("SlackApplicationApi is missing facade operations: " + ", ".join(missing))
    print("PASS: MCP handlers and live E2E use the shared SlackApplicationApi; connector remains behind the facade.")


def main() -> None:
    for path in (MATRIX, CATALOG, RUNBOOK, ISSUE_392, RUNNER, SLACK_API, MCP_ADAPTER):
        if not path.is_file():
            fail(f"Required E2E coverage file is missing: {path.relative_to(ROOT)}")

    offline_count = check_offline_matrix(MATRIX.read_text(encoding="utf-8"))
    catalog = CATALOG.read_text(encoding="utf-8")
    runbook = RUNBOOK.read_text(encoding="utf-8")
    runner = RUNNER.read_text(encoding="utf-8")
    facade = SLACK_API.read_text(encoding="utf-8")
    mcp_adapter = MCP_ADAPTER.read_text(encoding="utf-8")
    live_count = check_live_catalog(catalog, runbook, runner)
    issue_count = check_issue_392_scenario_ids(ISSUE_392.read_text(encoding="utf-8"), catalog)
    check_shared_application_boundary(runner, facade, mcp_adapter)
    print(
        f"PASS: E2E coverage audit complete "
        f"(offline references={offline_count}, live scenarios={live_count}, issue #392 IDs={issue_count})."
    )


if __name__ == "__main__":
    main()
