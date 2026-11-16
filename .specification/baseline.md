# Sphinx baseline audit (SDD bootstrap)

**Status:** Baseline proposal; SDD is not active until its Baseline PR is approved and merged.

## Repository snapshot

- Repository: `mariuszmarzec/sphinx`
- Default branch: `main`
- Current architecture: modular Kotlin/JVM + Compose Desktop.
- Existing modules: `core:domain`, `core:application`, `connectors:slack`, `infrastructure:sqlite`, `infrastructure:logging`, `infrastructure:manul`, `app:desktop`.
- Existing source connector: Slack via Playwright browser DOM only.
- Existing intake persistence: SQLite Inbox + JSONL event/result logging.
- Existing automation handoff: restricted Manul Slack-intake execution path that creates a review task and child draft task in Todo Local.
- Existing mock: synthetic HTML workspace and Playwright test coverage.

## Current behavior (observed from repository)

1. Slack DOM selectors are supplied by local config and explicitly remain placeholders until inspected against a real Slack web session.
2. Playwright uses a dedicated persistent browser profile; login is manual.
3. Incoming DMs/group DMs, configured-user mentions and @here candidates are recognized by the intake policy.
4. New messages are persisted and deduplicated; per-conversation cursors are used.
5. Full available event context is logged and passed to Manul. If Manul/Todo is unavailable, events remain in the local Inbox/JSONL fallback.
6. Sphinx has no outbound Slack sender.
7. No MCP server is present in the Gradle module list.
8. No provider-neutral Teams connector exists.
9. Existing watcher interval config is inconsistent: `config/sphinx.example.json` currently says 8000ms, while `config/sphinx.mock.json` says 60000ms. Desired default is not yet approved.
10. The current README/architecture/roadmap explicitly state that live Slack DOM inspection and live Sphinx→Manul→Todo E2E are deferred/unverified.

## Desired direction (request captured; requirements to be approved separately)

- Introduce a provider-neutral messaging domain and connector contract.
- Add an MCP surface for reading recent messages addressed to the configured operator and on-demand sending to users/channels.
- Make outbound authorization mandatory, common to all connectors, regex-based, fail-closed and operator-visible on denial.
- Keep the watcher schedule separate from MCP request handling; target 60-second default is proposed.
- Use Slack as first real provider via Playwright only; retain Teams as a future provider.
- Validate the real Slack UI using a human-created Slack Lab workspace.
- Do not implement automatic reply sending in this milestone.

These are desired outcomes, not yet approved normative requirements.

## Known gaps / risks

- Real Slack DOM structure, accessibility tree, navigation, virtualized message lists and thread-pane behavior are unverified.
- Real Todo Local MCP tool contracts and live end-to-end task creation have not been demonstrated.
- No MCP hosting/runtime, tool schema or client registration exists.
- No common outbound authorization port or regex allowlist exists.
- The current code has no send operation; any future send must not be mixed with intake or draft generation.
- Private message text is currently stored in plaintext in local SQLite and JSONL; retention/encryption decisions are open.
- Browser session lifecycle, reconnect and rate-limit behavior need explicit requirements and live tests.
- Regex safety needs specification: catastrophic backtracking/DoS, malformed patterns and empty allowlist must fail closed.

## SDD workflow

This bootstrap is tracked by [#5](https://github.com/mariuszmarzec/sphinx/issues/5) under project tracker [#3](https://github.com/mariuszmarzec/sphinx/issues/3).

1. Baseline PR contains only SDD config and baseline/specification documentation — no product code or tests.
2. SDD becomes active only after human approval and merge.
3. The desired product behavior is specified in a separate Specification PR [#6](https://github.com/mariuszmarzec/sphinx/issues/6).
4. Functional implementation starts only after that PR is merged and its exact commit SHA is recorded.
5. Each implementation PR must map stable REQ IDs to code and concrete verification; post-merge registry close-out is mandatory.

## Related issue breakdown

- [#4 Slack Lab setup (human-owned)](https://github.com/mariuszmarzec/sphinx/issues/4)
- [#6 Product specification](https://github.com/mariuszmarzec/sphinx/issues/6)
- [#7–#15 Implementation tasks](https://github.com/mariuszmarzec/sphinx/issues/7) — all blocked until specification approval.

## Unresolved decisions for the specification stage

1. “Messages to me”: only DMs and explicit mentions, or also channel messages in watched conversations and replies to my threads?
2. MCP identity and addressing: provider-native user/channel ID only, human-readable names as secondary lookup, or both?
3. Send approval interaction: explicit MCP parameter/confirmation handshake, or external MCP host elicitation? Must not be implicit.
4. Allowlist matching target: workspace + destination kind + destination ID/name, sender/recipient, or a canonical composite string?
5. Multiple regex policy semantics: any-match allow vs explicit deny precedence and scoped rules.
6. Notification delivery for blocked outbound attempts: local Sphinx UI/log, MCP error metadata, or both?
7. Should polling scan all conversations or only selected/pinned conversations? How should first-run baseline work?
8. Retention/encryption policy for locally persisted message content and audit records.
9. Exact MCP transport and binding strategy (stdio first vs local Streamable HTTP); security defaults.
