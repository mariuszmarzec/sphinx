# Roadmap

## Sphinx 1.0 — frozen release scope

The 1.0 scope is defined in [sphinx-1.0-scope.md](sphinx-1.0-scope.md). The project is in release-hardening and acceptance mode: do not add new product features unless a reproducible acceptance failure makes them necessary.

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

## Offline verification already delivered

- [x] Interactive mock Slack fixtures for navigation, messages, threads, read-state safety, paging and guarded actions.
- [x] Sanitized static archive with 53 mapped DOM states across 14 UI surface families.
- [x] Playwright archive test loads all 53 states offline and checks that no network requests occur.
- [x] Watcher/cursor/Inbox isolation and restart invariants: 6/6 PASS, 376/376 tests on the historical acceptance SHA recorded in issue #188.
- [x] Native packaged Desktop process smoke, authenticated MCP and restart/shutdown evidence on the historical acceptance SHA in issue #189 and on current main CI run #1523.

## Release 1.0 acceptance gates

- [ ] Run the complete Gradle `check assemble` test matrix afresh on the exact candidate SHA with `--rerun-tasks --no-build-cache`; inspect JUnit XML and task cache status.
- [ ] Build and launch the native Desktop distribution on that same candidate SHA; verify isolated app-data, MCP auth/health, shutdown, restart, heartbeat and redaction.
- [ ] Re-run the authenticated, read-only Sphinx Lab crawler after PR #247. Inspect `manifest.json`, `workspaceCoverageBlockers`, failed actions and skipped-control samples. Report discovered-visit and whole-workspace coverage separately; do not attempt message/workspace mutations.
- [ ] When an existing dedicated Sphinx Lab Desktop/MCP session is available, repeat only passive `sphinx_providers_health` and `sphinx_threads_view` checks. If it is unavailable, record BLOCKED rather than starting a session or pretending the live check passed.
- [ ] Reconcile the requirement registry with exact candidate-SHA evidence and confirm all remaining open release blockers.
- [ ] Publish a versioned 1.0.0 release only after the required gates pass or are explicitly waived by the operator.

## Deferred beyond 1.0

- Microsoft Teams connector.
- Slack emoji reaction operations (issue #193 / PR #211); the current PR contains a prepare-only proposal path and does not complete the desktop confirmation + Playwright mutation flow.
- Full older virtualized history, full Slack directory search and binary attachment downloads.
- Additional LLM-driven or generic browser crawling beyond the deterministic, policy-gated Playwright workflow.

## Operating rule

After feature freeze, every code change must fix a reproduced defect or satisfy a listed acceptance gate. Prefer deterministic offline fixtures. The live Slack workspace crawl is non-mutating with respect to message content, forms and workspace metadata, but its allowed channel/DM navigation can mark conversations read. Run it only in the dedicated synthetic Sphinx Lab after verifying the workspace read-state preference; do not send, edit, delete, react, upload, invite, submit forms or deliberately invoke mark-read/mark-unread controls.