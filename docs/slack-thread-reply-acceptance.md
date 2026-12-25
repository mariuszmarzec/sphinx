# One-shot Slack thread-reply acceptance

This document describes the fixed-target, one-shot runner for the remaining live acceptance associated with issue #293. It is **not** a standing authorization to send or a permission to retry a previous attempt.

Pinned synthetic Sphinx Lab target:
- Workspace: `T0CJ373PAR1`
- Channel: `C0CK3QVB8AC`
- Thread root: `1794935682.674949`

It does not navigate Slack, inspect or reuse a personal browser profile, or call Slack APIs directly. Sphinx Desktop must already be running with its dedicated Sphinx Lab browser profile signed in and the exact target thread visible in the global Threads view.

Before any mutating invocation, a separate current operator approval is required for exactly one reply to this workspace/channel/root and its exact body. This document, the config values below, the allowlist and any historical broad Sphinx Lab authorization do not provide that approval. A reply approval does not authorize a channel send, reaction, second reply or retry.

## Test-only config gates

Use the active Sphinx config at `~/.config/sphinx/sphinx.json` (macOS/Linux) or `%LOCALAPPDATA%\Sphinx\sphinx.json` (Windows). This must be a dedicated Sphinx Lab test setup, never a personal or production Slack configuration. The `true` values shown below are temporary technical gates only; they must remain false unless the exact one-shot reply has been separately approved and is about to be executed. Enabling them, or adding the allowlist entry, never grants operator authorization. Restore both flags to false and remove the test-channel allowlist immediately after an authorized acceptance attempt.

The `slack` section must contain:

```json
{
  "workspaceId": "T0CJ373PAR1",
  "workspaceUrl": "https://sphinx-lab.slack.com",
  "currentUserId": "REPLACE_WITH_THE_REAL_SYNTHETIC_TEST_USER_ID",
  "sendMessagesEnabled": true,
  "threadRepliesEnabled": true
}
```

Replace the example `currentUserId` value with the actual Sphinx Lab test-user ID already configured for this dedicated profile. Keep the full capture-backed `slack.selectors` profile. The outbound policy must authorize only the one test channel:

```json
{
  "outbound": {
    "allowlistRegex": [
      "^slack://T0CJ373PAR1/channel/C0CK3QVB8AC$"
    ],
    "slackNameAllowlist": []
  }
}
```

Keep `mcp.enabled=true`. The runner reads the configured MCP port/path and test-user ID from the same config. Before it sends anything, it validates the exact Sphinx Lab workspace, feature flags, the one-channel allowlist, required captured composer selectors, and the local audit database.

## Run

From the Sphinx repository root, with Sphinx Desktop running and the exact root open in the global Threads view. The first command is read-only. **Do not run the second command merely because the preflight is ready.** The current `--execute` implementation generates its UTC-timestamped reply body at invocation time, prints it and immediately calls the send tool; it does not pause for a separate review/confirmation of that exact generated body. Therefore this runner, as currently implemented, cannot by itself satisfy a requirement to review and separately authorize the exact body before send. Keep `--execute` blocked until the runner provides an explicit post-preview confirmation step (or otherwise accepts and verifies the exact approved body) and the operator has separately authorized this one fixed-target reply. Preserve the existing one-shot lock and never rerun after an attempted/ambiguous send.

```bash
# Read-only preflight; confirms the exact root and latest-reply baseline.
python3 scripts/slack-thread-reply-acceptance.py
```

**Mutating invocation:** `python3 scripts/slack-thread-reply-acceptance.py --execute` is intentionally omitted from the runnable sequence while the current runner lacks a post-preview exact-body confirmation. Do not execute it until that confirmation gap has been fixed and a separate one-shot approval for the exact target and body has been obtained.

When the runner is updated to pause for exact-body authorization, the mutating invocation will generate a unique `Sphinx thread-reply acceptance <UTC timestamp>` body and request ID, require the operator to confirm the exact workspace/channel/root/body once, call `sphinx_send_message` once, and check that the exact body appears as the current user's newer reply beneath the same root. It must then verify that the durable `outbound_audit_records` row contains the returned provider message ID and exact thread-root ID with outcome `SENT`. Until that confirmation gap is fixed and separately approved, `--execute` remains NOT AUTHORIZED for use under this acceptance process.

The runner never retries a send. Immediately before the provider call it persists a one-shot lock artifact; even if the process is killed mid-request, another run is blocked. A lost MCP response is treated as potentially sent; the runner performs read-only verification only. It also refuses another run after any send attempt for this exact thread, including a successful or ambiguous prior attempt. A response of `PENDING_REVIEW`, an absent audit row, a changed root, a missing baseline or an ambiguous post-send state is not acceptance PASS.

## Evidence and cleanup

The JSON evidence artifact is written under `~/.local/share/sphinx/thread-reply-acceptance/` (or `%LOCALAPPDATA%\Sphinx\thread-reply-acceptance`) with owner-only permissions. It contains the synthetic test marker, before/after thread identity, provider message ID and redacted audit metadata; it never includes credentials, cookies, browser storage or message-body data from the audit database.

A successful run prints `PASS` and the evidence path. Share that JSON artifact for review; do not share the browser profile or config file. After PASS, turn `slack.threadRepliesEnabled` and `slack.sendMessagesEnabled` back off, remove the test-channel allowlist rule, and restart Sphinx. The feature remains default-off in the shipped example config.

If the runner reports `SEND_UNVERIFIED_NO_RETRY`, `SEND_UNCERTAIN`, `AUDIT_RECORD_MISSING` or `SEND_RESULT_MISMATCH`, do not execute it again. Inspect the exact Slack thread and local audit record first.

## Recover an interrupted one-shot attempt without resending

When the one-shot runner has left a lock or terminal artifacts and the send outcome is uncertain, use the separate read-only inspector:

```bash
python3 scripts/inspect-slack-thread-reply-acceptance.py
```

It reads only the fixed-target JSON evidence under `~/.local/share/sphinx/thread-reply-acceptance/`, the one-shot lock, and the matching rows in `~/.local/share/sphinx/inbox.db`. Optional `--output-dir`, `--lock-path` and `--audit-db` arguments allow explicit paths.

The inspector does not load Sphinx config, connect to MCP or Slack, navigate a browser, write to SQLite, or create, modify or delete evidence/lock files. Its JSON report is filtered to the exact Sphinx Lab workspace/channel/root and excludes message bodies from the database, credentials and profile data. The only body value it may display is the runner-generated synthetic acceptance marker.

Use the report to correlate the request ID, send-attempt artifacts, lock and exact-thread audit rows. Then inspect the exact synthetic Slack thread manually and verify that the marker appears once under the configured root, from the configured test operator, with the same provider message ID as the audit row. The inspector always reports `retryAllowed=false`; even a matching audit row is supporting evidence, not permission to rerun the sender. Do not remove the lock. Share only the inspector's JSON report for review, never the database, config or browser profile.

## Recovery evidence semantics

When the MCP send call returns an error without a provider message ID, the runner records `returnedMessageIdAvailable=false` and `returnedMessageIdMatches=null`. Absence of an ID is not a match. The read-only inspector reports the send-result ID, verified reply ID, latest observed reply ID and baseline latest-reply ID separately. It never attributes an unchanged baseline reply to the send attempt. A latest observed reply is considered an attempt candidate only when its exact body, expected author and post-baseline timestamp all match.

The MCP error field is reduced to an allowlisted error code for diagnostics; arbitrary provider response text is not copied into the inspector report.
 
## Local automated tests

The runner has standard-library-only integration tests using a local fake MCP server and temporary SQLite database. They cover read-only dry-run, a successful exact reply plus matching audit row, duplicate-run refusal, pending-review refusal and wrong-workspace blocking:

```bash
python3 -m unittest discover -s scripts -p 'test_*.py' -v
```

These tests do not contact Slack and do not send real messages.
