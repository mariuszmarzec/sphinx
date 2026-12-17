# Sphinx 1.0 scope and acceptance

**Scope status:** frozen by the operator on 2026-12-15.  
**Release status:** Sphinx `v1.0.0` was published on 2026-12-17. The final tag, exact commit, CI evidence and release assets are recorded in [issue #266](https://github.com/mariuszmarzec/sphinx/issues/266) and [GitHub Release v1.0.0](https://github.com/mariuszmarzec/sphinx/releases/tag/v1.0.0).

## Release execution tracker

The final delivery checklist, operator decisions and publication evidence are tracked in [issue #266](https://github.com/mariuszmarzec/sphinx/issues/266). Issue #155 was closed by operator choice on 2026-12-17; its historic root cause remains UNKNOWN and is not claimed to be fixed. Slack reactions (#193) were deferred from 1.0.0 and are now tracked as a post-release implementation in [PR #269](https://github.com/mariuszmarzec/sphinx/pull/269); the implementation remains unmerged and live Slack mutation remains unverified.

## Product goal

Sphinx 1.0 is a local-first Slack communication triage assistant. It observes the visible Slack web application through an isolated Playwright Chromium profile, persists relevant incoming events, hands review work to Manul/Todo Local, and exposes bounded messaging reads through a local authenticated MCP server.

The 1.0 finish line is a stable, documented, recoverable product—not exhaustive automation of every Slack surface.

## Included in 1.0

- **Slack observation:** Playwright-only access to the visible Slack web UI; dedicated persistent browser profile; manual sign-in; configurable selectors; conservative read-state and navigation gates.
- **Intake:** incoming 1:1 and group DMs, configured-user mentions, and @here candidates according to the current intake policy.
- **Durability:** per-conversation baseline/cursor, source deduplication, SQLite Inbox, detailed JSONL receipt/result logging, recovery when Manul/Todo is unavailable.
- **Agent handoff:** restricted Manul Slack-intake role with Todo Local list/get/create capabilities, creating a review task and a proposed-reply child task. The operator has separately confirmed that the real Manul ↔ Todo Local integration is operational; release work must not create extra Todo test items.
- **MCP:** local loopback-only authenticated Streamable HTTP host; recent messages, bounded conversation history/thread context, observed-recipient resolution, passive current Threads view, explicit gated Threads navigation, and prepare-only manual-send proposal.
- **Desktop:** Inbox, provider health, operator confirmation surface, lifecycle/run-state diagnostics, recovery markers, support export and native package.
- **Guarded outbound:** manual send with one-shot Desktop confirmation and separate automatic-reply/proactive-message capabilities. All remain disabled by default; the checked-in allowlist is empty. No live outbound Slack action is needed or authorized for release acceptance.

## Explicitly outside 1.0

- Microsoft Teams connector implementation.
- Slack emoji reaction execution. Issue #193 and PR #211 are deferred: the PR currently creates durable prepare-only proposals but does not complete the desktop confirmation and Playwright mutation path.
- Edit/delete of Slack messages, file uploads, invitations, membership changes and arbitrary UI actions.
- Exhaustive older virtualized history, full workspace directory search and binary attachment downloads.
- Generic or LLM-directed browser crawling beyond the deterministic, classified and fail-closed Playwright workflow.

Deferred work is not a 1.0 defect unless it blocks a capability explicitly listed above.

## Known limitations to disclose

1. **Live workspace coverage:** the latest sanitized navigation capture records 34 of 36 discovered view nodes visited. That 94.4% figure describes only this captured navigation graph and is not whole-workspace coverage. The operator waived full live workspace crawl and live Threads confirmation as 1.0.0 release gates. Live coverage is NOT VERIFIED, not PASS; a follow-up may be performed after release.
2. **Offline fixtures:** the repository contains 110 sanitized captured DOM states and a redacted navigation graph (36 nodes, 142 edges). Production parser tests process 85 synthetic messages from 30 message-bearing states. They are structural fixtures, not a fully interactive or visually faithful Slack clone and do not prove live workspace completeness.
3. **Read state:** Threads read-state is group-level and requires explicit in-list unread markers and a completeness boundary. Global navigation unread and per-message unread are UNKNOWN/unsupported. Missing evidence is UNKNOWN, never inferred as READ.
4. **History and lookup:** reads cover the content currently rendered by configured DOM selectors. They do not prove exhaustive older virtualized history or a complete Slack directory.
5. **Storage privacy:** SQLite and the detailed intake JSONL contain message content in plaintext. Encryption at rest and automatic retention/deletion are not implemented. The operator accepts this for 1.0.0 only with a strict non-sensitive-data restriction: do not collect confidential, regulated, personal, customer or otherwise sensitive workplace content.
6. **Historical Desktop incident:** the original exit-code-1 event remains root-cause unknown because its launcher/child-process evidence was not preserved. Session-correlated lifecycle diagnostics, shutdown handling, crash persistence and an exact exit-code-1 regression signature now exist; these do not identify the historical cause.

## Release acceptance gates

All automated acceptance evidence must be tied to one exact candidate `main` SHA. The full CI `check assemble` step is configured to run with:

```bash
gradle check assemble --rerun-tasks --no-build-cache --max-workers=1 --console=plain
```

The release candidate must also pass the native Desktop package process smoke using an isolated temporary app-data/config directory. Inspect JUnit XML counts and methods, the exact commit SHA, CI logs/artifacts, process readiness, MCP authentication/health, shutdown/restart markers and secret redaction. Do not count cached test tasks as fresh execution.

The following evidence must be reported separately:

| Gate | Required result |
| --- | --- |
| Offline tests | Fresh full Gradle test matrix; zero failures, errors or skips; JUnit XML inspected |
| Native Desktop | Real packaged process starts, becomes ready, exposes authenticated MCP health, shuts down and restarts cleanly |
| Watcher / Cursor / Inbox | Existing six offline invariants remain green: reads do not dispatch, watcher alone dispatches, durable cursor, deduplication, fallback/retry and partial-init cleanup |
| Manul / Todo | Operator-confirmed real integration is recorded as such; do not repeat or create disposable Todo tasks |
| Live Slack crawl | WAIVED by operator for 1.0.0. Live coverage remains NOT VERIFIED; offline fixtures are not a substitute. A post-release crawl can be planned separately, only in the dedicated Sphinx Lab and after accepting possible read-state side effects |
| Live passive Threads | WAIVED by operator for 1.0.0; prior preflight was BLOCKED because no existing dedicated Desktop/MCP session was available. Do not start/restart a session or navigate to manufacture PASS. May be revisited post-release |
| Outbound | No live send or other mutation; all switches remain off and allowlist empty |
| Documentation | README, roadmap, architecture, runbook, security notes and requirement registry agree on current behavior and limitations |

No live Slack acceptance crawl is required for the 1.0.0 release; the operator waived that gate. Any later crawl must not send, edit, delete, react, reply, upload, invite, submit forms, deliberately invoke mark-read/mark-unread actions, or modify workspace metadata. It may open channels/DMs and may change message read-state as a side effect. Use only the dedicated synthetic Sphinx Lab, confirm its read-state preference and accept that side effect before running. Never use a personal browser profile.

## Freeze policy

From this point, accept code changes only when they fix a reproduced acceptance failure or satisfy a release gate. Prefer offline deterministic regression fixtures. Do not add a new feature merely because the architecture can support it.

Create and publish the `1.0.0` tag/release only after the required gates have a recorded PASS, or after the operator explicitly accepts a documented BLOCKED item as a release limitation.