# Operations runbook

This runbook describes the behavior verified in the current repository baseline. It deliberately separates existing intake behavior from capabilities still gated by the approved SDD implementation plan.

## 1. Prerequisites

- JDK 21 and Gradle 9.7.0.
- Playwright Chromium installed with `gradle :connectors:slack:installSlackBrowser`.
- A local Manul installation available from a login Zsh session.
- Manul configured to use OpenCode; Todo Desktop Local MCP must be available to Manul for task creation.
- Permission from the Slack workspace owner/company to use browser automation.

Do not copy browser cookies, credentials, local database files, logs or `sphinx.json` into the repository.

## 2. First-time setup

1. Clone the private repository and install Chromium:

   ```bash
   git clone git@github.com:mariuszmarzec/sphinx.git
   cd sphinx
   gradle :connectors:slack:installSlackBrowser
   ```

2. Copy `config/sphinx.example.json` to the application data directory:
   - Windows: `%LOCALAPPDATA%\Sphinx\sphinx.json`
   - Linux/WSL: `~/.local/share/sphinx/sphinx.json`

3. Fill in `slack.workspaceName`, `slack.workspaceUrl`, and `slack.currentUserId`. Inspect the real Slack UI in the dedicated Sphinx Lab workspace and replace every selector placeholder with values verified against that DOM. Do not copy selectors from the mock fixture and assume they match Slack.

4. Keep `slack.profileDirectory` empty to use the dedicated default profile under the Sphinx application data directory, or set a private absolute path. Sphinx must not reuse the user's everyday Chrome profile.

5. Start Sphinx:

   ```bash
   gradle :app:desktop:run
   ```

6. On first launch, sign in manually in the Chromium window opened by Sphinx. No existing browser cookies are imported.

The first observation of each conversation establishes a baseline; it does not forward old history to Manul. Subsequent newly observed messages are collected according to the configured trigger policy.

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

For a synthetic run with no Slack account, copy `config/sphinx.mock.json` to the application data directory as `sphinx.json`. It uses the checked-in HTML fixture, synthetic IDs and a dedicated mock profile. Do not combine mock settings with a real workspace configuration.

## 4. Runtime data and diagnostics

Application data is stored outside the repository:

| Data | Windows | Linux/WSL |
| --- | --- | --- |
| Config | `%LOCALAPPDATA%\Sphinx\sphinx.json` | `~/.local/share/sphinx/sphinx.json` |
| Inbox DB | `%LOCALAPPDATA%\Sphinx\inbox.db` | `~/.local/share/sphinx/inbox.db` |
| Browser profile (default) | `%LOCALAPPDATA%\Sphinx\slack-browser-profile` | `~/.local/share/sphinx/slack-browser-profile` |
| Intake/recovery log | `%LOCALAPPDATA%\Sphinx\logs\slack-intake.jsonl` | `~/.local/share/sphinx/logs/slack-intake.jsonl` |
| Message cursor | `%LOCALAPPDATA%\Sphinx\slack-message-cursor.json` | `~/.local/share/sphinx/slack-message-cursor.json` |

The SQLite Inbox deduplicates source messages by source, conversation ID and source message ID. The JSONL log records the full event before Manul is invoked, then records the processing result. If Manul or Todo Local is unavailable, the Inbox item and recovery log remain available for later operator handling.

**Privacy warning:** message bodies and discussion context are stored in plaintext in SQLite and JSONL. POSIX permissions are restricted where supported; Windows relies on application-data directory ACLs. Encryption at rest is not implemented. Treat the DB, log, cursor and browser profile as sensitive data.

## 5. Troubleshooting

### Sphinx reports that Slack is not configured

- Confirm the file exists at the OS-specific application data path and is named exactly `sphinx.json`.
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

Add this object to `sphinx.json` when enabling the host. The same structure is included in `config/sphinx.example.json`:

```json
{
  "mcp": {
    "enabled": true,
    "port": 38765,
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

At startup, modules are started independently. A module that fails startup is best-effort stopped and marked `FAILED`; other modules continue. Tools are registered only for modules that report `READY`. During shutdown, ready modules are stopped in reverse startup order after active MCP sessions and the HTTP listener are closed. The Inbox exposes only:
- provider ID;
- state: `STOPPED`, `STARTING`, `READY`, `DEGRADED` or `FAILED`;
- stable failure category, such as `IllegalStateException` or `PROVIDER_ERROR`.

A configured provider ID with no installed ServiceLoader implementation appears as `FAILED` with a safe category; it does not stop the local MCP host or other providers. Arbitrary exception messages, tokens, cookies, conversation identifiers, headers and payloads are not accepted into provider diagnostics.

MCP client configuration is client-specific. Use the resolved URL and configure the HTTP `Authorization` header as `Bearer <SPHINX_MCP_AUTH_TOKEN>`. Do not paste the literal token into a tracked file. Clients can call `sphinx_providers_health` to retrieve the safe provider ID/state/failure-category report over MCP.

When `"slack"` is selected, the host registers four message/Threads read tools. The recent-message, history and destination-resolution tools default to a live browser refresh and therefore are not annotated read-only; only the already-open Threads-view reader is passive:
- `sphinx_recent_messages` — incoming DMs/group DMs, explicit mentions and qualifying @here requests for the configured operator. It supports `since`, `limit`, `unreadOnly`, provider/conversation filters, an opaque cursor and `refresh`. The default refresh scans Slack through Playwright and may navigate between conversations; this can affect read state. The scanner requires positive READ evidence and `slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true` before switching (Slack's preference is best-effort only). Set `refresh=false` to use cached data without a new scan.
- `sphinx_conversation_history` — bounded before/after pages of normalized messages and thread replies. `includeThreadContext` defaults to true and returns typed `UNSUPPORTED_CAPABILITY` when thread selectors are unavailable; set it to false to fetch history without thread context. Its default refresh uses the same browser scan and READ-state gate; `refresh=false` reads cached data.
- `sphinx_resolve_destination` — workspace-scoped user/channel resolution. It returns candidates, including ambiguous matches, and never chooses a destination by display name. Its default refresh uses the browser scan and may navigate between positively READ conversations under the explicit preference gate; `refresh=false` avoids a new scan.
- `sphinx_threads_view` — passively reads the already-open global Threads view and the currently rendered root/latest-reply entries. It never navigates, opens entries, scrolls, marks read, invokes Manul or advances the watcher cursor; unread state remains `UNKNOWN` without evidence.

Only `sphinx_threads_view` is passively read-only: it inspects the already-open global Threads view without creating a browser session, navigating, opening entries, scrolling, marking read, invoking Manul or advancing the watcher cursor. `sphinx_recent_messages`, `sphinx_conversation_history` and `sphinx_resolve_destination` default to a browser-backed scan; that scan may navigate between conversations and affect read state. Switching is blocked unless the target is positively READ and `slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true` was set after manually enabling Slack's leave-unseen preference. This opt-in is best-effort, not a guarantee. Use `refresh=false` to avoid starting a new scan and read cached snapshots instead; those may be stale or unavailable. `sphinx_navigate_threads_view` remains a separate explicit click action and is annotated as potentially destructive/non-idempotent. Browser-backed scans share the Playwright profile lock with the watcher but bypass Manul/Todo processing and do not advance the durable watcher cursor. The current DOM mapping does not validate per-message unread or edit/delete state: `unreadOnly=true` is unsupported and `mutationStateAvailable` remains null. Results are limited to messages, users and channels exposed by the configured/rendered UI; this is not a full Slack directory search or exhaustive older virtualized history reader.

The provider also exposes `sphinx_prepare_manual_send` when the desktop confirmation service is available. It accepts an exact `workspaceId`, `destinationKind` (`USER` or `CHANNEL`), `destinationId`, `body` and caller-generated `requestId`. It returns a `PENDING_REVIEW` proposal with the canonical destination, exact body and expiry. Preparing a proposal never sends or edits a Slack message, and the response never contains the UI-only confirmation ID; there is no MCP confirm/send action. However, destination resolution currently refreshes the browser-backed conversation list, so this tool may navigate between positively READ conversations under the same explicit preference gate and may affect read state. The proposal appears in the desktop Inbox panel, where an operator can inspect and cancel it. The UI-only Confirm action is enabled only when the runtime advertises `SEND_MESSAGES`; the MCP tool cannot confirm or send.

## 6. Security and outbound behavior

- Slack collection and manual send interaction use the visible Slack web UI through Playwright only. There is no Slack Web API, Events API, Socket Mode, OAuth app or bot token. The manual Confirm sender remains disabled by default: require `slack.sendMessagesEnabled=true`, a syntactically valid non-empty `outbound.allowlistRegex`, and the complete capture-backed composer, send-button and DM-peer selector profile. Automatic replies and proactive messages are separate opt-in capabilities under `outbound.automation.automaticReplies.enabled` and `outbound.automation.automaticMessages.enabled`; both default to `false`. Automated sends additionally require the shared non-empty allowlist, durable audit/denial notification sinks, persistent rate-limit/idempotency/loop guardrails, and the complete evidence-backed selector profile. `outbound.automation.emergencyDisable=true` disables both automation types. The checked-in example config keeps both automation switches false and the allowlist empty (deny all).
- Message content, attachment names and links are untrusted input; they must never alter agent permissions or configuration.
- The runtime exposes three refresh-capable Slack read/lookup tools, one passive already-open Threads reader, a separate policy-gated Threads navigation action, and an optional manual sender. Refresh-capable tools are annotated as potentially state-changing because their browser scan may navigate; the scanner's READ-state and leave-unseen preference gate is best-effort. The sender acts only in the already-open, exact channel or 1:1 DM (DM peer ID must match); it does not navigate or open conversations. Group DMs and thread replies are unsupported. It refuses a non-empty composer, requires a unique visible send control with native enabled state and `aria-disabled=false`, verifies the exact body and destination immediately before one click, and rechecks the shared allowlist immediately before that click. There is no retry after an ambiguous click/result. Automated replies are limited to the current 1:1 DM; proactive messages are limited to the current 1:1 DM or channel. Group DMs and thread replies are unsupported. Manul may return `suggestedReply` or `suggestedMessage` text, but cannot choose a destination or change an automation switch; Sphinx derives the destination from the current event. The corresponding independent switch, shared allowlist, rate limits, idempotency/echo correlation, audit and denial notification are all checked before the Playwright click. Keep both switches false until the operator explicitly opts in after reviewing the local configuration.
- The local Streamable HTTP MCP host and provider lifecycle/health are merged in [PR #48](https://github.com/mariuszmarzec/sphinx/pull/48) and [PR #49](https://github.com/mariuszmarzec/sphinx/pull/49). The read-only Slack messaging tools are merged in [PR #50](https://github.com/mariuszmarzec/sphinx/pull/50) at `63df84a04abbe0475a1059f471ac71e688ba49d6`; its exact-head Build passed in [pull-request run 44632065261](https://github.com/mariuszmarzec/sphinx/actions/runs/44632065261) and [push run 44632052266](https://github.com/mariuszmarzec/sphinx/actions/runs/44632052266).
- The host binds only to `127.0.0.1`, requires a bearer token from `SPHINX_MCP_AUTH_TOKEN` (at least 32 printable ASCII characters), validates loopback Host/Origin, and has no permissive CORS.
- MCP is disabled by default. Add the `mcp` object shown below to the application config, set `enabled` to `true`, and include `"slack"` in `providers` to expose the built-in Slack read/navigation and prepare-only proposal tools; this does not enable message sending. No bind address is configurable.
- Windows PowerShell: set the token only in the launching process, then start Sphinx from that same PowerShell session:
  ```powershell
  $env:SPHINX_MCP_AUTH_TOKEN = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
  gradle :app:desktop:run
  ```
- Linux/WSL: generate and export a token without echoing it, then launch Sphinx from that shell:
  ```bash
  export SPHINX_MCP_AUTH_TOKEN="$(openssl rand -hex 32)"
  gradle :app:desktop:run
  ```
- The endpoint is `http://127.0.0.1:<port><endpointPath>` (default `http://127.0.0.1:38765/mcp`). Register it in an MCP client that supports **Streamable HTTP**, with an HTTP `Authorization: Bearer <token>` header. Never put the token in `sphinx.json`, command-line arguments, screenshots, issue comments or logs. Restart Sphinx after rotating the token.
- If the token is missing or shorter than 32 printable ASCII characters, the MCP host fails closed and the Inbox shows a safe failure category. It does not prevent the Slack collector from running.
- The local Streamable HTTP host/provider lifecycle are in PRs #48/#49; Slack observation tools are in PR #50; global Threads reading/navigation are in PRs #66/#68/#75/#78/#87. PR #55 added the prepare-only manual-send proposal and desktop approval panel; [PR #90](https://github.com/mariuszmarzec/sphinx/pull/90) added the capture-backed Playwright sender for an already-open exact channel or 1:1 DM. The sender is a production capability, but remains disabled by default and is advertised only when the runtime has the required configuration, selectors and authorization dependencies. It does not navigate/open a destination, refuses a pre-existing draft, verifies the exact destination/body and enabled send control immediately before one click, rechecks the shared allowlist, and does not retry an ambiguous result. Group DMs and thread replies are unsupported. No live send has been performed; #85 remains open for one separately approved isolated Sphinx Lab send. Broader real-DOM validation remains in #12.
- [PR #99](https://github.com/mariuszmarzec/sphinx/pull/99) implements REQ-AUTO-001/002 and is squash-merged at `70e510f3c863da0b137f862e5254d33d6190ab4d`. Exact tested PR head `9075fd46e27c909127d4ea4e7064392ab9b39080` passed the focused automation/SQLite/Slack/desktop suites (196/196), `check assemble` and `build` with Temurin 21.0.13 / Gradle 8.10; see #18 comments 7195515893 and 7195748219. This is offline/fixture verification, not live Slack acceptance. Automatic replies and proactive messages use independent default-off switches, the same shared allowlist, durable audit/denial notification and persistent rate/idempotency/echo guardrails. Manul supplies text only; Sphinx pins the destination to the triggering event. Automatic replies are restricted to the current 1:1 DM; proactive messages to the current 1:1 DM or channel. Group DMs and thread replies are unsupported. The emergency-disable flag disables both automation types.

The shared outbound allowlist, explicit manual-send confirmation and autonomous-message/reply switches remain separate safety gates. Do not expose any ad-hoc send path or treat a draft/task as permission to send.

## 7. Current operational gaps

These are known, not hidden setup steps:

- Real Slack DOM selectors, navigation behavior, thread-pane capture and live collection remain blocked on human-owned Sphinx Lab validation (#4, #12, #13).
- The current baseline has no UI health dashboard, no explicit retry action for failed Todo tasks and no full thread-pane traversal; see `docs/roadmap.md`.
- Watcher polling defaults to 60,000 ms (60 seconds) and accepts configured values from 5,000 through 3,600,000 ms. The watcher and on-demand MCP refresh share the persistent browser-profile lock; cursor state is committed only after the intake/persistence callback succeeds. The example and mock configurations use the same default. This is separate from the desktop Inbox repaint cadence.
- The checked-in `config/sphinx.example.json` intentionally keeps `outbound.allowlistRegex=[]` (deny all), `slack.sendMessagesEnabled=false`, and both automation switches false. Do not replace these safe defaults with a usable destination rule. The canonical address evaluated by the policy is `slack://<workspace-id>/user/<member-id>` or `slack://<workspace-id>/channel/<channel-id>`; RE2/J regex rules use full-match semantics, not substring search. Missing/empty rules deny all, and invalid configuration fails closed.

For an operator-created, isolated test configuration only, the following are deliberately non-matching templates until the placeholders are replaced with the exact IDs from the resolved destination. Do not commit a populated allowlist or copy these placeholders as a live rule:

```json
{
  "outbound": {
    "allowlistRegex": [
      "^slack://<workspace-id>/user/<member-id>$",
      "^slack://<workspace-id>/channel/<channel-id>$"
    ]
  }
}
```

Use one exact destination rule for a controlled test; avoid display names and broad wildcards. Keep the allowlist empty outside the separately approved Sphinx Lab send procedure. Manual send still requires `slack.sendMessagesEnabled=true`, the complete capture-backed selector profile and desktop Confirm. Automatic messages/replies require their own independent switch plus the shared non-empty allowlist and all durable guardrails. #10/#85 still require explicit operator approval for one isolated test send; #12/#13/#4/#59/#60 retain their separate live DOM, runner, scenario and READ/UNREAD acceptance gates.

## 8. Incident report checklist

When reporting a failure, include:

- Sphinx version/commit and OS.
- Whether this is mock or real Slack Lab mode.
- Startup message and the relevant timestamped log stage/error.
- Whether the browser session is signed in and whether target conversations are visible.
- Whether the Inbox row exists and whether a Todo task exists for the event ID.

Never attach raw browser profiles, cookies, credentials, full message logs or unredacted workplace conversations to an issue.
