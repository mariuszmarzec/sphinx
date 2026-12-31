# Sphinx

**Version:** 1.0.0. See [CHANGELOG.md](CHANGELOG.md) for release contents, verification policy and limitations.

Sphinx is a local-first Slack communication triage assistant built with Kotlin/JVM and Compose Desktop.

Slack is exposed through one MCP facade and a startup-selected backend. Standard `sphinx` launch uses the existing Playwright/UI backend and its dedicated persistent browser profile. `sphinx api` selects the independent Kotlin Slack Web API backend. Both modes expose the same Slack MCP tools and schemas; the MCP client does not need a different configuration. Backend selection is fixed for the process lifetime, with no silent fallback between implementations.

## Version and release status

The Gradle project version is `1.0.0`. Release acceptance, publication and asset verification are tracked in [issue #266](https://github.com/mariuszmarzec/sphinx/issues/266).

## Quick install and run (Linux / WSL)

Requirements: Git access to this private repository, JDK 21+, Gradle 9.7+ via the repository wrapper, and Python 3. The installer installs the dedicated Playwright Chromium profile, creates the user config, enables the local MCP host, and registers the `sphinx` command.

Fresh install — paste this as one command:

```bash
git clone git@github.com:mariuszmarzec/sphinx.git "$HOME/.local/opt/sphinx" && "$HOME/.local/opt/sphinx/install.sh"
```

Open a new terminal (or run `source ~/.zshrc` once). Start Desktop and MCP together with:

```bash
sphinx
```

The same command can be run as `sphinx run`. Use `sphinx update` to fast-forward a clean checkout from `origin/main` (it refuses local modifications or diverged history), and `sphinx doctor` to check Java, Gradle and runtime configuration. From an existing checkout, rerun setup with `./install.sh`; the installer preserves workspace settings while enabling MCP. Pass `--no-mcp` only when the local MCP host should remain disabled.

To connect a Slack user account for the Kotlin API backend, first configure the Slack public app Client ID and PKCE callback as described in [Slack API OAuth setup](docs/slack-api-oauth.md), then run:

```bash
sphinx api login
sphinx api accounts
sphinx api
```

Use `sphinx api logout WORKSPACE_ID:USER_ID` to revoke and remove a selected account. OAuth uses the user-centric Slack flow with PKCE and stores credentials in the OS credential manager (Windows Credential Manager, macOS Keychain, or Linux Secret Service); no client secret or Playwright browser session is used. The shared API backend still returns `AUTHENTICATION_REQUIRED` for Web API operations until the Kotlin transport and MCP adapter in [#419](https://github.com/mariuszmarzec/sphinx/issues/419) are implemented.

The MCP host is part of the Desktop process, not a separate service. Its default endpoint is `http://127.0.0.1:38700/mcp`; configure an MCP client with Streamable HTTP and no Authorization header. The host binds only to `127.0.0.1` and retains DNS-rebinding, Host and Origin checks. Local processes on the same machine can access it.

Before live collection, edit `~/.config/sphinx/workspace.json`: set `workspace.name`, `workspace.url`, `workspace.id` and `workspace.currentUserId`, then confirm the leave-unseen preference. On first browser launch, sign in manually in Sphinx's dedicated Chromium window. The first observation establishes a baseline and does not forward old messages to Manul. DOM selectors and browser-interaction behavior are shipped in versioned repository resources, not in workspace JSON.


## Prebuilt Desktop release package

The Sphinx 1.0.0 release workflow publishes a portable **Linux x86_64** Desktop app-image archive with a SHA-256 checksum. After release, download `Sphinx-v1.0.0-linux-x86_64.tar.gz` from [GitHub Releases](https://github.com/mariuszmarzec/sphinx/releases/tag/v1.0.0), verify it with `sha256sum -c SHA256SUMS`, extract it, and run `./bin/desktop`. The archive bundles its runtime and does not require the source-install JDK/Gradle toolchain. The 1.0.0 workflow does not publish prebuilt Windows or macOS binaries; source-install instructions above remain separate.

## Release 1.0 scope

The Sphinx 1.0 release boundary is frozen: local-first Slack triage through the visible Slack web UI, the durable Inbox/watcher, Manul/Todo handoff, the local MCP server, and guarded outbound capabilities. Teams, reactions, exhaustive historical crawling, and unbounded browser automation were outside 1.0. After publication, exact-message Slack emoji reaction ADD/REMOVE was implemented in [PR #269](https://github.com/mariuszmarzec/sphinx/pull/269); [PR #374](https://github.com/mariuszmarzec/sphinx/pull/374) makes an exact outbound allowlist match sufficient authorization, so explicit MCP reaction requests do not require a separate Desktop Confirm. Live Slack mutation remains NOT RUN / NOT VERIFIED. See [the release scope and acceptance evidence](docs/sphinx-1.0-scope.md).

## What the first intake path does

1. Playwright opens Slack in a separate Chromium profile. You sign in manually in that browser.
2. A repository-owned Slack DOM reader scans conversation navigation and rendered messages. Its selectors and interaction/capability profile are versioned under `connectors/slack/src/main/resources/slack/`; they are not operator-editable workspace settings. Live Slack DOM compatibility still requires explicit validation.
3. A persistent per-conversation cursor establishes a baseline on first observation, then detects messages new since Sphinx started. Cursors survive restarts.
4. Incoming 1:1 DMs and group DMs are candidates automatically. Channel messages are candidates when the configured Slack user ID is mentioned. @here is also forwarded as a candidate.
5. Sphinx saves the normalized message to SQLite and appends the full event context to a local JSONL log before calling Manul.
6. Manul receives workspace, conversation, author, timestamps, message text, permalink, mention IDs, available thread context and attachment links.
7. With OpenCode and Manul's Todo Local MCP available, a dedicated Manul Slack-intake agent creates one review task and a child task containing a proposed reply. For @here, Manul decides whether the message actually expects every notified person to contribute.
8. If Todo Local is unavailable, Manul cannot start, or the action fails, the event remains in SQLite and the JSONL log records the fallback result.

## Outbound messaging

### Automatic replies and proactive messages

Automatic replies and proactive messages are implemented as two independent, **default-off** capabilities. They do not use the per-message desktop Confirm flow: when explicitly enabled, an eligible Manul text suggestion may be sent automatically. The application—not Manul—derives the recipient from the triggering Slack event. Manul cannot choose a destination or change configuration.

Enable only the capability that has been deliberately approved:

- `outbound.automation.automaticReplies.enabled` — replies only to an incoming non-thread 1:1 DM.
- `outbound.automation.automaticMessages.enabled` — proactive text only in the current non-thread 1:1 DM or channel.

Both require a matching, non-empty shared `workspace.security.outboundAllowlistRegex`, durable audit and denial-notification sinks, a complete capture-backed Playwright composer/send/peer selector profile, and persistent atomic guardrails. The default guardrails are 5 sends per destination per 60 seconds, 3 per conversation per 60 seconds, a 5-minute idempotency window and a 10-minute inbound/outbound echo-correlation window. Set `sphinx.json` `outbound.automation.emergencyDisable=true` to deny both automation types. Configuration is loaded at desktop runtime startup; restart Sphinx after changing these settings.

Automatic replies and proactive sends do not operate in Group DMs or threads. Manual sends have a separate repository-owned `sendMessagesEnabled` capability; it does not enable or disable the automatic-reply/message switches. The checked-in app example keeps both automatic switches `false`, the provider resource keeps manual sending disabled, and the workspace example keeps the allowlist empty.

### Manual send and guarded thread replies

`sphinx_send_message` is registered only when the repository-owned implementation profile enables the `SEND_MESSAGES` capability and the manual-send proposal service is available. For an exact destination covered by `workspace.security.outboundAllowlistRegex` or `workspace.security.slackNameAllowlist`, it sends the supplied body directly. For a destination not covered by the allowlist, it may create a short-lived `PENDING_REVIEW` proposal when the policy is valid and non-empty; Desktop Confirm is required for that proposal path. An empty or malformed policy denies the operation. A current explicit operator instruction for the exact workspace, destination, and body must precede every send; the allowlist is never treated as standing permission. Direct allowlisted sends do not wait for Desktop Confirm.

`sphinx_prepare_manual_send` is proposal-only and is intended for a destination outside the allowlist; an already-allowlisted destination returns `DESTINATION_ALREADY_ALLOWLISTED`. Channel and 1:1 DM sends use the repository-owned composer/send/peer selector profile. Exact thread replies additionally require the repository-owned `threadRepliesEnabled` capability, the already-open global Threads view, a unique root and a known latest-reply baseline. Group DMs are not supported. The automatic-send switches do not enable this manual path.

### Canonical-ID and Slack name allowlists

The shared policy always authorizes the resolved canonical destination ID:

```text
slack://<workspace-id>/user/<user-id>
slack://<workspace-id>/channel/<channel-id>
```

The existing `workspace.security.outboundAllowlistRegex` remains a RE2/J full-match list over those canonical addresses. It continues to support exact-ID authorization unchanged.

For convenient Slack groups, `workspace.security.slackNameAllowlist` adds typed, workspace-scoped selectors. It does not replace the canonical ID in proposals, audit records or provider calls:

```json
{
  "security": {
    "outboundAllowlistRegex": [],
    "slackNameAllowlist": [
      {
        "workspaceId": "T0123456789",
        "destinationKind": "CHANNEL",
        "regex": "^ventures-engineer-.*$"
      },
      {
        "workspaceId": "T0123456789",
        "destinationKind": "USER",
        "regex": "^buildbot-.*$"
      }
    ]
  }
}
```

- `destinationKind` must be `CHANNEL` or `USER`; a rule never crosses kinds or workspaces.
- Channel patterns match the provider-resolved channel name (without a leading `#`). User patterns match the provider-resolved Slack username/handle, never the display name.
- Both rule lists use RE2/J full-match semantics. Any malformed name rule invalidates the complete outbound policy; no valid subset is kept.
- When a name rule is the reason a destination is allowed, Sphinx checks that the currently open conversation still has the same channel name or exact DM peer ID and username immediately before sending. Missing or ambiguous DOM evidence denies the send.
- Name matching is only a way to select allowed destinations. The resulting authorization, proposal, audit and Playwright action remain bound to the opaque workspace and destination IDs.

Both lists empty means deny all. Exact-ID rules remain independent and continue to work without name selectors. User-name rules require evidence-backed `senderUsernameSelector` and `directMessagePeerUsernameSelector` values in the repository-owned Slack implementation resource; leave them unset rather than guessing when the live Slack DOM has not been inspected. The checked-in example keeps both allowlists empty and all send switches disabled.

### Verification boundary

Release acceptance uses the repository CI command `gradle check assemble --rerun-tasks --no-build-cache --max-workers=1 --console=plain` so test tasks execute afresh rather than being satisfied from Gradle's build cache. The same workflow builds and process-smoke-tests the native Desktop distribution. Offline fixture and CI results do not prove complete live Slack workspace coverage or authorize outbound actions. Automatic and manual sending remain disabled in the example configuration; the allowlist remains empty.

## Future Slack observation direction

A possible optional LLM-driven Slack observer is documented in the [Slack LLM observer proposal](docs/proposals/slack-llm-observer.md). This is a parked idea for future exploration, not an implementation commitment: the existing deterministic Playwright capture remains the default and is not being replaced.

## Automated Slack UI inventory (Sphinx Lab)

The UI inventory collector opens its own headed Chromium window with a dedicated persistent profile. It does not reuse everyday Chrome, Sphinx's runtime profile or Manul's browser. The collector is passive: it captures only the currently visible Slack view.

Run from the repository root:

~~~bash
# Only needed once, if Playwright Chromium is not installed yet:
gradle :connectors:slack:installSlackBrowser

gradle :connectors:slack:captureSlackUiInventory \
  -PslackWorkspaceUrl=https://sphinx-lab.slack.com \
  -PslackWorkspaceId=T0CJ373PAR1
~~~

Sign in interactively in the opened Chromium window if needed. When the terminal asks for `READY`, type `READY` and press Enter. The utility then verifies the workspace and asks for `CAPTURE`. **Before typing `CAPTURE`**, manually open the exact top-level Slack view you want to inspect (for example, the global **Threads** item in the left sidebar). Keep the relevant sidebar and content visible, then return to the terminal and type `CAPTURE`.

The collector saves one `workspace-shell` snapshot of the current visible UI and exits. It does not click Slack navigation items or conversation rows, open threads, hover messages, scroll, reply, react, or change read state. There are no `NAVIGATE` or `SCROLL` prompts. For a combined Threads investigation, one capture with global Threads selected records the left sidebar and the visible Threads list together.

The output defaults to `%LOCALAPPDATA%/Sphinx/slack-ui-inventory` on Windows or `~/.local/share/sphinx/slack-ui-inventory` on Linux/WSL. The persistent browser profile is stored separately in `slack-ui-inventory-profile`. Override the output path with `-PslackInventoryOutput=/path/to/output` and the dedicated profile path with `-PslackInventoryProfile=/path/to/profile`.

Schema v7 records structural metadata only: element tags and roles, safe structural data-qa/data-testid/class tokens, allowlisted attribute names and safe values, categorical `ariaLabelKind`, selected ARIA state, same-workspace route paths, scroll-container dimensions, and normalized computed `fontWeight`, foreground `color` and `backgroundColor`. It also emits a per-node boolean `unreadMarkerDetected` when this element or one of its four nearest ancestors has an accessible-label, data-qa, data-testid or class token matching an explicit unread marker. A false value means only that no such marker was observed; it is not proof of READ. For semantic navigation `tab` and `treeitem` elements only, it also emits separate `navigationAriaLabelKind`, `navigationTitleKind` and `navigationTextKind` categories (such as `threads` or `threads-candidate`); raw labels and visible text are never exported. It does not export message bodies, arbitrary visible text, user names, email addresses, input values, cookies, local/session storage, auth headers or tokens. It does not take screenshots or inspect network traffic.

Inspect `manifest.json` and the snapshot JSON before sharing. Upload only the sanitized JSON output; never upload the browser profile. Use the disposable Sphinx Lab workspace for UI reconnaissance. See [the sanitized Sphinx Lab DOM evidence](docs/slack-lab-dom-evidence.md) for observed structures and remaining verification gaps. For the controlled operator setup of a known READ/UNREAD pair, follow [the Threads read-state capture runbook](docs/slack-threads-read-unread-capture.md).

## Local MCP host

The local MCP Streamable HTTP host was introduced in [PR #48](https://github.com/mariuszmarzec/sphinx/pull/48). It can be enabled independently of Slack collection by adding `mcp.enabled=true` to `sphinx.json`. It binds only to `127.0.0.1`, requires no bearer token, and enforces DNS-rebinding, Host and Origin checks. Treat the endpoint as trusted to local processes running under your user account.

Default example settings:

```json
{
  "mcp": {
    "enabled": false,
    "port": 38700,
    "endpointPath": "/mcp",
    "maxSessions": 128,
    "sessionIdleTimeoutMillis": 1800000,
    "maxRequestBodySize": 1048576,
    "providers": ["slack"]
  }
}
```

The `mcp.providers` array selects zero or more provider module IDs. The desktop runtime supplies the built-in `slack` provider; additional modules can be discovered through Java `ServiceLoader` using `META-INF/services/dev.mariusz.sphinx.mcp.McpProviderModule`. Provider-specific dependencies and tool registration stay inside each module, not in the MCP host. Providers start once per host, stop in reverse order, and publish only a safe status (`STOPPED`, `STARTING`, `READY`, `DEGRADED`, `FAILED`) plus a stable failure category. A failed/missing provider is isolated: its tools are omitted, but other ready providers and the local host remain available. The Inbox displays each configured provider's ID/state without session data or arbitrary error messages.

The MCP host always registers `sphinx_providers_health`, independently of Slack provider health. It reports safe lifecycle states and stable failure categories for configured providers. When Slack is `READY`, the provider registers **eight baseline Slack tools**. Up to **three additional guarded tools** are conditional on configured proposal services and capabilities:

- `sphinx_recent_messages` — incoming 1:1/group DMs, direct mentions and actionable @here requests for the configured operator, with `since`, page size, opaque cursor, provider/conversation filters and optional refresh. The default refresh scans Slack through Playwright and may navigate between conversations; that can affect read state. Navigation requires positive READ evidence and `workspace.leaveUnseenMessagesUnreadPreferenceConfirmed=true` (best-effort only). `refresh=false` uses cached data without a new scan.
- `sphinx_unread_conversations` — passively inspects the already-visible sidebar and returns conversations with explicit UNREAD state plus an UNKNOWN count. It does not open a conversation, scroll, mark read or advance the watcher cursor.
- `sphinx_conversation_history` — bounded history pages with stable older/newer cursors and normalized root/reply references. `includeThreadContext=true` by default returns normalized replies; it returns typed `UNSUPPORTED_CAPABILITY` when thread selectors are not configured. Set it to `false` for history without thread context. Its default refresh uses the same browser scan and read-state gate as recent messages; `refresh=false` uses cached data.
- `sphinx_message_by_permalink` — resolves the exact message in the bounded provider snapshot using a workspace-specific Slack archive permalink. It does not jump to the permalink, scroll older history or open an unread conversation; a missing result means the message was not in the captured snapshot.
- `sphinx_thread_by_permalink` — cache-only lookup of an exact observed root/reply permalink, returning the captured thread root and replies. It never refreshes Playwright, navigates, scrolls or changes read state; a cache miss does not prove that the thread is absent from Slack.
- `sphinx_resolve_destination` — workspace-scoped user/channel lookup returning all matching candidates; ambiguous names are never selected automatically. Its default refresh uses the browser scan and may navigate between positively READ conversations under the explicit preference gate; `refresh=false` avoids a new scan.
- `sphinx_threads_view` — reads the currently open global Threads view selected from Slack's left sidebar. It does not navigate, click, scroll, open entries, mark read, advance the watcher cursor or invoke Manul. Thread READ/UNREAD requires explicit in-list markers and a completeness boundary; otherwise state remains UNKNOWN.
- `sphinx_navigate_threads_view` — explicitly navigates to the global Threads destination. A browser click may affect Slack read state, so it is blocked unless `workspace.leaveUnseenMessagesUnreadPreferenceConfirmed=true` is set after manually enabling Slack's leave-unseen-messages-unread preference. This is best-effort, not a guarantee.
- `sphinx_send_message` — conditional live-send/proposal tool, registered only when the manual-send confirmation service and `SEND_MESSAGES` capability are available. It sends immediately only when the exact resolved destination matches the configured outbound allowlist; a valid non-empty policy with a non-matching destination can instead create a `PENDING_REVIEW` proposal. Empty or malformed policies deny the operation. A current explicit operator instruction for the exact workspace, destination and body is still required; an allowlist is a technical gate, not permission. Exact thread replies are supported through the already-open global Threads view; Group DMs are rejected.
- `sphinx_prepare_manual_send` — conditional, proposal-only tool for a non-allowlisted exact workspace-scoped destination and body. It never sends or confirms; the Desktop Inbox owns Confirm/Cancel. A destination already covered by the allowlist must use `sphinx_send_message` and returns `DESTINATION_ALREADY_ALLOWLISTED` from this prepare-only tool.
- `sphinx_modify_emoji_reaction` — conditional ADD/REMOVE operation for one exact workspace, conversation and message. When the exact destination matches the outbound allowlist, the MCP call executes directly without Desktop Confirm. The connector rechecks allowlist authorization, exact target identity and positive READ state immediately before the UI action; it does not navigate to another conversation. Complete evidence-backed selectors are required; the capability is unavailable by default when they are absent. Live Slack mutation remains NOT RUN / NOT VERIFIED.

Only `sphinx_threads_view` is a passive, read-only browser operation: it inspects the already-open Threads view without creating a session, navigating, opening entries, scrolling, marking read, advancing the watcher cursor or invoking Manul. `sphinx_recent_messages`, `sphinx_conversation_history` and `sphinx_resolve_destination` default to a live Playwright refresh; they may navigate between conversations and affect read state. The scanner blocks a conversation switch unless it has positive READ evidence and `workspace.leaveUnseenMessagesUnreadPreferenceConfirmed=true`; Slack's leave-unseen preference is best-effort, not a guarantee. Set `refresh=false` to use cached data without scanning, accepting that it may be stale or unavailable. The explicit Threads navigation tool has its own potentially destructive/non-idempotent annotation and the same best-effort warning. These scans share the watcher's Playwright profile lock but bypass `SlackIntakeService`: they do not call Manul, create Todo tasks, or advance the watcher's durable cursor. Freshness and last successful scan time accompany message pages. The user-facing read omits obvious @here FYI/announcement broadcasts; the background intake still forwards @here candidates to Manul for its existing assessment. Thread context is returned as a reply list when its selectors are configured; a present empty list means the thread was inspected and had no replies, while null means context was unavailable. The current DOM integration exposes group-level READ/UNREAD for the global Threads view using the operator-validated Unread divider; this does not establish per-message unread filtering or edit/delete markers, so `unreadOnly=true` still returns typed `UNSUPPORTED_CAPABILITY` and `mutationStateAvailable` remains null. The global Threads navigation action is implemented, but live Slack target-label confirmation remains pending. Global navigation unread state remains `UNKNOWN`. Bold root links and heavy sender names are never used as read/unread evidence. History is bounded to the messages currently exposed by the configured Slack DOM; this is not yet a guarantee of exhaustive older virtualized history. Recipient candidates are drawn from observed messages/conversations, not a full Slack directory scan.

Automatic Slack messages and replies are separate opt-in capabilities and do not enable the manual MCP SEND tool. Set the relevant nested switch under `sphinx.json` at `outbound.automation`; both defaults are `false`. Every automated operation still requires a valid non-empty `workspace.security.outboundAllowlistRegex`, durable audit/denial notification sinks, and persistent rate-limit, idempotency and echo-loop guardrails. The operator can set `sphinx.json` `outbound.automation.emergencyDisable=true` to disable both automation types. The app fixes the destination to the triggering message's current conversation; Manul's optional `suggestedReply` / `suggestedMessage` output contains text only. Replies are eligible only in 1:1 DMs, and proactive messages only in the current 1:1 DM or channel; group DMs and thread replies are not sent. These switches remain off in the example config.

Manual Slack sending remains **disabled by default**. Enabling `SEND_MESSAGES` requires a reviewed change to the repository-owned implementation profile, a valid non-empty workspace-scoped allowlist, and the complete capture-backed selector profile. The MCP tool `sphinx_send_message` performs a single direct send for an allowlisted exact destination, or creates a `PENDING_REVIEW` proposal for an eligible non-allowlisted destination. Only the proposal path uses Desktop Confirm; direct allowlisted sends require a separate current operator instruction for the exact workspace, destination and body before the agent calls the tool. `sphinx_prepare_manual_send` is proposal-only and rejects destinations already covered by the allowlist. Channel and 1:1 DM sends require the exact destination and body; thread replies additionally require the repository-owned `threadRepliesEnabled` capability, the exact thread root and a verified latest-reply baseline in the already-open global Threads view. Group DMs are unsupported. The sender refuses pre-existing drafts, rechecks the destination and exact body immediately before a single click, records durable audit evidence, and never retries an ambiguous outcome. The repository-owned provider resource keeps sending disabled by default, and the workspace example keeps the allowlist empty. See [the operations runbook](docs/operations-runbook.md#local-mcp-host-configuration) for the security boundary and configuration.

## Module layout

| Module | Responsibility |
| --- | --- |
| core:domain | Normalized messages, conversations, Inbox state |
| core:application | Inbox and intake ports/use cases |
| connectors:slack | Playwright browser collector, DOM selector profile, normalized read connector, pagination and recipient resolution |
| infrastructure:sqlite | Inbox persistence and source-message deduplication |
| infrastructure:logging | Append-only local intake and fallback log |
| infrastructure:mcp | Unauthenticated loopback-only MCP Streamable HTTP host with DNS-rebinding/Host/Origin checks |
| infrastructure:manul | Restricted Manul Todo Local process adapter |
| app:desktop | Compose Desktop UI and runtime assembly |

## Requirements and setup

- JDK 21
- Gradle 9.7.0 (the version pinned by repository CI)
- Playwright Chromium browser
- Manul installed and available through a login Zsh session
- Manul configured with automation.agentRuntime=opencode
- Todo Desktop Local MCP available to Manul's OpenCode runtime for task creation

Initialize Sphinx from the repository root with the installer:

```bash
./install.sh
```

The installer creates two files: app/service settings from `config/sphinx.example.json` at `~/.config/sphinx/sphinx.json`, and workspace-specific settings from `config/sphinx.workspace.example.json` at `~/.config/sphinx/workspace.json`. Runtime state (Inbox DB, logs, browser profile and cursor) remains at `~/.local/share/sphinx`. On Windows Git Bash, both config files live under `%LOCALAPPDATA%\Sphinx`.

The installer is safe to re-run: it preserves both files. On Linux/WSL it recovers the legacy `~/.local/share/sphinx/sphinx.json` when needed. When it finds the old combined schema, it migrates workspace/intake/security data into `workspace.json`, backs up the old source and prunes the old Slack section while retaining MCP, Manul and automation settings. Use `./install.sh --skip-browser` to skip Chromium installation, or `./install.sh --mock` to use `config/sphinx.workspace.mock.json` for local demos and E2E tests.

Fill in `workspace.name`, `workspace.url`, `workspace.id` and `workspace.currentUserId` in `workspace.json`. Never put selectors, polling values, capability flags or interaction strategies in this file: those belong to the versioned implementation resource and are validated/tested with the source.

The first run opens Chromium with a separate persistent profile. Sign in manually. No existing Chrome profile or Slack cookie store is reused.

Run:

```bash
gradle :app:desktop:run
```

The desktop app refreshes the Inbox periodically. The detailed recovery log is stored at:

- Windows: %LOCALAPPDATA%\Sphinx\logs\slack-intake.jsonl
- Linux/WSL: ~/.local/share/sphinx/logs/slack-intake.jsonl

## Known limitations and live-validation boundary

- The sanitized offline corpus contains 110 captured DOM states, with a redacted navigation graph. Parser acceptance selects 85 complete message DOM nodes from 30 message-bearing states and feeds deterministic synthetic values through the production parser. The corpus preserves structural hooks for offline regression; it is not a live workspace crawl or a visually faithful/interactive Slack clone.
- The latest sanitized workspace navigation graph records 36 discovered view nodes and 142 edges; the source capture visited 34/36 nodes. This is partial navigation evidence, not proof of complete live workspace coverage or message-history completeness. The operator waived full live crawl/Threads confirmation as a 1.0.0 release gate; live coverage is **NOT VERIFIED**, not PASS. Follow-up validation may be performed after release.
- The live passive Threads re-check was BLOCKED because no already-running Sphinx MCP listener/session was available. No session was started and no Slack state was changed. The operator waived this live confirmation for 1.0.0; it remains **NOT VERIFIED** and may be revisited after release. Global navigation unread and per-message unread remain UNKNOWN; only group-level READ/UNREAD is returned where explicit in-list markers and completeness boundaries prove it.
- Reads and history are bounded to the messages currently exposed by the configured Slack DOM. This is not exhaustive older virtualized history or a complete workspace directory. Binary attachments are not downloaded by default.
- On first observation of each conversation, existing history is baselined rather than sent to Manul. Later messages are cursor-tracked. Messages that disappear from Slack's loaded DOM before a scan cannot be recovered by this UI-only collector.
- Automatic replies and proactive messages remain disabled in the checked-in app config; manual sending remains disabled in the provider resource; the workspace example keeps its allowlist empty. All outbound capabilities require the shared allowlist, durable audit/denial handling and a complete capture-backed selector profile. No live Slack send is part of 1.0 acceptance.
- SQLite and the detailed JSONL intake log store message content in plaintext. Local permissions are restricted where supported, but encryption at rest and an automatic retention/deletion policy are not implemented. The operator accepts this for 1.0.0 only when Sphinx is used with **non-sensitive data**. Do not collect or enter confidential, regulated, personal, customer or otherwise sensitive workplace content.

## Local data and privacy

The Inbox database and JSONL log contain message bodies and discussion context in plaintext. POSIX permissions are restricted where supported; Windows relies on the user's application-data directory ACLs. There is no database/log encryption or automatic retention/deletion yet. The 1.0.0 release policy permits use only with non-sensitive data; do not collect confidential, regulated, personal, customer or otherwise sensitive workplace content.

See [docs/operations-runbook.md](docs/operations-runbook.md) for setup, recovery and troubleshooting, plus docs/architecture.md, docs/roadmap.md, and SECURITY.md.

## Slack MCP workflows

See [Slack MCP workflows](docs/slack-mcp-workflows.md) for recent messages, conversation history, exact message-permalink lookup, passive unread conversation discovery, global Threads, and the guarded channel/user send workflow.

## Slack READ/UNREAD evidence capture

To collect sanitized evidence from the real Slack global Threads view without opening entries or changing read state, run `gradle :connectors:slack:captureSlackReadStateEvidence`. Follow the terminal prompts and annotate only states you independently know; otherwise leave them `UNKNOWN`. See [the READ/UNREAD evidence capture guide](docs/slack-read-state-evidence-capture.md) for the exact steps and output location.

## Live Slack E2E acceptance (Manul)

PR [#396](https://github.com/mariuszmarzec/sphinx/pull/396) added a live runner backed by the shared `SlackApplicationApi`: MCP handlers and the runner use the same application facade. Manul can invoke this runner on the Sphinx Lab machine, but the runner itself does not start the MCP host, watcher, Manul intake adapter or an LLM. It uses the authenticated Sphinx Playwright runtime profile and writes per-scenario PASS/FAIL/BLOCKED results plus JUnit XML.

Use only the synthetic Sphinx Lab workspace (`T0CJ373PAR1`), never a personal or production workspace. Before starting, follow [the live Slack E2E runbook](docs/live-slack-e2e-runbook.md): prove the authenticated runtime profile is not owned by another process, verify the previous worker is stopped, and ensure the normal Sphinx Desktop/watcher is not using the same profile. Do not copy, reset or inspect browser storage or credentials.

Run the default live read-only acceptance with just the config path:

```bash
bash scripts/test-slack-e2e.sh live \
  -PslackLiveE2EConfig="$HOME/.config/sphinx/workspace.json"
```

The runner reads `workspace.id` from that file and defaults to
`resolve-user,recent,threads-view,read-state`. For `resolve-user`, it searches the configured
`workspace.currentUserId` and asserts that same canonical User ID. If the config has no current user,
the default suite safely omits `resolve-user` and runs the other three read-only checks. You can
override these defaults with `-PslackLiveE2EWorkspaceId`, `-PslackLiveE2EScenario`,
`-PslackLiveE2EUserQuery` and `-PslackLiveE2EExpectedUserId`.

Refresh-capable reads are subject to the positive READ and leave-unseen gates. A missing selector, UNKNOWN/UNREAD state, workspace mismatch or profile-ownership uncertainty is BLOCKED, not PASS. Do not open unread conversations or change read state to manufacture evidence.

The `send-user`, `send`, `thread-reply`, `reaction` and `navigate-threads` scenarios are not part of this default read-only run. Each live write or explicit navigation requires a separate, current approval for the exact workspace, destination/conversation, target message and exact body or emoji/action; a configured allowlist or earlier approval is not continuing authorization. Never retry an ambiguous mutation.

Run the deterministic fixture suite separately with `bash scripts/test-slack-e2e.sh offline`. Offline success does not replace live results. Record the Manul task link, exact checkout SHA, per-scenario outcomes and JUnit/evidence paths here only after they are verified.

**Current live run:** Manul request [#398](https://github.com/mariuszmarzec/sphinx/issues/398) — pending execution report. No live PASS is claimed until Manul posts the runner output and the exact scenario results are independently checked.
