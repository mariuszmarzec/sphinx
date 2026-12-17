# Roadmap

## Published release baseline

Sphinx **v1.0.0 was published on 2026-12-17**. The annotated tag targets
`b6468e6a516030ff18c03a87fb9a77179a7ceea0`. The release Build #1735 and Release #1 both
completed successfully on that exact SHA. The Linux x86_64 app-image and its SHA-256
checksum are attached to the [GitHub Release](https://github.com/mariuszmarzec/sphinx/releases/tag/v1.0.0).
The release checklist and operator decisions are recorded in
[issue #266](https://github.com/mariuszmarzec/sphinx/issues/266).

After publication, Slack emoji reaction ADD/REMOVE support was delivered in
[PR #269](https://github.com/mariuszmarzec/sphinx/pull/269), merged to `main` as
`a3dfa99a0716ad843d11dd86e4632e1a1186bf28`. Exact PR-head Build #1792 and post-merge
main Build #1793 both passed, including the full Gradle check/assemble and native Desktop
package smoke step. The feature's offline evidence is mapped in
[slack-emoji-reactions-acceptance.md](slack-emoji-reactions-acceptance.md).

## Delivered product foundations

- [x] Modular Kotlin/JVM + Compose Desktop application.
- [x] Provider-neutral message, conversation, identity and connector-capability contracts.
- [x] SQLite Inbox persistence, source-message deduplication and persistent per-conversation cursors.
- [x] Playwright-only Slack browser integration with a dedicated persistent Chromium profile and manual sign-in.
- [x] DM/group-DM, configured-user mention and @here candidate intake policy.
- [x] Restricted Manul Slack-intake handoff and Todo Local root-task / proposed-reply contract.
- [x] Durable intake/fallback logging and recoverability when Manul/Todo is unavailable.
- [x] Local loopback-only authenticated MCP host and Slack provider tools.
- [x] Manual send proposal with desktop-only one-shot confirmation and shared outbound policy/audit.
- [x] Separate automatic-reply and proactive-message capabilities, both disabled by default.
- [x] Desktop lifecycle diagnostics, shutdown handling, log rotation, support export and native packaging smoke test.
- [x] Post-1.0 exact-message Slack emoji reaction ADD/REMOVE proposal with Desktop-owned one-shot confirmation and fail-closed UI execution.

## Offline verification already delivered

- [x] Sanitized captured Slack DOM corpus with 110 states, including 85 synthetic parser messages from 30 message-bearing states.
- [x] Redacted navigation graph with 36 nodes and 142 edges; the source capture visited 34/36 discovered nodes. This is partial navigation evidence, not whole-workspace coverage.
- [x] Watcher/cursor/Inbox isolation and restart invariants: 6/6 PASS; see the exact evidence recorded in issue #188.
- [x] Native packaged Desktop process smoke and authenticated MCP evidence on the release candidate; post-merge Build #1793 also passed the packaged Desktop smoke test on current main.
- [x] Emoji reaction proposal, exact target identity, read-state gating, allowlist/audit checks, durable single-use confirmation, replay and failure-path tests; see the acceptance-to-test mapping.

## 1.0 release acceptance outcome

- [x] Fresh Gradle test matrix and native Desktop package/process smoke passed on release SHA `b6468e6` in Build #1735.
- [x] Tag `v1.0.0` and GitHub Release published only after the release workflow succeeded.
- [x] Full live Slack workspace crawl and live Threads verification explicitly waived by the operator for 1.0.0. Their status remains **NOT VERIFIED / WAIVED**, not PASS.
- [x] Plaintext SQLite Inbox and JSONL storage accepted for 1.0.0 only under a strict non-sensitive-data restriction.
- [x] Manul/Todo real integration accepted by the operator; no disposable verification records were created.

## Post-1.0 follow-up

- [ ] **Live Slack crawl and Threads verification:** NOT YET VERIFIED. Run the full integration crawl against the dedicated synthetic `Sphinx Lab` workspace using the dedicated Sphinx Chromium profile. The operator has explicitly authorized full testing in this workspace, including message sends/replies, edits/deletes, reactions, thread activity, navigation and read/unread changes wherever the product exposes those operations. These actions are permitted in Sphinx Lab only; record side effects and evidence. Keep the result NOT VERIFIED until the real-workspace run and coverage report are captured.
- [ ] **Live emoji reaction verification:** offline behavior is covered, but no real Slack reaction has yet been added or removed. It is authorized in Sphinx Lab. Use a dedicated test profile, complete selectors captured from the actual Slack UI, a narrow allowlist scoped to the synthetic workspace/conversation, and a synthetic test message created for the run. Keep NOT RUN / NOT VERIFIED until the action and its audit evidence are observed.
- [ ] **Storage security milestone:** encryption at rest and configurable retention/deletion are not implemented. They require a separate scoped design/decision; until then, do not collect confidential, regulated, personal, customer or otherwise sensitive workplace content.
- [ ] Microsoft Teams connector, exhaustive older virtualized history, full Slack directory search and binary attachment downloads remain outside the current product baseline.

## Operating and safety rules

- Keep the `v1.0.0` tag immutable. Post-release changes require a separately scoped task and their own evidence.
- Prefer deterministic offline fixtures. Report offline behavior separately from live workspace compatibility.
- Do not use personal browser profiles, export credentials/cookies, bypass security controls, or commit browser/session data.
- No Slack send, reply, edit, delete, reaction, upload, invite, membership change, form submission or other workspace mutation is part of 1.0.0 release acceptance.
- Full live integration tests are authorized only in the dedicated synthetic Sphinx Lab workspace. Testers may exercise supported mutations there, including send/reply/edit/delete/reaction/thread and read/unread operations. Do not apply this authorization to personal or production workspaces. Keep test content synthetic and never commit browser/session data.
