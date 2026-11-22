# Sphinx

Sphinx is a local-first Slack communication triage assistant built with Kotlin/JVM and Compose Desktop.

**Slack collection is Playwright-only.** Sphinx reads the visible Slack web application in a dedicated persistent browser profile. It does not use Slack Web API, Events API, Socket Mode, OAuth tokens, or bot tokens.

## What the first intake path does

1. Playwright opens Slack in a separate Chromium profile. You sign in manually in that browser.
2. A configurable DOM reader scans conversation navigation and rendered messages. DOM selectors are supplied by local config; they are not guessed or claimed to be verified before real UI inspection.
3. A persistent per-conversation cursor establishes a baseline on first observation, then detects messages new since Sphinx started. Cursors survive restarts.
4. Incoming 1:1 DMs and group DMs are candidates automatically. Channel messages are candidates when the configured Slack user ID is mentioned. @here is also forwarded as a candidate.
5. Sphinx saves the normalized message to SQLite and appends the full event context to a local JSONL log before calling Manul.
6. Manul receives workspace, conversation, author, timestamps, message text, permalink, mention IDs, available thread context and attachment links.
7. With OpenCode and Manul's Todo Local MCP available, a dedicated Manul Slack-intake agent creates one review task and a child task containing a proposed reply. For @here, Manul decides whether the message actually expects every notified person to contribute.
8. If Todo Local is unavailable, Manul cannot start, or the action fails, the event remains in SQLite and the JSONL log records the fallback result.

Sphinx never sends a Slack message. Reply generation/task creation and any future send capability remain separate.

## Automated Slack UI inventory (Sphinx Lab)

The one-command UI inventory collector uses a dedicated headed Chromium profile and the existing Playwright dependency. It does not reuse Chrome, Sphinx's runtime profile or Manul's browser state.

~~~bash
gradle :connectors:slack:installSlackBrowser
gradle :connectors:slack:captureSlackUiInventory \
  -PslackWorkspaceUrl=https://sphinx-lab.slack.com \
  -PslackWorkspaceId=T0CJ373PAR1
~~~

On first run, sign in interactively in the opened Chromium window using Google or Slack's email sign-in flow. Return to the terminal and type READY, then CAPTURE. Review the visible route list; type NAVIGATE to let the tool visit discovered channel/DM routes, skipping routes with a detected unread marker. Then type SCROLL to allow at most two bounded scroll steps in each main history panel; this helps sample virtualized history structure without exporting message text. Declining SCROLL keeps capture to the initially rendered viewport. Slack may still update read state when a conversation is opened or scrolled, so use this only in the disposable Sphinx Lab workspace.

The output defaults to %LOCALAPPDATA%/Sphinx/slack-ui-inventory on Windows or ~/.local/share/sphinx/slack-ui-inventory on Linux/WSL. The persistent browser profile is stored separately in slack-ui-inventory-profile. Override paths with -PslackInventoryOutput=... and -PslackInventoryProfile=...; set -PslackInventoryMaxConversations=40 to bound route navigation. Add -PslackInventoryPreview=true to write the workspace-shell snapshot and a dry-run route manifest without navigating through conversations.

Snapshots contain structural metadata only: element tags, roles, safe structural data-qa/data-testid tokens, selected ARIA state, allowlisted attribute names and strictly validated Slack IDs/timestamps/permalink paths, generic categories for recognized controls, same-workspace route paths and scroll-container dimensions. Schema v3 additionally captures a message sender ID only when it matches the Slack user-ID pattern, plus a small fixed allowlist of conversation-kind and stringify-type enum values. The collector does not read/export message bodies, arbitrary element text, input values, user names, email addresses, cookies, local/session storage, auth headers or tokens. It does not submit forms or send/edit/delete/react to messages. Conversation routes are discovered from both visible Slack links and the current non-anchor sidebar rows (`data-qa=channel-sidebar-channel`). Sidebar rows are opened only after the operator confirms `NAVIGATE`; rows with an unread marker or a badge are skipped conservatively. The collector records only the resulting same-workspace route IDs, never the row labels or message content. Hidden or inaccessible views are reported as unavailable rather than guessed. See [the sanitized Sphinx Lab DOM evidence](docs/slack-lab-dom-evidence.md) for observed structural selectors and the remaining verification gaps.

Inspect manifest.json and all snapshots before sharing. Upload only the sanitized JSON files; never upload the browser profile directory. Mock snapshots are not live E2E verification and do not substitute for real DOM evidence.

## Local MCP host

The local MCP Streamable HTTP host was introduced in [PR #48](https://github.com/mariuszmarzec/sphinx/pull/48). It can be enabled independently of Slack collection by adding `mcp.enabled=true` to `sphinx.json`. It binds only to `127.0.0.1` and requires `SPHINX_MCP_AUTH_TOKEN` (minimum 32 printable ASCII characters) in the process environment. The bearer token is not stored in configuration.

Default example settings:

```json
{
  "mcp": {
    "enabled": false,
    "port": 38765,
    "endpointPath": "/mcp",
    "maxSessions": 128,
    "sessionIdleTimeoutMillis": 1800000,
    "maxRequestBodySize": 1048576,
    "providers": ["slack"]
  }
}
```

The `mcp.providers` array selects zero or more provider module IDs. The desktop runtime supplies the built-in `slack` provider; additional modules can be discovered through Java `ServiceLoader` using `META-INF/services/dev.mariusz.sphinx.mcp.McpProviderModule`. Provider-specific dependencies and tool registration stay inside each module, not in the MCP host. Providers start once per host, stop in reverse order, and publish only a safe status (`STOPPED`, `STARTING`, `READY`, `DEGRADED`, `FAILED`) plus a stable failure category. A failed/missing provider is isolated: its tools are omitted, but other ready providers and the local host remain available. The Inbox displays each configured provider's ID/state without session data or arbitrary error messages.

The Slack provider currently exposes four read-only tools:

- `sphinx_recent_messages` — incoming 1:1/group DMs, direct mentions and actionable @here requests for the configured operator, with `since`, page size, opaque cursor, provider/conversation filters and optional refresh.
- `sphinx_conversation_history` — bounded history pages with stable older/newer cursors and normalized root/reply references. `includeThreadContext=true` by default returns normalized replies; it returns typed `UNSUPPORTED_CAPABILITY` when thread selectors are not configured. Set it to `false` for history without thread context.
- `sphinx_resolve_destination` — workspace-scoped user/channel lookup returning all matching candidates; ambiguous names are never selected automatically.
- `sphinx_threads_view` — reads the currently open global Threads view selected from Slack's left sidebar, returning visible thread roots and their latest rendered replies. The operator must open Threads manually in the dedicated Sphinx browser first; the tool does not navigate, click, scroll, open entries, mark read, advance the watcher cursor or invoke Manul. Unread states currently remain `UNKNOWN` until a verified read/unread signal is captured.

All four tools are read-only. An MCP refresh shares the watcher's Playwright profile lock but bypasses `SlackIntakeService`: it does not call Manul, create Todo tasks, or advance the watcher's durable cursor. Freshness and last successful scan time accompany message pages. The personal read omits obvious @here FYI/announcement broadcasts; the background intake still forwards @here candidates to Manul for its existing assessment. Thread context is returned as a reply list when its selectors are configured; a present empty list means the thread was inspected and had no replies, while null means context was unavailable. The current DOM integration does not yet expose validated per-message unread state or edit/delete markers, so `unreadOnly=true` returns typed `UNSUPPORTED_CAPABILITY` and `mutationStateAvailable` remains null rather than pretending those states were inspected. The global Threads view reader also leaves navigation and per-entry unread state as `UNKNOWN`; bold root links and heavy sender names in the captured sample were not a verified read/unread pair. History is bounded to the messages currently exposed by the configured Slack DOM; this is not yet a guarantee of exhaustive older virtualized history. Recipient candidates are drawn from observed messages/conversations, not a full Slack directory scan.

There is deliberately no MCP send tool in this release. Manual sending remains a separate requirement and still requires the explicit Sphinx UI confirmation flow. See [the operations runbook](docs/operations-runbook.md#local-mcp-host-configuration) for token setup and operational safeguards.

## Module layout

| Module | Responsibility |
| --- | --- |
| core:domain | Normalized messages, conversations, Inbox state |
| core:application | Inbox and intake ports/use cases |
| connectors:slack | Playwright browser collector, DOM selector profile, normalized read connector, pagination and recipient resolution |
| infrastructure:sqlite | Inbox persistence and source-message deduplication |
| infrastructure:logging | Append-only local intake and fallback log |
| infrastructure:mcp | Authenticated loopback-only MCP Streamable HTTP host |
| infrastructure:manul | Restricted Manul Todo Local process adapter |
| app:desktop | Compose Desktop UI and runtime assembly |

## Requirements and setup

- JDK 21
- Gradle 9.7.0
- Playwright Chromium browser
- Manul installed and available through a login Zsh session
- Manul configured with automation.agentRuntime=opencode
- Todo Desktop Local MCP available to Manul's OpenCode runtime for task creation

Install the Playwright browser once:

```bash
gradle :connectors:slack:installSlackBrowser
```

For a synthetic no-Slack run, copy `config/sphinx.mock.json` to the application data directory as `sphinx.json`. It points the same Playwright collector at the checked-in mock HTML fixture, uses synthetic workspace/user IDs and emits the fixture history once. Keep this mode separate from a real workspace configuration; it is intended for local demos and E2E tests only.

Copy config/sphinx.example.json to the application data directory as sphinx.json:

- Windows: %LOCALAPPDATA%\Sphinx\sphinx.json
- Linux/WSL: ~/.local/share/sphinx/sphinx.json

Fill in workspaceName, workspaceUrl, and currentUserId. Selector values in the example are intentionally placeholders. Inspect a real Slack UI and replace them with selectors/attributes from that DOM before launching the watcher. Sphinx refuses to start when selector placeholders remain.

The first run opens Chromium with a separate persistent profile. Sign in manually. No existing Chrome profile or Slack cookie store is reused.

Run:

```bash
gradle :app:desktop:run
```

The desktop app refreshes the Inbox periodically. The detailed recovery log is stored at:

- Windows: %LOCALAPPDATA%\Sphinx\logs\slack-intake.jsonl
- Linux/WSL: ~/.local/share/sphinx/logs/slack-intake.jsonl

## Important limitations before the Slack Lab validation

- Slack's real DOM/selectors have not yet been inspected in a test workspace. A selector profile must be validated against a real UI before the collector can be considered operational.
- Only conversations exposed by the configured conversation-list selector and messages rendered in the DOM are scanned. Slack virtualisation, collapsed navigation groups and scroll/pagination behavior need validation in Sphinx Lab.
- Thread context is captured only when the configured thread-context selector exposes it inside the message row. Full thread-pane navigation needs UI-specific selectors and validation.
- On first observation of each conversation, existing history is baselined rather than sent to Manul. Later new messages are cursor-tracked. Messages that disappear from Slack's loaded DOM before a scan cannot be recovered by this UI-only collector.
- No automatic Slack reply sending is implemented.

## Local data and privacy

The Inbox database and JSONL log contain message bodies and discussion context in plaintext. POSIX permissions are restricted where supported; Windows relies on the user's application-data directory ACLs. There is no database/log encryption yet. Do not use the collector for sensitive company content until storage and browser-automation policies have been reviewed.

See [docs/operations-runbook.md](docs/operations-runbook.md) for setup, recovery and troubleshooting, plus docs/architecture.md, docs/roadmap.md, and SECURITY.md.
