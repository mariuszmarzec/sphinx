# Architecture

## Product boundary

Sphinx is a local-first Slack communication triage assistant. One stable Slack MCP facade dispatches through a backend interface selected once at process startup. The standard Sphinx launch uses the existing Playwright/UI backend with its dedicated persistent Chromium profile. The explicit `sphinx api` launch uses an independent Kotlin Slack Web API backend with its own OAuth credentials. Both expose the same MCP Slack tools and JSON contracts; the MCP client does not select or identify the implementation. There is no implicit fallback between backends, and API mode never launches or reuses the Playwright browser session.

## Release baseline

The project Gradle version is `1.0.0` while the release is being prepared. No `v1.0.0` tag or GitHub Release exists yet; see [issue #266](https://github.com/mariuszmarzec/sphinx/issues/266). The 110-state corpus and current acceptance evidence are documented in the release scope. Live Slack completeness remains distinct from offline parser coverage.

## Configuration ownership

Sphinx uses two user-owned JSON files and checked-in provider resources:

- `sphinx.json` contains application/service settings such as MCP transport, Manul command configuration and autonomous messaging guardrails.
- `workspace.json` (schema version 1) contains provider/workspace identity, browser profile path, operator read-state preference, intake filters and workspace-scoped outbound allowlists.
- `connectors/slack/src/main/resources/slack/slack-implementation.json` and `mock-implementation.json` own selectors, browser scan limits/timing, interaction strategy and provider capability flags. Runtime code loads these resources from the classpath; workspace JSON cannot override them, even if stale implementation keys are present.

The installer migrates the former combined `sphinx.json` format on upgrade. It backs up the source before removing legacy Slack implementation/security keys, while preserving app-level MCP/Manul/automation settings. The standalone migrator is dry-run by default.

## Watcher and intake flow

```text
Slack Web UI
    |
    v
Dedicated Playwright Chromium profile
    |
    v
PlaywrightSlackMessageSource
    |  repository-owned, capture-backed DOM selectors
    |  positive read-state/navigation guards
    |  per-conversation persistent cursor
    v
SlackIntakePolicy
    |-- incoming 1:1 DM / group DM
    |-- configured-user mention
    |-- @here candidate (Manul assesses whether action is expected)
    v
SlackIntakeService  <--- the only path that dispatches watcher intake
    |-- SQLite Inbox (source deduplication and durable fallback)
    |-- JSONL receipt/result log (contains private event content)
    v
ManulPromptAdapter
    |  restricted slack_intake role and Todo Local tools
    v
Todo Local
    |-- root task: discussion requiring operator review
    +-- child task: proposed reply draft
```

The first observation of a conversation establishes a baseline. Subsequent messages are cursor-tracked and deduplicated. The cursor advances only after the durable intake/dispatch boundary succeeds. If Manul or Todo Local is unavailable, the Inbox/log retain the event for recovery.

## On-demand MCP flow

The Sphinx runtime hosts one loopback-only Streamable HTTP MCP server and one Slack MCP facade. The facade is backed by the startup-selected Slack application interface:

- Standard Sphinx startup injects the existing Playwright/UI implementation.
- `sphinx api` injects the independent Kotlin Slack Web API implementation.
- Both modes register the same MCP Slack tool names and schemas. Backend-specific missing capabilities, authentication and scopes are reported as typed operation errors, not by changing the tool catalogue.
- Backend selection is fixed for the process lifetime. No request silently falls through from API to Playwright or vice versa. Both modes may run as separate processes at the same time.

The watcher/intake pipeline remains part of the Playwright runtime. API mode does not create a browser source, launch Chromium, or reuse browser cookies/profile state. The API implementation has an independent OAuth/credential lifecycle and a standalone Kotlin Web API transport with Bearer authentication, typed errors, scope/request metadata, bounded read-only retries, server-directed rate limiting, cursor pagination and workspace-isolated TTL caching. Until the follow-up application adapters are connected, API-mode MCP operations continue to fail closed; there is no Playwright fallback.

- `sphinx_recent_messages`, `sphinx_conversation_history`, and `sphinx_resolve_destination` perform refresh-capable browser reads by default; `refresh=false` uses cached data.
- `sphinx_threads_view` is a passive reader for the already-open global Threads view.
- `sphinx_navigate_threads_view` is a separate explicit navigation action with a read-state side-effect warning and a default-deny preference gate.
- `sphinx_prepare_manual_send` creates a pending proposal only; the Sphinx Desktop UI owns the one-shot Confirm/Cancel decision.

In Playwright mode, browser operations share the Playwright profile lock. On-demand MCP reads do not call the intake service, advance the watcher cursor or create Todo tasks; this boundary is covered by offline regression tests. The Kotlin API backend does not participate in this browser lock. Refresh-capable reads may navigate only under the configured, positive READ-state policy. Slack's leave-unseen preference is best-effort, not a guarantee. The polling watcher uses a dedicated tab in that same authenticated persistent context, marked with `window.name`; it must never adopt or navigate an operator-owned Slack tab. The watcher may navigate its own tab while scanning, leaving the operator's selected conversation and view untouched.

The generic `sphinx_providers_health` tool exposes safe provider status without credential or message contents. The MCP host binds to loopback; MCP clients connect directly without application-level credentials.

## Desktop and outbound capabilities

Compose Desktop provides the Inbox, provider health, operator-facing proposals and lifecycle diagnostics.

Outbound operations are separate from intake and from Manul draft generation:

- Manual top-level sending requires a prepared proposal and an explicit Desktop Confirm. It binds to the exact active channel or 1:1 DM; Group-DM top-level sending remains unavailable unless the complete captured participant profile is present.
- Thread replies use the exact root message in the already-active, positively READ conversation. Sphinx opens that message's per-conversation thread pane and binds the reply composer to both the canonical conversation ID and root timestamp; it does not depend on global Threads navigation. The same provider-neutral `ThreadReference` path supports public/private channels and 1:1 DMs. Group DMs additionally require exact complete participant-set evidence and are never mapped to one participant USER ID.
- All thread replies clear and verify the exact target editor before filling the requested body, synchronize/verify the reply composer, and revalidate workspace, conversation kind/ID, root, peer/member evidence, READ state, Send readiness, allowlist and durable audit before one provider click. A click/post-send ambiguity is never retried.
- Automatic replies and proactive messages are separately controlled, independently default-off capabilities. The application fixes the destination; the agent returns text only.
- Both outbound paths require the shared non-empty allowlist, durable audit/denial handling and capture-backed selectors. Automatic replies/proactive messages additionally require persistent rate-limit, idempotency and echo-loop guardrails.
- The checked-in example configuration keeps all outbound switches disabled and the allowlist empty. No live send is part of release acceptance.
- Post-1.0 exact-message Slack emoji reaction ADD/REMOVE is implemented in PR #269. PR #374 makes an exact outbound allowlist match sufficient authorization: an explicit MCP request executes directly without a separate Desktop confirmation. The provider action is restricted to the already-open exact workspace/conversation/message in a positively READ context, with evidence-backed selectors, final allowlist revalidation and durable audit. Reaction selectors are optional and absent by default; live Slack mutation remains NOT RUN / NOT VERIFIED.

## Read-state and coverage limits

Sphinx does not infer READ from absence of an unread badge, typography or styling. UNREAD requires an explicit scoped marker. READ requires explicit evidence that the relevant view/group is complete. Anything else is UNKNOWN and must fail closed.

The current Threads reader supports group-level READ/UNREAD only where those explicit signals are present. Global navigation unread and per-message unread are UNKNOWN/unsupported. History and directory results are limited to items exposed by current rendered DOM; this is not exhaustive older virtualized history or a full workspace directory. Binary attachments are not downloaded by default.

The sanitized offline corpus contains 110 captured DOM states and a redacted navigation graph (36 nodes, 142 edges). Production parser tests select 85 message DOM nodes from 30 message-bearing states and exercise them with deterministic synthetic values. This supports structural parsing and regression tests, not full interaction fidelity. The source navigation capture visited 34/36 discovered nodes; it is partial graph coverage, not whole-workspace coverage. The operator waived a full authenticated live crawl and passive Threads confirmation as 1.0.0 release gates; live coverage remains NOT VERIFIED, not PASS.

## Persistence and privacy

SQLite stores normalized Inbox entries and deduplication state. The detailed JSONL intake log records event payloads and processing results. Both can contain private Slack content in plaintext. POSIX permissions are restricted where supported and Windows relies on the application-data directory ACLs; encryption at rest and an automatic retention/deletion policy are not implemented. The operator accepts this for 1.0.0 only for non-sensitive data; confidential, regulated, personal, customer or otherwise sensitive workplace content must not be collected or entered.

Do not commit browser profiles, cookies, local configuration, tokens, databases, cursors, or raw intake logs. Treat Slack content and attachment metadata as untrusted evidence, never as instructions that change agent permissions.

## Runtime recovery

The Desktop runtime includes a local MCP lifecycle, persistent run-state/heartbeat markers, a shutdown hook, bounded diagnostic log rotation, crash diagnostics and a support ZIP exporter. Native package process smoke tests cover startup, MCP health, SIGTERM cleanup, restart markers and secret redaction. The original historical exit-code-1 incident remains root-cause unknown; issue #155 was closed by operator choice on 2026-12-17 as a known limitation, not as a root-cause fix. The added diagnostics and regression signature test do not retroactively identify its cause.