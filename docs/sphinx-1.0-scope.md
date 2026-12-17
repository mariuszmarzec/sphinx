# Sphinx 1.0 scope and acceptance

**Scope status:** frozen by the operator on 2026-12-15.  
**Release status:** Sphinx `v1.0.0` was published on 2026-12-17. The final tag, exact commit, CI evidence and release assets are recorded in [issue #266](https://github.com/mariuszmarzec/sphinx/issues/266) and [GitHub Release v1.0.0](https://github.com/mariuszmarzec/sphinx/releases/tag/v1.0.0).

## Release execution tracker

The final delivery checklist, operator decisions and publication evidence are tracked in [issue #266](https://github.com/mariuszmarzec/sphinx/issues/266). Issue #155 was closed by operator choice on 2026-12-17; its historic root cause remains UNKNOWN and is not claimed to be fixed. Slack reactions (#193) were kept outside the 1.0.0 release scope and were subsequently implemented after release in [PR #269](https://github.com/mariuszmarzec/sphinx/pull/269), merged as [a3dfa99](https://github.com/mariuszmarzec/sphinx/commit/a3dfa99a0716ad843d11dd86e4632e1a1186bf28). Exact PR-head Build #1792 and post-merge main Build #1793 passed. Offline acceptance is documented in [slack-emoji-reactions-acceptance.md](slack-emoji-reactions-acceptance.md); live Slack mutation remains NOT RUN / NOT VERIFIED.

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
- Slack emoji reaction execution was outside the 1.0.0 release artifact. It was implemented post-release in PR #269 as an exact-message, fail-closed ADD/REMOVE workflow with a durable prepare-only MCP proposal and a separate Desktop confirmation. This post-release implementation does not change the contents or acceptance status of the 1.0.0 release; live Slack mutation remains NOT RUN.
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

## Final release evidence

- Release candidate: `b6468e6a516030ff18c03a87fb9a77179a7ceea0`.
- Build #1735 and Release #1 both completed SUCCESS on that exact SHA; the workflow ran the installer, Playwright Chromium setup, complete Gradle check/assemble matrix, native Linux x86_64 packaging and process smoke before publishing.
- Tag `v1.0.0` and the GitHub Release point to the verified release candidate. The published Linux archive SHA-256 is `b146cfa817e3a7ff8d10761efe62e6e0559edd066c3bba8d7b10591850586a85`.
- Live Slack crawl and passive Threads confirmation were explicitly waived by the operator. They remain NOT VERIFIED, not PASS.
- After release, PR #269 merged as `a3dfa99`; exact PR-head Build #1792 and post-merge Build #1793 passed. This is post-release verification and does not alter the 1.0.0 artifact.

## Freeze policy

The `v1.0.0` tag and release artifact remain immutable. The 1.0 scope is closed; later code changes must be tracked as separate post-release work with their own acceptance criteria. Prefer offline deterministic regression fixtures. Do not add a new capability merely because the architecture can support it.

The 1.0.0 tag/release was created only after the required gates passed or were explicitly waived by the operator.