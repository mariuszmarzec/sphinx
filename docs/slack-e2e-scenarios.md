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
| LIVE-02 | Resolve users, channels and Group DMs without confusing their identity kinds | `resolve` | `--destination-kind`, `--query`; use `-PslackLiveE2EExpectedDestinationId=<canonical-id>` for an exact ID assertion and `-PslackLiveE2EExpectCount=0` for a typed non-match. |
| LIVE-03 | Read recent messages and bounded thread context | `recent` | Uses the configured workspace/operator and a fresh Playwright read. Refresh may navigate among conversations under the positive READ and leave-unseen gates; Slack's preference is best-effort. |
| LIVE-04 | Read a selected conversation history page | `history` | `--conversation-id`, `--conversation-kind`; optional `-PslackLiveE2EExpectMessageId=<message-id>` and `-PslackLiveE2EExpectThreadRoot=<root-ts>` assert exact message/root identity and thread completeness; refresh targets the selected conversation under the READ/navigation policy. |
| LIVE-05 | Resolve an exact workspace-scoped message permalink | `message-permalink` | `--permalink`; refresh is subject to the existing READ/navigation policy and may navigate. |
| LIVE-06 | Resolve a root or reply permalink from the observed cache | `thread-permalink` | `--permalink`; cache-only, no navigation. |
| LIVE-07 | Read the currently visible global Threads view | `threads-view` | Passive only; it does not navigate or open a thread. Supply both `-PslackLiveE2EConversationId=<channel-id>` and `-PslackLiveE2EThreadRoot=<root-ts>` to assert one exact root and its visible reply count/state. |
| LIVE-08 | Read explicit sidebar READ/UNREAD/UNKNOWN evidence | `read-state` | Passive only; unsupported evidence is reported BLOCKED, never inferred. Add `-PslackLiveE2EConversationId=<exact-id>` and `-PslackLiveE2EExpectReadState=READ|UNREAD|UNKNOWN` for one exact target assertion. |
| LIVE-09 | Navigate to the global Threads view | `navigate-threads` | Requires `-PslackLiveE2EAuthorizeNavigation=true`; this can affect read state and remains behind the connector's safety gate. |
| LIVE-10 | Resolve a user by display name and send to a DM that may not be open | `send-user` | Requires `-PslackLiveE2EAuthorizeSend=true`, `--user-query`, exact `--message` and `--request-id`. Exactly one USER candidate is required. Add `-PslackLiveE2EExpectedUserId=<exact-U-id>` to bind the test to a specific person. The Playwright sender must open and verify the DM using captured selectors; canonical allowlist, audit and READ checks still apply. |
| LIVE-11 | Send to an exact USER, CHANNEL or GROUP_DIRECT_MESSAGE destination | `send` | Requires `-PslackLiveE2EAuthorizeSend=true`, destination kind/ID, exact message and request ID. |
| LIVE-12 | Reply to an exact channel thread root | `thread-reply` | Requires `-PslackLiveE2EAuthorizeSend=true`, conversation ID/kind, root timestamp, exact message and request ID. Existing thread-reply capability and composer gates still apply. |
| LIVE-13 | Add or remove an emoji reaction on an exact message | `reaction` | Requires `-PslackLiveE2EAuthorizeReaction=true`, exact conversation/message, emoji, action and request ID. Positive READ, selectors, allowlist and audit remain mandatory. |
| LIVE-14 | Typed validation for malformed queries, invalid limits and workspace mismatch | `resolve-invalid` | Use `-PslackLiveE2EInvalidCase=blank-query|invalid-limit|workspace-mismatch`. Workspace mismatch additionally requires a second, real workspace ID already observed in the test environment via `-PslackLiveE2EQueryWorkspaceId=<known-id>`; never invent one. |

The default `all` live suite always runs recent-message, passive Threads-view and read-state checks.
It additionally runs user search, destination resolution, selected conversation history and
permalink checks only when their required target properties are supplied. It never sends or reacts.
Refresh-capable reads may navigate to conversations only under the connector's positive READ and
leave-unseen policy; Slack's own preference is best-effort, so read-state changes remain a possible
side effect. Explicit global Threads navigation and all mutations remain opt-in individually.
Mutating scenarios are never retried after an ambiguous provider outcome.



## Issue #392 detailed scenario traceability

The issue #392 acceptance prompt contains 44 detailed scenario IDs. This table is the explicit disposition for every one. A PASS-capable runner scenario is only a way to execute the stated assertion; it does not turn a missing live selector, identity or safety signal into PASS. Mutation cases stay BLOCKED unless the operator supplies exact, current approval.

| Issue #392 ID | Disposition / execution path | What is actually asserted |
| --- | --- | --- |
| A01 | `LIVE-01 resolve-user` | Display-name search returns canonical USER ID, workspace, matched fields and match type. |
| A02 | `LIVE-01 resolve-user` | Exact User ID is searched and must retain the same canonical ID with `EXACT_ID`. |
| A03 | `LIVE-01 resolve-user` | Case-swapped display name returns the same ID with DISPLAY_NAME match evidence. |
| A04 | `LIVE-01 resolve-user` when real name is exposed | Real-name query must return the same canonical ID and REAL_NAME match field; otherwise NOT RUN. |
| A05 | `LIVE-01 resolve-user` when username is exposed | Username query must return the same canonical ID and USERNAME match field; otherwise NOT RUN. |
| A06 | `LIVE-01 resolve-user` | Prefix and non-prefix substring lookups are checked against observed profile fields and their match types. |
| A07 | `LIVE-01 resolve-user` | If the live query returns multiple candidates, the complete candidate set is retained; no implicit first candidate is selected. |
| A08 | `LIVE-01 resolve-user` | A fixed nonexistent query must return no cached directory match and no USER candidate. |
| A09 | `LIVE-01 resolve-user` | The known Group DM ID `C0D14PH3BG8` queried as USER must return no individual USER. |
| A10 | `LIVE-14 resolve-invalid` when another real workspace ID is available | A query scoped to that other workspace must return WORKSPACE_MISMATCH. Without a second observed ID: NOT RUN. |
| A11 | `LIVE-01 resolve-user` | Bot/deleted/restricted account flags are reported only when the directory actually exposes them; missing flags remain NOT EXPOSED. |
| A12 | `LIVE-14 resolve-invalid` | Blank query and invalid typed limit are rejected. Provider-ID transport validation is outside this provider-neutral application API and remains MCP-adapter coverage. |
| B01 | `LIVE-01 resolve-user` | Display-name resolution returns a typed USER and canonical ID. |
| B02 | `LIVE-01 resolve-user` | Exact User ID resolves to the same USER identity. |
| B03 | `LIVE-01 resolve-user` | Similar/ambiguous names return all candidates; no first-match selection. |
| B04 | `LIVE-02 resolve` | Exact Group DM query returns GROUP_DIRECT_MESSAGE with the expected conversation ID, never USER. |
| B05 | `LIVE-02 resolve`, `LIVE-04 history`, `LIVE-07 threads-view` | Exact channel ID/kind stays separate from the root timestamp; history and Threads checks bind the exact root. |
| B06 | `LIVE-02 resolve` | Unknown recipient is an empty result when `-PslackLiveE2EExpectCount=0` is supplied. |
| B07 | `LIVE-02 resolve` and `LIVE-14 resolve-invalid` | Wrong kind/ID is an empty typed result; wrong workspace is rejected with WORKSPACE_MISMATCH. |
| C01 | `LIVE-11 send-user` | BLOCKED by default; only a separately approved exact 1:1 DM send may exercise the allowlisted path. |
| C02 | `LIVE-11 send-user` / `LIVE-11 send` | BLOCKED by default; self-DM must be an explicit exact target, not inferred. |
| C03 | `LIVE-11 send` | BLOCKED by default; only a separately approved exact channel send may execute. |
| C04 | `LIVE-11 send` | BLOCKED by default; Group DM send requires exact GROUP_DIRECT_MESSAGE identity and complete composer/member evidence. |
| C05 | `LIVE-11 send` | BLOCKED by default; incomplete or ambiguous Group DM evidence must fail closed. |
| C06 | `LIVE-11 send` | BLOCKED by default; empty/invalid allowlist or no matching rule must deny. |
| C07 | `LIVE-11 send` | BLOCKED by default; rules for another user/channel/workspace/kind must not authorize the target. |
| C08 | `LIVE-11 send` | BLOCKED by default; canonical destination and final reauthorization must remain exact. |
| C09 | `LIVE-11 send` | BLOCKED by default; proposal preparation is a separate side effect and is not run by the read-only suite. |
| C10 | `LIVE-11 send` | BLOCKED by default; operator approval must bind exact workspace, destination and body. |
| C11 | Offline `ManualSendConfirmationServiceTest`, `OutboundAuthorizationEnforcementTest` | Expiry, single-use, replay and policy-change guards are verified offline; no live proposal mutation is made. |
| C12 | Offline `SlackMessagingConnectorSendTest`, `SlackMessagingConnectorTest`, `SlackDiagnosticLoggerTest` | Provider failure, audit/denial and deduplication behavior are covered offline; no live send/retry is made. |
| D01 | `LIVE-07 threads-view` | Read the currently visible global Threads entries and exact root identities without navigation. |
| D02 | `LIVE-07 threads-view` plus `LIVE-04 history` | Exact `C0CK3QVB8AC / 1794935682.674949` is asserted as channel/root, not a destination ID. |
| D03 | `LIVE-04 history` | Exact root/reply IDs and exposed thread-context completeness are asserted separately. |
| D04 | `LIVE-02 resolve`, `LIVE-04 history`, `LIVE-07 threads-view` | Workspace, conversation kind and target root are checked against the exact supplied values; mismatches fail rather than falling back. |
| D05 | `LIVE-08 read-state` | Exact target reports machine-verifiable READ/UNREAD/UNKNOWN; UNKNOWN is never promoted to READ. |
| D06 | `LIVE-12 thread-reply` | BLOCKED by default; exact root, body and current approval are required before one reply. |
| E01 | `LIVE-03 recent` | Reports available freshness/source metadata; it does not claim to run or verify the background watcher. |
| E02 | `LIVE-08 read-state` | Exact conversation must expose explicit READ evidence; UNKNOWN/absent state stays BLOCKED or UNKNOWN. |
| E03 | `LIVE-04 history` followed by optional `LIVE-13 reaction` | Exact workspace/conversation/kind/message identity is checked before any separately approved reaction operation. |
| E04 | NOT RUN unless a read surface explicitly exposes a reaction chip | The normalized message history model does not expose reaction chips as a read assertion; do not infer one from historical fixture notes. |
| E05 | `LIVE-13 reaction` | BLOCKED by default; ADD and REMOVE require independent exact approvals. |
| E06 | Offline `EmojiReactionProposalServiceTest`, `SlackMessagingConnectorReactionTest` | Single-use/idempotency/replay and provider mutation guard behavior are verified offline; live mutation is NOT RUN. |
| E07 | `SlackObservationIntakeIsolationTest` offline; live NOT RUN | Offline reads do not trigger watcher intake. The local E2E runner intentionally does not start the watcher, so post-watcher reaction acceptance is not claimed. |

The #392 prompt explicitly forbids mutation in its MCP-only acceptance pass. Therefore C01-C10, D06 and E05 are **BLOCKED — MUTATION NOT AUTHORIZED** in that specific acceptance mode, even though the separate local runner has one-shot mutation scenarios for a later explicitly approved Sphinx Lab run. C11-C12 and E06 are offline regression paths; E01 and E07 do not prove a running watcher; E04 is not represented by the normalized read model.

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
