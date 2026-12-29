# Slack E2E scenario catalog

This is the single scenario index for local Slack E2E validation. The offline implementation
is the deterministic Playwright/fixture coverage in [mock-slack-test-matrix.md](mock-slack-test-matrix.md).
The live implementation is the local application-API runner: MCP and the runner both call the
same `SlackApplicationApi`. Its provider-neutral messaging methods delegate to the core application
ports; Slack-specific browser capabilities (people directory, permalinks, read-state and global
Threads) remain behind the same facade. The runner does not start MCP, the watcher, Manul or an LLM.

## Offline coverage

Each row below links to the executable tests already mapped in the offline matrix. The coverage
checker verifies that every explicit `ClassTest.method` reference in that matrix still exists.

| ID | Scenario group | Offline coverage |
| --- | --- | --- |
| OFF-01 | Channel, 1:1 DM and Group DM discovery/parsing | Mock matrix: channel/DM/group-DM parsing |
| OFF-02 | Message body, author, timestamps, mentions, attachments and @here | Mock matrix: mentions and @here classification |
| OFF-03 | Root/reply identity, latest reply, duplicate root rendering | Mock matrix: root, replies and latest visible reply |
| OFF-04 | Burst, duplicate delivery, retry, cursor and restart | Mock matrix: burst/cursor/restart |
| OFF-05 | Older/newer history, pagination, empty page and exhaustion | Mock matrix: history paging |
| OFF-06 | READ, UNREAD, UNKNOWN and wrong-workspace route guards | Mock matrix: read-state and workspace/route guards |
| OFF-07 | Guarded standard and Group DM sends | Mock matrix: guarded Group DM manual sending |
| OFF-08 | Emoji reaction and message/thread UI mutation behavior | Mock matrix: edit/delete/reaction/reply UI |
| OFF-09 | Missing selectors, ambiguous IDs, partial scans and navigation timeouts | Mock matrix: selector and partial-scan safety |
| OFF-10 | Browser reconnect and profile/cursor continuity | Mock matrix: browser close/reconnect |
| OFF-11 | Refreshed/cached reads isolated from watcher intake and Manul/Todo | Mock matrix: observation versus watcher intake |
| OFF-12 | Inbox persistence, JSONL diagnostics and identifier privacy | Mock matrix: persistence, diagnostics and privacy |
| OFF-13 | Global Threads passive read, navigation and failure correlation | Mock matrix: global Threads |

## Live scenarios

Run one or more scenarios with `-PslackLiveE2EScenario=<comma-separated IDs>`.
The runner writes JUnit XML and reports each result as PASS, FAIL or BLOCKED.

| ID | Use case | Runner scenario | Required inputs / assertions |
| --- | --- | --- | --- |
| LIVE-01 | Search users by display name, exact User ID, real name or username | `resolve-user` | `--user-query`; default expects one candidate. Use `-PslackLiveE2EExpectCount=0` for no-result checks or another count for ambiguous results. Add `-PslackLiveE2EExpectedUserId=<exact-U-id>` when the expected canonical ID is known. Re-run with case variants to check case-insensitive matching. |
| LIVE-02 | Resolve users, channels and Group DMs without confusing their identity kinds | `resolve` | `--destination-kind`, `--query`; optional exact candidate-count assertion. |
| LIVE-03 | Read recent messages and bounded thread context | `recent` | Uses the configured workspace/operator and a fresh Playwright read. Refresh may navigate among conversations under the positive READ and leave-unseen gates; Slack's preference is best-effort. |
| LIVE-04 | Read a selected conversation history page | `history` | `--conversation-id`, `--conversation-kind`; refresh targets the selected conversation under the READ/navigation policy; pagination remains provider-cursor based. |
| LIVE-05 | Resolve an exact workspace-scoped message permalink | `message-permalink` | `--permalink`; refresh is subject to the existing READ/navigation policy and may navigate. |
| LIVE-06 | Resolve a root or reply permalink from the observed cache | `thread-permalink` | `--permalink`; cache-only, no navigation. |
| LIVE-07 | Read the currently visible global Threads view | `threads-view` | Passive only; it does not navigate or open a thread. |
| LIVE-08 | Read explicit sidebar READ/UNREAD/UNKNOWN evidence | `read-state` | Passive only; unsupported evidence is reported BLOCKED, never inferred. |
| LIVE-09 | Navigate to the global Threads view | `navigate-threads` | Requires `-PslackLiveE2EAuthorizeNavigation=true`; this can affect read state and remains behind the connector's safety gate. |
| LIVE-10 | Resolve a user by display name and send to a DM that may not be open | `send-user` | Requires `-PslackLiveE2EAuthorizeSend=true`, `--user-query`, exact `--message` and `--request-id`. Exactly one USER candidate is required. Add `-PslackLiveE2EExpectedUserId=<exact-U-id>` to bind the test to a specific person. The Playwright sender must open and verify the DM using captured selectors; canonical allowlist, audit and READ checks still apply. |
| LIVE-11 | Send to an exact USER, CHANNEL or GROUP_DIRECT_MESSAGE destination | `send` | Requires `-PslackLiveE2EAuthorizeSend=true`, destination kind/ID, exact message and request ID. |
| LIVE-12 | Reply to an exact channel thread root | `thread-reply` | Requires `-PslackLiveE2EAuthorizeSend=true`, conversation ID/kind, root timestamp, exact message and request ID. Existing thread-reply capability and composer gates still apply. |
| LIVE-13 | Add or remove an emoji reaction on an exact message | `reaction` | Requires `-PslackLiveE2EAuthorizeReaction=true`, exact conversation/message, emoji, action and request ID. Positive READ, selectors, allowlist and audit remain mandatory. |

The default `all` live suite always runs recent-message, passive Threads-view and read-state checks.
It additionally runs user search, destination resolution, selected conversation history and
permalink checks only when their required target properties are supplied. It never sends or reacts.
Refresh-capable reads may navigate to conversations only under the connector's positive READ and
leave-unseen policy; Slack's own preference is best-effort, so read-state changes remain a possible
side effect. Explicit global Threads navigation and all mutations remain opt-in individually.
Mutating scenarios are never retried after an ambiguous provider outcome.

## Commands

Full deterministic offline regression:

```bash
bash scripts/test-slack-e2e.sh offline
```

Quick live read-only check, bypassing MCP and every LLM/agent:

```bash
bash scripts/test-slack-e2e.sh live \
  -PslackLiveE2EConfig="$HOME/.config/sphinx/sphinx.json" \
  -PslackLiveE2EWorkspaceId=T0CJ373PAR1 \
  -PslackLiveE2EScenario=resolve-user,recent,threads-view \
  -PslackLiveE2EUserQuery=MarcuTester
```

One explicitly authorized send to a user whose DM is not open:

```bash
bash scripts/test-slack-e2e.sh live \
  -PslackLiveE2EConfig="$HOME/.config/sphinx/sphinx.json" \
  -PslackLiveE2EWorkspaceId=T0CJ373PAR1 \
  -PslackLiveE2EScenario=send-user \
  -PslackLiveE2EAuthorizeSend=true \
  -PslackLiveE2EUserQuery=MarcuTester \
  -PslackLiveE2EMessage="SPHINX-LIVE-E2E-<unique-run-marker>" \
  -PslackLiveE2ERequestId="<unique-request-id>"
```

The live runner uses the configured authenticated Sphinx Chromium profile. Stop the normal Sphinx
Desktop/watcher first so no other process owns that profile. Do not copy or reset the profile.
The runner creates isolated temporary SQLite/log state, does not call `SphinxDesktopRuntime.start()`,
does not start MCP or the watcher, and does not construct the Manul intake adapter. It closes the
Playwright source after the selected scenarios complete.

A mutation flag is an explicit one-shot test invocation, not standing authorization. The configured
outbound allowlist, exact identity checks, positive READ requirements, durable audit and provider
post-action verification remain in force. An allowlist denial or missing safety capability is
reported BLOCKED. The runner never retries sends or reactions.

## Coverage audit

```bash
python3 scripts/check-slack-e2e-coverage.py
```

The audit fails when a named test referenced by the offline matrix is removed/renamed, a matrix
scenario row has no executable test reference, or a live scenario in this catalog is not exposed
by the runner.
