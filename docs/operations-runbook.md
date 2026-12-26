# Operations runbook

This runbook describes the Sphinx 1.0.0 release candidate and separates offline-verified behavior from capabilities that still require isolated live Slack validation. Outbound manual and automatic sending are implemented but remain disabled by default; passing fixture tests do not authorize a live send. The operator waived full live workspace/Threads confirmation for 1.0.0; see [issue #266](https://github.com/mariuszmarzec/sphinx/issues/266). The operator accepts plaintext local storage only for non-sensitive data. Do not collect confidential, regulated, personal, customer or otherwise sensitive workplace content.

## Release status

This checkout reports project version `1.0.0`; this does not by itself mean the 1.0.0 release has been published. Verify the accepted commit, CI run, tag and GitHub Release using [issue #266](https://github.com/mariuszmarzec/sphinx/issues/266). Do not instruct users to install from a moving `main` branch when a published release asset/tag is available.

## 1. Prerequisites

- Git access to the private repository (SSH key registered with GitHub for the one-line clone command).
- Temurin JDK 21+, Gradle 9.7+, Python 3 and OpenSSL.
- Permission from the Slack workspace owner/company to use browser automation.
- A local Manul installation available from a login Zsh session; Manul must use OpenCode and have Todo Desktop Local MCP available for task creation.

Do not copy browser cookies, credentials, local database files, logs or `sphinx.json` into the repository.

## 2. First-time setup

On Linux/WSL, fresh install is one command:

```bash
git clone git@github.com:mariuszmarzec/sphinx.git "$HOME/.local/opt/sphinx" && "$HOME/.local/opt/sphinx/install.sh"
```

The installer creates the user config and persistent MCP token, enables the local MCP host, installs Playwright Chromium and registers the `sphinx` command in `~/.local/bin`. It also adds `~/.local/bin` to the active Bash/Zsh startup file. Open a new terminal (or run `source ~/.zshrc`) and start the application with one command:

```bash
sphinx
```

This starts Compose Desktop and its authenticated MCP Streamable HTTP host in the same process. Use `sphinx update` to fast-forward a clean checkout from `origin/main`; it refuses to overwrite local changes or rewrite divergent history. Use `sphinx doctor` to check Java, Gradle, config and token setup. From an existing checkout, rerun `./install.sh`; it preserves all non-MCP workspace settings and the existing token while enabling MCP. `./install.sh --no-mcp` is the explicit opt-out. `./install.sh --skip-browser` skips Chromium installation; `./install.sh --mock` selects the synthetic no-Slack config on a fresh install.

On Linux/WSL, config and token live under `~/.config/sphinx`; Inbox DB, logs, browser profile and cursor live under `~/.local/share/sphinx`. On Windows, run the installer from Git Bash; it uses `%LOCALAPPDATA%\\Sphinx`.

Before the first live run, set `slack.workspaceName`, `slack.workspaceUrl`, `slack.workspaceId` and `slack.currentUserId` in the user config. Inspect the actual Slack DOM and replace selector placeholders with verified values. Do not assume the checked-in sample selectors match live Slack. Sphinx opens its own persistent Chromium profile; sign in manually there. Do not reuse the everyday Chrome profile. The first observation of each conversation establishes a baseline; it does not forward old history to Manul. Subsequent newly observed messages are collected according to the configured trigger policy.

## Automated Slack UI inventory

For Sphinx Lab DOM reconnaissance, use the passive Playwright inventory task. It captures the one Slack view you manually leave open; it does not navigate through conversations.

Run from the Sphinx repository root:

~~~bash
# Only needed if Playwright Chromium is not installed yet:
gradle :connectors:slack:installSlackBrowser

OUT="$HOME/.local/share/sphinx/threads-evidence-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"

gradle :connectors:slack:captureSlackUiInventory \
  -PslackWorkspaceUrl=https://sphinx-lab.slack.com \
  -PslackWorkspaceId=T0CJ373PAR1 \
  -PslackInventoryOutput="$OUT"

echo "Capture output: $OUT"
ls -lh "$OUT"
~~~

The utility opens its own headed Chromium window and uses the dedicated persistent profile at `~/.local/share/sphinx/slack-ui-inventory-profile`. Sign in to Sphinx Lab if needed. When prompted, type `READY` in the terminal. The tool validates the workspace and then prompts for `CAPTURE`. Before confirming `CAPTURE`, manually select the exact top-level view to inspect (for example, the global **Threads** item in the left sidebar), ensure its content and the sidebar are visible, then return to the terminal and type `CAPTURE`.

The capture produces `manifest.json` and a sanitized `001-*.json` workspace-shell snapshot. For Threads evidence, one capture is sufficient for both the left-sidebar Threads control and visible thread rows. If an already-known read and unread row pair is visible, leave both on screen; never open a row or alter its read state to create an example. If no pair exists, capture the current view anyway and report that no pair was available.

No screenshot is required: schema v4 records DOM structure and normalized computed font weight, foreground and background colors directly, while omitting message bodies and visible user names. The collector never clicks Slack navigation or message rows, opens a thread, scrolls, replies, reacts or marks anything read. Do not expect `NAVIGATE` or `SCROLL` prompts.

Review the manifest and snapshot before sharing. Attach only those sanitized JSON files to the related GitHub issue. Never upload the dedicated browser profile, cookies, logs or private conversation screenshots.

## 3. Mock mode

For a synthetic run with no Slack account, copy `config/sphinx.mock.json` to the user configuration directory as `sphinx.json`. It uses the checked-in HTML fixture, synthetic IDs and a dedicated mock profile. Do not combine mock settings with a real workspace configuration.

## 4. Runtime data and diagnostics

Application data is stored outside the repository:

| Data | Windows | Linux/WSL |
| --- | --- | --- |
| Config | `%LOCALAPPDATA%\Sphinx\sphinx.json` | `~/.config/sphinx/sphinx.json` |
| Inbox DB | `%LOCALAPPDATA%\Sphinx\inbox.db` | `~/.local/share/sphinx/inbox.db` |
| Browser profile (default) | `%LOCALAPPDATA%\Sphinx\slack-browser-profile` | `~/.local/share/sphinx/slack-browser-profile` |
| Intake/recovery log (sensitive) | `%LOCALAPPDATA%\Sphinx\logs\slack-intake.jsonl` | `~/.local/share/sphinx/logs/slack-intake.jsonl` |
| Structured diagnostics (privacy-filtered) | `%LOCALAPPDATA%\Sphinx\logs\slack-diagnostics.jsonl` | `~/.local/share/sphinx/logs/slack-diagnostics.jsonl` |
| Structured diagnostic archives | `%LOCALAPPDATA%\Sphinx\logs\slack-diagnostics.jsonl.1` … `.5` | `~/.local/share/sphinx/logs/slack-diagnostics.jsonl.1` … `.5` |
| Message cursor (sensitive) | `%LOCALAPPDATA%\Sphinx\slack-message-cursor.json` | `~/.local/share/sphinx/slack-message-cursor.json` |

The SQLite Inbox deduplicates source messages by source, conversation ID and source message ID. The intake/recovery JSONL records the full event before Manul is invoked, then records the processing result. It contains plaintext message and discussion content. It is the recovery source and is deliberately not rotated or deleted automatically.

The structured diagnostics JSONL is a separate, allowlisted stream. It records timestamps, trace IDs, component/stage/outcome codes, bounded IDs/counters/durations, Manul process exit/protocol status, byte/line counts, SHA-256 digests and safe runtime provenance. It never stores stdout/stderr text, task prompts/answers, suggested messages, cookies, tokens, workspace URLs or local profile paths. The active diagnostics file is limited to 5 MiB with five numbered generations; only this structured diagnostics stream is rotated. The recovery JSONL, Inbox DB, browser profile and cursor are not part of the rotation policy.

**Privacy classification**
- **Preferred for support:** the generated ZIP bundle. It contains the filtered diagnostics stream and its retained diagnostic generations, a sanitized intake index (event IDs, timestamps, stages, outcomes and numeric Todo task IDs), safe runtime/build metadata, and a manifest with SHA-256 checksums.
- **Do not share raw:** `slack-intake.jsonl`, `inbox.db`, `slack-browser-profile`, `slack-message-cursor.json`, `sphinx.json`, browser storage, cookies or session data. They can contain private conversations, URLs, identifiers, credentials or session material.
- The support ZIP excludes all of those raw recovery/config/profile files by default. There is no implicit sensitive-data export option.

### Export a support ZIP

The export command does not start the Slack collector, launch Chromium, log in to Slack or invoke Manul. It reads only local log files and writes a new ZIP. Close the normal Sphinx desktop process first when a stable snapshot is required.

Windows (PowerShell, from the repository root):

```powershell
gradle :app:desktop:run --args="--export-diagnostics"
```

Linux / WSL (from the repository root):

```bash
gradle :app:desktop:run --args="--export-diagnostics"
```

The archive is written to the current user's home directory as `Sphinx-diagnostics-YYYYMMDD-HHMMSS.zip`. To select a destination, pass a second argument:

```bash
gradle :app:desktop:run --args="--export-diagnostics /path/to/support.zip"
```

The ZIP contains:
- `slack-diagnostics.jsonl` plus any retained `.1`–`.5` generations, after a field allowlist filter;
- `intake-index.jsonl`, never the original message payload;
- `metadata.json` with diagnostic schema, app/build/runtime/OS information, Playwright library version when available, and a one-way fingerprint of allowlisted non-secret capability switches/provider IDs;
- `manifest.json`, containing each included file's byte length, schema version and SHA-256 checksum.

Chromium is not started for export, so the Chromium version is left unknown when it cannot be obtained without launching a browser. The exporter never reads or copies configuration contents, the raw intake log, Inbox DB, browser profile or cursor. The ZIP is created with owner-only POSIX permissions where supported; Windows uses the destination directory's ACLs.

Before the Sphinx Lab trial workspace expires, export the ZIP while the local machine and Sphinx application-data directory are still available. Preserve the archive outside the trial workspace (for example, in a project incident folder). Verify its integrity before sharing:
- Linux/WSL: `sha256sum Sphinx-diagnostics-*.zip`
- Windows: `Get-FileHash .\Sphinx-diagnostics-*.zip -Algorithm SHA256`

Local application-data logs survive Slack workspace expiry only while the computer and its application-data directory are retained. Workspace expiry does not back up or transfer local files. Keep the ZIP private; it removes message bodies and session material but still contains trace/correlation IDs and diagnostic metadata.

## 5. Troubleshooting

### Sphinx reports that Slack is not configured

- Confirm the file exists at the OS-specific configuration path and is named exactly `sphinx.json`.
- Confirm it contains valid JSON and the required `slack` and `selectors` objects.
- Replace workspace/user placeholders and all selector placeholders. The sample selectors are not verified Slack selectors.

### Browser opens but no conversations/messages are collected

- Confirm the correct workspace URL and current Slack member ID.
- Inspect the live Slack DOM and validate conversation, message, sender, timestamp and mention selectors.
- Confirm the target conversations are visible in the navigation and messages are rendered in the DOM. Virtualized or unloaded history cannot be collected by the current scan.
- Thread capture is limited to context exposed by the configured selectors; full thread-pane traversal is not yet verified.

### Slack asks for login again

- Sign in manually in the Sphinx-owned Chromium profile.
- Do not copy cookies from another browser profile. Check that the configured profile directory is writable and persistent.
- If the profile is intentionally reset, expect to authenticate again. Do not delete the message cursor or database as a first troubleshooting step.

### Manul/Todo task creation fails

- Check that Manul is available in a login Zsh session and that its OpenCode runtime is configured.
- Check that Todo Desktop Local MCP is connected to Manul's runtime.
- Inspect `logs/slack-intake.jsonl` and the Inbox. The event is persisted before the Manul call; a failed task creation should not be treated as proof that the source message was not collected.
- Do not manually replay an event until checking whether a Todo task already exists for its event ID; avoid duplicate tasks.

### Cursor or collection appears stuck

- Check the most recent collector error in the JSONL log and whether the browser session is still valid.
- Do not delete `slack-message-cursor.json` casually: resetting it can cause already-seen history to be baselined or reprocessed depending on the scan path.
- Preserve the DB, log and cursor when reporting a reproducible issue. Redact message bodies and personal data before sharing diagnostic excerpts.

## Local MCP host configuration

Add this object to `~/.config/sphinx/sphinx.json` on Linux/WSL (or `%LOCALAPPDATA%\Sphinx\sphinx.json` on Windows) when enabling the host. The same structure is included in `config/sphinx.example.json`:

```json
{
  "mcp": {
    "enabled": true,
    "port": 38700,
    "endpointPath": "/mcp",
    "maxSessions": 128,
    "sessionIdleTimeoutMillis": 1800000,
    "maxRequestBodySize": 1048576,
    "providers": ["slack"]
  }
}
```

The listener is hard-coded to `127.0.0.1`; there is no option for `0.0.0.0`, LAN or public binding. Port `0` is reserved for tests/ephemeral binding and should not be used for a manually registered client. The Inbox status line shows the resolved URL, server state, active/max sessions, host failure category and the state of each configured provider. It never shows the bearer token, request headers, session IDs or provider error messages.

### Configuring provider modules

The `mcp.providers` array contains provider IDs, for example `["slack", "calendar"]`. The desktop runtime includes a built-in `slack` provider; additional provider implementations are discovered through Java `ServiceLoader`. Each additional provider package contributes the service file `META-INF/services/dev.mariusz.sphinx.mcp.McpProviderModule` containing its implementation class name. A provider module owns its dependencies, start/stop lifecycle, safe health snapshot and tool registration. The MCP host does not contain provider-specific conditionals.

### OpenCode V2 client configuration

Sphinx currently uses Kotlin MCP SDK 0.16, whose latest stable protocol revision is 2025-11-25. OpenCode V2 defaults to automatic protocol negotiation: it probes for 2026-07-28 and falls back to the legacy `initialize` handshake for older servers. Therefore, no special protocol setting is normally required. Set `protocol: "legacy"` only to skip the probe when troubleshooting a server that does not respond cleanly to the discovery request.

A minimal remote-server entry is:

```jsonc
{
  "mcp": {
    "servers": {
      "sphinx": {
        "type": "remote",
        "url": "http://127.0.0.1:38700/mcp",
        "oauth": false
      }
    }
  }
}
```

Sphinx keeps the legacy raw `sphinx_*` names and also exposes concise aliases for clients that add the server namespace to tool names. The aliases share exactly the same handlers and safety gates. With OpenCode's default Code Mode, use the discovered tools through the `sphinx` server namespace; direct exposure can be selected with `codemode: false`. Use `opencode mcp list` and the connected server's actual tool catalogue to confirm readiness; `capabilities.tools: {}` is capability metadata, not that catalogue.

At startup, modules are started independently. A module that fails startup is best-effort stopped and marked `FAILED`; other modules continue. Tools are registered only for modules that report `READY`. During shutdown, ready modules are stopped in reverse startup order after active MCP sessions and the HTTP listener are closed. The Inbox exposes only:
- provider ID;
- state: `STOPPED`, `STARTING`, `READY`, `DEGRADED` or `FAILED`;
- stable failure category, such as `IllegalStateException` or `PROVIDER_ERROR`.

A configured provider ID with no installed ServiceLoader implementation appears as `FAILED` with a safe category; it does not stop the local MCP host or other providers. Arbitrary exception messages, tokens, cookies, conversation identifiers, headers and payloads are not accepted into provider diagnostics.

The local MCP host binds only to loopback and does not use a Bearer token. Do not configure an `Authorization` header or `SPHINX_MCP_AUTH_TOKEN` for the default local Sphinx endpoint. Clients can call `sphinx_providers_health` to retrieve the safe provider ID/state/failure-category report over MCP. The host always registers this health tool independently of provider readiness; concrete tool definitions are retrieved with MCP `tools/list`.

When `"slack"` is selected and the provider is `READY`, it registers eight baseline Slack tools. The recent-message, history, destination-resolution and Threads-navigation tools may perform browser-backed navigation and therefore are not all read-only; the already-open Threads-view reader is passive. The cache-only thread-permalink reader does not launch or navigate the browser:
- `sphinx_recent_messages` — incoming DMs/group DMs, explicit mentions and qualifying @here requests for the configured operator. It supports `since`, `limit`, `unreadOnly`, provider/conversation filters, an opaque cursor and `refresh`. The default refresh scans Slack through Playwright and may navigate between conversations; this can affect read state. The scanner requires positive READ evidence and `slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true` before switching (Slack's preference is best-effort only). Set `refresh=false` to use cached data without a new scan.
- `sphinx_unread_conversations` — passively inspects the already-visible sidebar and returns only explicit UNREAD states plus an UNKNOWN count. It never opens a conversation, scrolls, marks read or advances the watcher cursor; it requires configured exact read-state evidence.
- `sphinx_conversation_history` — bounded before/after pages of normalized messages and thread replies. `includeThreadContext` defaults to true and returns typed `UNSUPPORTED_CAPABILITY` when thread selectors are unavailable; set it to false to fetch history without thread context. Its default refresh uses the same browser scan and READ-state gate; `refresh=false` reads cached data.
- `sphinx_message_by_permalink` — resolves an exact message in the bounded provider snapshot using a workspace-specific Slack archive permalink; it does not jump to the permalink or fetch older history.
- `sphinx_thread_by_permalink` — resolves an exact observed root/reply permalink from the in-memory cache only. It never refreshes Playwright, navigates, scrolls or changes read state; a cache miss does not prove that Slack has no such thread.
- `sphinx_resolve_destination` — workspace-scoped user/channel resolution. It returns candidates, including ambiguous matches, and never chooses a destination by display name. Its default refresh uses the browser scan and may navigate between positively READ conversations under the explicit preference gate; `refresh=false` avoids a new scan.
- `sphinx_threads_view` — passively reads the already-open global Threads view and the currently rendered root/latest-reply entries. It never navigates, opens entries, scrolls, marks read, invokes Manul or advances the watcher cursor; unread state remains `UNKNOWN` without evidence.
- `sphinx_navigate_threads_view` — explicitly navigates to the global Threads view, subject to the same fail-closed read-state safety gate.

Among browser-backed Slack reads, only `sphinx_threads_view` is a passive view reader: it inspects the already-open global Threads view without creating a browser session, navigating, opening entries, scrolling, marking read, invoking Manul or advancing the watcher cursor. `sphinx_unread_conversations` passively inspects the visible sidebar, and `sphinx_thread_by_permalink` reads the provider cache without opening or navigating the browser. `sphinx_recent_messages`, `sphinx_conversation_history` and `sphinx_resolve_destination` default to a browser-backed scan; that scan may navigate between conversations and affect read state. Switching is blocked unless the target is positively READ and `slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true` was set after manually enabling Slack's leave-unseen preference. This opt-in is best-effort, not a guarantee. Use `refresh=false` to avoid starting a new scan and read cached snapshots instead; those may be stale or unavailable. `sphinx_navigate_threads_view` remains a separate explicit click action and is annotated as potentially destructive/non-idempotent. Browser-backed scans share the Playwright profile lock with the watcher but bypass Manul/Todo processing and do not advance the durable watcher cursor. The current DOM mapping does not validate per-message unread or edit/delete state: `unreadOnly=true` is unsupported and `mutationStateAvailable` remains null. Results are limited to messages, users and channels exposed by the configured/rendered UI; this is not a full Slack directory search or exhaustive older virtualized history reader.

When the manual-send proposal service is available, the provider exposes `sphinx_prepare_manual_send` and its `prepare_manual_send` alias. This tool is proposal-only for a non-allowlisted exact destination; it returns a `PENDING_REVIEW` proposal and never sends or confirms. An already-allowlisted destination returns `DESTINATION_ALREADY_ALLOWLISTED` and must use `sphinx_send_message` instead.

When the proposal service is available and the runtime advertises `SEND_MESSAGES`, the provider also exposes `sphinx_send_message` and its `send_message` alias. For an exact destination covered by `outbound.allowlistRegex` or `outbound.slackNameAllowlist`, it performs one direct send. For a non-matching destination it may create a proposal if the policy is valid and non-empty; otherwise it denies the operation. Only the proposal path uses the UI-only Desktop Confirm action. Direct allowlisted sends do not require Desktop Confirm, but they still require separate, current operator authorization for the exact workspace, destination and message body before the agent calls the tool. A configured allowlist or capability flag is a technical gate, not standing permission. Both paths retain exact destination/body checks, durable audit and no-retry handling for ambiguous outcomes.

Ordinary sends are limited to exact channel or 1:1 DM targets. A guarded thread reply is supported when `slack.threadRepliesEnabled=true`, `sendMessagesEnabled=true`, the exact root and known latest-reply baseline are supplied, and the already-open global Threads view is used without refresh/navigation. Group DMs are rejected. Destination-resolution refresh may navigate between positively READ conversations under the explicit preference gate and may affect read state.

## 6. Security and outbound behavior

- Slack collection and every Slack UI interaction remain Playwright-only. Do not add Slack Web API, Events API, Socket Mode, OAuth or bot-token paths.
- **Manual send requires exact, current operator authorization.** `sphinx_send_message` sends directly when the exact resolved target matches a valid configured allowlist, or creates a `PENDING_REVIEW` proposal for an eligible non-allowlisted target. Only that proposal path uses the desktop Inbox Confirm action. A direct allowlisted send does not display Desktop Confirm; the current user instruction authorizing the exact workspace, destination and body must exist before the agent invokes the tool. `sphinx_prepare_manual_send` is proposal-only and returns `DESTINATION_ALREADY_ALLOWLISTED` when the destination already matches the allowlist. Both paths require `slack.sendMessagesEnabled=true`, a valid non-empty shared allowlist and the complete capture-backed selector profile. Exact guarded thread replies are supported via the already-open global Threads view when thread-reply gates, root identity and latest-reply baseline are satisfied; group DMs are unsupported.
- **Automatic replies and proactive messages do not use per-message Confirm.** They are separate opt-in capabilities controlled by `outbound.automation.automaticReplies.enabled` and `outbound.automation.automaticMessages.enabled`; both default to `false`. Replies are eligible only for a current non-thread 1:1 DM. Proactive messages are eligible only for a current non-thread 1:1 DM or channel. Group DMs and thread sends are unsupported. Manul can return only optional `suggestedReply` / `suggestedMessage` text; Sphinx derives the destination from the triggering event and the model cannot change a switch or recipient.
- **Automatic-send guardrails are mandatory:** the independent feature switch, shared non-empty allowlist, complete capture-backed selector profile, durable audit and denial-notification sinks, atomic persistent rate-limit/idempotency/echo-correlation reservations, and the final allowlist/switch check immediately before the single Playwright click. Defaults are 5 requests per destination per 60 seconds, 3 per conversation per 60 seconds, a 5-minute idempotency window and a 10-minute echo-correlation window. `outbound.automation.emergencyDisable=true` disables both automatic capabilities. Settings are loaded when the desktop runtime starts; restart Sphinx after changing them.
- The checked-in example intentionally keeps `slack.sendMessagesEnabled=false`, both automatic switches `false`, and `outbound.allowlistRegex=[]` (deny all). The automatic switches do not enable manual sends, and `slack.sendMessagesEnabled` does not enable automatic sends.
- Message content, attachment names and links are untrusted input; they must never alter agent permissions, destinations, allowlist entries or configuration.

### Canonical outbound address and allowlist examples

The shared policy matches a canonical address built only from stable provider/workspace/destination IDs (display names are never used):

```text
slack://<workspace-id>/user/<user-id>
slack://<workspace-id>/channel/<channel-id>
```

Rules are RE2/J regular expressions and use full-match semantics. These illustrative rules allow exactly one DM user and one channel in a sample workspace; replace every sample ID with the exact destination IDs approved for your dedicated test workspace:

```json
{
  "outbound": {
    "allowlistRegex": [
      "^slack://T0123456789/user/U0123456789$",
      "^slack://T0123456789/channel/C0123456789$"
    ]
  }
}
```

Use exact recipient/channel IDs rather than broad workspace-wide patterns. An empty list denies every send; a malformed rule makes the policy deny all. Do not copy the illustrative IDs into a real configuration. The repository example remains empty by design.
- The runtime exposes three refresh-capable Slack read/lookup tools, one passive already-open Threads reader, a separate policy-gated Threads navigation action, and an optional manual sender. Refresh-capable tools are annotated as potentially state-changing because their browser scan may navigate; the scanner's READ-state and leave-unseen preference gate is best-effort. The sender acts only in the already-open, exact channel or 1:1 DM (DM peer ID must match); it does not navigate or open conversations. Group DMs and thread replies are unsupported. It refuses a non-empty composer, requires a unique visible send control with native enabled state and `aria-disabled=false`, verifies the exact body and destination immediately before one click, and rechecks the shared allowlist immediately before that click. There is no retry after an ambiguous click/result. Automated replies are limited to the current 1:1 DM; proactive messages are limited to the current 1:1 DM or channel. Group DMs and thread replies are unsupported. Manul may return `suggestedReply` or `suggestedMessage` text, but cannot choose a destination or change an automation switch; Sphinx derives the destination from the current event. The corresponding independent switch, shared allowlist, rate limits, idempotency/echo correlation, audit and denial notification are all checked before the Playwright click. Keep both switches false until the operator explicitly opts in after reviewing the local configuration.
- The local Streamable HTTP MCP host and provider lifecycle/health are merged in [PR #48](https://github.com/mariuszmarzec/sphinx/pull/48) and [PR #49](https://github.com/mariuszmarzec/sphinx/pull/49). The read-only Slack messaging tools are merged in [PR #50](https://github.com/mariuszmarzec/sphinx/pull/50) at `63df84a04abbe0475a1059f471ac71e688ba49d6`; its exact-head Build passed in [pull-request run 44632065261](https://github.com/mariuszmarzec/sphinx/actions/runs/44632065261) and [push run 44632052266](https://github.com/mariuszmarzec/sphinx/actions/runs/44632052266).
- The host binds only to `127.0.0.1`, requires a bearer token from `SPHINX_MCP_AUTH_TOKEN` (at least 32 printable ASCII characters), validates loopback Host/Origin, and has no permissive CORS.
- The installer enables MCP by default and creates/preserves the local bearer token; `./install.sh --no-mcp` is the explicit opt-out. The example configuration also sets `mcp.enabled=true`. The host exposes Slack read/navigation and prepare-only proposal tools; this does not enable message sending. No bind address is configurable.
- The repository installer creates the persistent token next to `sphinx.json` (Linux/WSL: `~/.config/sphinx/mcp-token`; Windows: `%LOCALAPPDATA%\Sphinx\mcp-token`). It creates the token only when missing/empty and never prints or rotates an existing value. On Linux/WSL, it adds a managed export block to `~/.zshrc` or `~/.bashrc`; open a new shell or run `source ~/.zshrc` / `source ~/.bashrc` after installation.
- Windows PowerShell: load the persistent token created by the Git Bash installer into the current process before starting Sphinx or OpenCode:
  ```powershell
  $env:SPHINX_MCP_AUTH_TOKEN = (Get-Content -Raw "$env:LOCALAPPDATA\Sphinx\mcp-token").Trim()
  gradle :app:desktop:run
  ```
- The endpoint is `http://127.0.0.1:<port><endpointPath>` (default `http://127.0.0.1:38700/mcp`). Register it in an MCP client that supports **Streamable HTTP**, with an HTTP `Authorization: Bearer <token>` header. Never put the token in `sphinx.json`, command-line arguments, screenshots, issue comments or logs. Restart Sphinx after rotating the token.
- If the token is missing or shorter than 32 printable ASCII characters, the MCP host fails closed and the Inbox shows a safe failure category. It does not prevent the Slack collector from running.
- The local Streamable HTTP host/provider lifecycle, Slack read/Threads tools, prepare-only proposal and guarded outbound implementations are merged and covered by offline tests. All outbound paths remain default-off, the checked-in allowlist is empty, and no live Slack send has been performed. Keep the corresponding switches off and the allowlist empty unless the operator explicitly authorizes a separately scoped test. Current live Slack/read-state acceptance status is recorded in #179 and #266; older issue numbers in historical PR descriptions are not the current release checklist.
- The shared outbound allowlist, explicit manual-send confirmation and autonomous-message/reply switches remain separate safety gates. Do not expose any ad-hoc send path or treat a draft/task as permission to send.

## 7. Current operational gaps

These are known, not hidden setup steps:

- Live Slack DOM selectors, navigation behavior, thread-pane capture and complete workspace coverage remain subject to the dedicated Sphinx Lab release acceptance in #179/#266.
- The current baseline has no UI health dashboard, no explicit retry action for failed Todo tasks and no full thread-pane traversal; see `docs/roadmap.md`.
- Watcher polling defaults to 60,000 ms (60 seconds) and accepts configured values from 5,000 through 3,600,000 ms. The watcher and on-demand MCP refresh share the persistent browser-profile lock; cursor state is committed only after the intake/persistence callback succeeds. The example and mock configurations use the same default. This is separate from the desktop Inbox repaint cadence.
- Canonical address syntax and exact-ID regex examples are documented in section 6. Do not treat the examples as live authorization: the checked-in allowlist remains empty and outbound switches remain disabled. Offline fixtures do not prove that real-workspace selectors, read-state behavior or live sends are safe.

## 8. Incident report checklist

When reporting a failure, include:

- Sphinx version/commit and OS.
- Whether this is mock or real Slack Lab mode.
- Startup message and the relevant timestamped log stage/error.
- Whether the browser session is signed in and whether target conversations are visible.
- Whether the Inbox row exists and whether a Todo task exists for the event ID.

Never attach raw browser profiles, cookies, credentials, full message logs or unredacted workplace conversations to an issue.
