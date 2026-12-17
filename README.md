# Sphinx

**Version:** 1.0.0 release candidate (not yet published). See [CHANGELOG.md](CHANGELOG.md) for the release baseline and limitations.

Sphinx is a local-first Slack communication triage assistant built with Kotlin/JVM and Compose Desktop.

**Slack collection is Playwright-only.** Sphinx reads the visible Slack web application in a dedicated persistent browser profile. It does not use Slack Web API, Events API, Socket Mode, OAuth tokens, or bot tokens.

## Version and release status

The Gradle project version is `1.0.0`. The release is being prepared; no `v1.0.0` tag or GitHub Release has been published yet. Track acceptance decisions and publication in [issue #266](https://github.com/mariuszmarzec/sphinx/issues/266).

## Quick install and run (Linux / WSL)

Requirements: Git access to this private repository, JDK 21+, Gradle 9.7+, Python 3 and OpenSSL. The installer installs the dedicated Playwright Chromium profile, creates the user config and MCP token, enables the local MCP host, and registers the `sphinx` command.

Fresh install — paste this as one command:

```bash
git clone git@github.com:mariuszmarzec/sphinx.git "$HOME/.local/opt/sphinx" && "$HOME/.local/opt/sphinx/install.sh"
```

Open a new terminal (or run `source ~/.zshrc` once). Start Desktop and MCP together with:

```bash
sphinx
```

The same command can be run as `sphinx run`. Use `sphinx update` to fast-forward a clean checkout from `origin/main` (it refuses local modifications or diverged history), and `sphinx doctor` to check Java, Gradle, config and the local token. From an existing checkout, rerun setup with `./install.sh`; the installer preserves workspace settings and tokens while enabling MCP. Pass `--no-mcp` only when the local MCP host should remain disabled.

The MCP host is part of the Desktop process, not a separate service. Its default endpoint is `http://127.0.0.1:38700/mcp`; configure an MCP client with Streamable HTTP and the `Authorization: Bearer` header using the token stored in `~/.config/sphinx/mcp-token`. The token value is never printed by the installer.

Before live collection, edit `~/.config/sphinx/sphinx.json`: set the actual Slack workspace name, URL, workspace ID and member ID, and verify DOM selectors against that workspace. The sample selector values are not guaranteed to match a live Slack UI. On first browser launch, sign in manually in Sphinx's dedicated Chromium window. The first observation establishes a baseline and does not forward old messages to Manul.


## Prebuilt Desktop release package

The Sphinx 1.0.0 release workflow publishes a portable **Linux x86_64** Desktop app-image archive with a SHA-256 checksum. After release, download `Sphinx-v1.0.0-linux-x86_64.tar.gz` from [GitHub Releases](https://github.com/mariuszmarzec/sphinx/releases/tag/v1.0.0), verify it with `sha256sum -c SHA256SUMS`, extract it, and run `./bin/desktop`. The archive bundles its runtime and does not require the source-install JDK/Gradle toolchain. The 1.0.0 workflow does not publish prebuilt Windows or macOS binaries; source-install instructions above remain separate.

## Release 1.0 scope

The planned 1.0 release boundary is frozen: local-first Slack triage through the visible Slack web UI, the durable Inbox/watcher, Manul/Todo handoff, the local MCP server, and guarded outbound capabilities that remain disabled by default. Teams, reactions, exhaustive historical crawling, and unbounded browser automation are outside 1.0. See [the release scope and acceptance gates](docs/sphinx-1.0-scope.md).

## What the first intake path does

1. Playwright opens Slack in a separate Chromium profile. You sign in manually in that browser.
2. A configurable DOM reader scans conversation navigation and rendered messages. DOM selectors are supplied by local config; they are not guessed or claimed to be verified before real UI inspection.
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

Both require a matching, non-empty shared `outbound.allowlistRegex`, durable audit and denial-notification sinks, a complete capture-backed Playwright composer/send/peer selector profile, and persistent atomic guardrails. The default guardrails are 5 sends per destination per 60 seconds, 3 per conversation per 60 seconds, a 5-minute idempotency window and a 10-minute inbound/outbound echo-correlation window. Set `outbound.automation.emergencyDisable=true` to deny both automation types. Configuration is loaded at desktop runtime startup; restart Sphinx after changing these settings.

Group DMs and thread sends are not supported. `slack.sendMessagesEnabled` is a separate switch for manual sends; it does not enable or disable the automatic-reply/message switches. The checked-in example keeps both automatic switches `false`, manual sending `false`, and the shared allowlist empty.

### Manual send with desktop confirmation

`sphinx_prepare_manual_send` creates a short-lived `PENDING_REVIEW` proposal only. It never sends or exposes the UI-only confirmation ID; only the Sphinx desktop Inbox Confirm action can consume that single-use approval. Manual sending requires `slack.sendMessagesEnabled=true`, the shared non-empty allowlist and the complete capture-backed selector profile. It is limited to the already-open exact channel or 1:1 DM; group DMs and thread replies are rejected. The automatic-send switches do not enable this manual path.

### Canonical allowlist addresses

The shared policy matches the full canonical address, not a display name: `slack://<workspace-id>/user/<user-id>` or `slack://<workspace-id>/channel/<channel-id>`. Rules use RE2/J regular expressions and must match the entire address. These examples use **illustrative IDs only**; replace them with exact IDs from the approved test workspace:

```json
{
  "allowlistRegex": [
    "^slack://T0123456789/user/U0123456789$",
    "^slack://T0123456789/channel/C0123456789$"
  ]
}
```

Prefer exact recipient/channel rules. An empty or invalid ruleset denies every send. Do not use a broad workspace-wide expression for production. The checked-in `config/sphinx.example.json` intentionally keeps `allowlistRegex` empty; the illustrative rules above are not a recommended production configuration.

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

The local MCP Streamable HTTP host was introduced in [PR #48](https://github.com/mariuszmarzec/sphinx/pull/48). It can be enabled independently of Slack collection by adding `mcp.enabled=true` to `sphinx.json`. It binds only to `127.0.0.1` and requires `SPHINX_MCP_AUTH_TOKEN` (minimum 32 printable ASCII characters) in the process environment. The bearer token is not stored in configuration.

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

The Slack provider currently exposes six MCP tools: three refresh-capable browser-scan tools, one passive Threads-view reader, one policy-gated browser-navigation action, and one manual-send proposal tool whose destination refresh can also scan the browser:

- `sphinx_recent_messages` — incoming 1:1/group DMs, direct mentions and actionable @here requests for the configured operator, with `since`, page size, opaque cursor, provider/conversation filters and optional refresh. The default refresh scans Slack through Playwright and may navigate between conversations; that can affect read state. Navigation requires positive READ evidence and `slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true` (best-effort only). `refresh=false` uses cached data without a new scan.
- `sphinx_conversation_history` — bounded history pages with stable older/newer cursors and normalized root/reply references. `includeThreadContext=true` by default returns normalized replies; it returns typed `UNSUPPORTED_CAPABILITY` when thread selectors are not configured. Set it to `false` for history without thread context. Its default refresh uses the same browser scan and read-state gate as recent messages; `refresh=false` uses cached data.
- `sphinx_resolve_destination` — workspace-scoped user/channel lookup returning all matching candidates; ambiguous names are never selected automatically. Its default refresh uses the browser scan and may navigate between positively READ conversations under the explicit preference gate; `refresh=false` avoids a new scan.
- `sphinx_threads_view` — reads the currently open global Threads view selected from Slack's left sidebar, returning visible thread roots and their latest rendered replies. The operator must first open Threads manually in the dedicated Sphinx browser or call the separate `sphinx_navigate_threads_view` action; this reader itself never navigates, clicks, scrolls, opens entries, marks read, advances the watcher cursor or invokes Manul. Per-thread state is `UNREAD` when an explicit unread divider is scoped to that thread group, even if other group fields are partial. `READ` requires a latest visible reply, a matching composer boundary confirming the thread group is complete, no group-scoped divider, and at least one explicit unread marker observed in the same selected Threads list. All other cases remain `UNKNOWN`, including marker-less lists and partial groups without a matching boundary. The global navigation item's unread state remains `UNKNOWN`.
- `sphinx_navigate_threads_view` — explicitly navigates to the global Threads destination. MCP annotations mark this as potentially destructive and non-idempotent because a browser click may affect Slack read state. It checks semantic `tab` elements only inside the app-shell `tablist`, and top-level `treeitem` elements only inside the workspace sidebar tree. `aria-label`, `title` and visible text are independent candidate signals. A single exact label match can be clicked; partial matches are reported without clicking, and duplicate/competing candidates are ambiguous. The tool confirms a visible Threads view marker and same-workspace identity after the click. **The click is blocked by default**; set `slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true` only after manually enabling Slack's leave-unseen-messages-unread preference. This opt-in is a safety measure, not a guarantee that every Slack UI path preserves read state. The tool never opens thread rows, scrolls, advances the watcher cursor or invokes Manul.
- `sphinx_prepare_manual_send` — creates a short-lived `PENDING_REVIEW` proposal for an exact workspace-scoped user/channel ID and exact body. It never sends, never returns the UI-only confirmation ID, and has no MCP confirm action. Destination resolution refreshes the browser-backed conversation list and can navigate under the same READ-state/preference gate, so this proposal tool is not classified as read-only. The desktop Inbox shows the proposal and owns Confirm/Cancel.

Only `sphinx_threads_view` is a passive, read-only browser operation: it inspects the already-open Threads view without creating a session, navigating, opening entries, scrolling, marking read, advancing the watcher cursor or invoking Manul. `sphinx_recent_messages`, `sphinx_conversation_history` and `sphinx_resolve_destination` default to a live Playwright refresh; they may navigate between conversations and affect read state. The scanner blocks a conversation switch unless it has positive READ evidence and `slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true`; Slack's leave-unseen preference is best-effort, not a guarantee. Set `refresh=false` to use cached data without scanning, accepting that it may be stale or unavailable. The explicit Threads navigation tool has its own potentially destructive/non-idempotent annotation and the same best-effort warning. These scans share the watcher's Playwright profile lock but bypass `SlackIntakeService`: they do not call Manul, create Todo tasks, or advance the watcher's durable cursor. Freshness and last successful scan time accompany message pages. The personal read omits obvious @here FYI/announcement broadcasts; the background intake still forwards @here candidates to Manul for its existing assessment. Thread context is returned as a reply list when its selectors are configured; a present empty list means the thread was inspected and had no replies, while null means context was unavailable. The current DOM integration exposes group-level READ/UNREAD for the global Threads view using the operator-validated Unread divider; this does not establish per-message unread filtering or edit/delete markers, so `unreadOnly=true` still returns typed `UNSUPPORTED_CAPABILITY` and `mutationStateAvailable` remains null. The global Threads navigation action is implemented, but live Slack target-label confirmation remains pending. Global navigation unread state remains `UNKNOWN`. Bold root links and heavy sender names are never used as read/unread evidence. History is bounded to the messages currently exposed by the configured Slack DOM; this is not yet a guarantee of exhaustive older virtualized history. Recipient candidates are drawn from observed messages/conversations, not a full Slack directory scan.

Automatic Slack messages and replies are separate opt-in capabilities and do not enable the manual MCP SEND tool. Set the relevant nested switch under `outbound.automation`; both defaults are `false`. Every automated operation still requires a valid non-empty shared `outbound.allowlistRegex`, durable audit/denial notification sinks, and persistent rate-limit, idempotency and echo-loop guardrails. The operator can set `outbound.automation.emergencyDisable=true` to disable both automation types. The app fixes the destination to the triggering message's current conversation; Manul's optional `suggestedReply` / `suggestedMessage` output contains text only. Replies are eligible only in 1:1 DMs, and proactive messages only in the current 1:1 DM or channel; group DMs and thread replies are not sent. These switches remain off in the example config.

Manual Slack sending is an optional, operator-confirmed UI capability and remains **disabled by default**. The `sphinx_prepare_manual_send` MCP tool only creates a short-lived `PENDING_REVIEW` proposal and never sends, exposes the UI-only confirmation ID or confirms a message. Its destination-resolution refresh can still navigate the browser under the observation safety gate. The desktop Inbox owns the one-time Confirm/Cancel action. Enabling the Slack `SEND_MESSAGES` capability additionally requires `slack.sendMessagesEnabled=true`, a valid non-empty `outbound.allowlistRegex`, and the complete captured composer, send-control and DM-peer selector profile. The sender is restricted to the already-open exact channel or 1:1 DM; group DMs and thread replies are not supported. It refuses a pre-existing draft, rechecks the destination, exact body, button enabled state and allowlist immediately before one send click, and never retries an ambiguous result. The example config intentionally keeps the feature off with an empty allowlist. Do not enable it until the offline Gradle tests and one deliberately approved isolated Sphinx Lab send verification pass. See [the operations runbook](docs/operations-runbook.md#local-mcp-host-configuration) for the security boundary and configuration.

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
- Gradle 9.7.0 (the version pinned by repository CI)
- Playwright Chromium browser
- Manul installed and available through a login Zsh session
- Manul configured with automation.agentRuntime=opencode
- Todo Desktop Local MCP available to Manul's OpenCode runtime for task creation

Initialize Sphinx from the repository root with the installer:

```bash
./install.sh
```

The installer creates the user config from `config/sphinx.example.json`, creates a persistent MCP token, configures token loading in `~/.zshrc` or `~/.bashrc` when applicable, creates the runtime data directory, and installs Playwright Chromium. On Linux/WSL, the config is stored at `~/.config/sphinx/sphinx.json` and runtime state (Inbox DB, logs, browser profile and cursor) at `~/.local/share/sphinx`. On Windows, run it from Git Bash; it uses `%LOCALAPPDATA%\Sphinx`.

The installer is safe to re-run: it never overwrites an existing config or rotates an existing MCP token. On Linux/WSL it moves the legacy `~/.local/share/sphinx/sphinx.json` only when the new config does not exist. Use `./install.sh --skip-browser` to initialize configuration without the Chromium download. Use `./install.sh --mock` for the synthetic no-Slack configuration in `config/sphinx.mock.json`; it is intended for local demos and E2E tests only.

Fill in workspaceName, workspaceUrl, and currentUserId. Selector values in the example are intentionally placeholders. Inspect a real Slack UI and replace them with selectors/attributes from that DOM before launching the watcher. Sphinx refuses to start when selector placeholders remain.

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
- Automatic replies, proactive messages and manual sending are separate guarded capabilities and remain off in the checked-in example configuration. They require a non-empty shared allowlist, durable audit/denial handling and a complete capture-backed selector profile. No live Slack send is part of 1.0 acceptance.
- SQLite and the detailed JSONL intake log store message content in plaintext. Local permissions are restricted where supported, but encryption at rest and an automatic retention/deletion policy are not implemented. The operator accepts this for 1.0.0 only when Sphinx is used with **non-sensitive data**. Do not collect or enter confidential, regulated, personal, customer or otherwise sensitive workplace content.

## Local data and privacy

The Inbox database and JSONL log contain message bodies and discussion context in plaintext. POSIX permissions are restricted where supported; Windows relies on the user's application-data directory ACLs. There is no database/log encryption or automatic retention/deletion yet. The 1.0.0 release policy permits use only with non-sensitive data; do not collect confidential, regulated, personal, customer or otherwise sensitive workplace content.

See [docs/operations-runbook.md](docs/operations-runbook.md) for setup, recovery and troubleshooting, plus docs/architecture.md, docs/roadmap.md, and SECURITY.md.

## Slack MCP workflows

See [Slack MCP workflows](docs/slack-mcp-workflows.md) for recent messages, conversation history, exact message-permalink lookup, passive unread conversation discovery, global Threads, and the guarded channel/user send workflow.

## Slack READ/UNREAD evidence capture

To collect sanitized evidence from the real Slack global Threads view without opening entries or changing read state, run `gradle :connectors:slack:captureSlackReadStateEvidence`. Follow the terminal prompts and annotate only states you independently know; otherwise leave them `UNKNOWN`. See [the READ/UNREAD evidence capture guide](docs/slack-read-state-evidence-capture.md) for the exact steps and output location.
