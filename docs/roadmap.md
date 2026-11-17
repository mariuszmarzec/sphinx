# Roadmap

## Milestone 0 — Foundation

- [x] Modular Kotlin/JVM project.
- [x] Normalized messages, conversations and Inbox lifecycle.
- [x] SQLite persistence and source-message deduplication.
- [x] Compose Desktop Inbox shell.
- [x] Separate Manul adapter boundary.

## Milestone 1 — Browser intake and task fallback

- [x] Playwright-only Slack browser source (no Slack API usage).
- [x] Configurable DOM selector profile; no guessed default selectors.
- [x] Dedicated persistent Chromium profile and manual login.
- [x] Per-conversation baseline and persistent message cursors.
- [x] Incoming DM/group DM, configured-user mention and @here candidate policy.
- [x] Full available message/thread/author/channel/link/attachment context passed to Manul.
- [x] Restricted Manul slack_intake action mode, separate from read-only manul --prompt.
- [x] Root Todo Local review task and child proposed-reply task contract.
- [x] JSONL event/result log and SQLite fallback when Todo Local is unavailable.
- [ ] Validate actual Slack DOM selectors and navigation behavior in Sphinx Lab.
- [ ] Verify complete thread-pane capture against real Slack UI.
- [ ] Verify Todo Local tool names and task creation end-to-end in the test workspace.
- [ ] Verify cursor recovery, browser reconnect and high-volume navigation in E2E.

## Sphinx Lab DOM reconnaissance — 2026-11-17

- [x] Human-run sanitized inventory completed: 32 manifest-listed snapshots across 8 channels and 3 DM routes; stale files outside the manifest were excluded.
- [x] Observed structural tokens recorded in [docs/slack-lab-dom-evidence.md](slack-lab-dom-evidence.md): sidebar rows, conversation header, message pane, message containers/content, composer, thread replies and hover actions.
- [ ] Rerun the v2 inventory against Sphinx Lab and inspect safe identity attributes. Production selectors are not complete yet: exact message/sender IDs, machine timestamps, mention target IDs, attachment/reaction metadata and all navigation/read-state cases still require confirmation and isolated tests.
- [x] Extend the capture schema with allowlisted attribute names and only validated Slack IDs, file IDs, timestamps, bounded reaction counts and same-workspace permalink paths (PR #34 merged).
- [ ] Keep live Slack E2E separate from mock fixture tests and never run it on the Manul host.

## Milestone 2 — Inbox workflow

- [ ] Show Manul result and task IDs in the desktop UI.
- [ ] Add Inbox filters by trigger, status, author, conversation and priority.
- [ ] Add unread/seen status and explicit retry of TODO_UNAVAILABLE items.
- [ ] Add collection health, last scan, cursor age and last error status.
- [ ] Add log viewer/export with sensitive-content warning.

## Future milestone — Controlled replies

- [ ] Add a separate reply approval workflow.
- [ ] Introduce a separate outbound MessageSender port only after the browser UI contract is validated.
- [ ] Begin with explicit user-approved sends; any automatic reply policy must be opt-in, narrowly scoped and audited.
