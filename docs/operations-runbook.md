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

For the Sphinx Lab DOM reconnaissance, use the automated Playwright inventory task instead of manually switching views or pasting DevTools snippets:

~~~bash
gradle :connectors:slack:installSlackBrowser
gradle :connectors:slack:captureSlackUiInventory -PslackWorkspaceUrl=https://sphinx-lab.slack.com -PslackWorkspaceId=T0CJ373PAR1
~~~

Sign in interactively in the dedicated browser, then confirm READY and CAPTURE in the terminal. The collector defaults to a passive workspace-shell capture. It does not navigate into conversations or scroll message history unless the operator explicitly opts in with `-PslackInventoryAllowNavigation=true`. Conversation navigation requires a manually confirmed Slack preference (**Start at the newest message, but leave unseen messages unread**) and positive READ evidence from a configured DOM attribute; missing evidence is UNKNOWN and skipped. Do not interpret the absence of an unread badge as READ. The collector never changes Slack preferences or attempts to restore unread state. Even with the preference enabled, this is a guarded best-effort UI path, not a formal guarantee against concurrent unread changes; use only the disposable Sphinx Lab workspace for any navigation/scroll reconnaissance.

The default output and persistent profile are kept separately under the Sphinx application data directory:
- Windows: %LOCALAPPDATA%/Sphinx/slack-ui-inventory and %LOCALAPPDATA%/Sphinx/slack-ui-inventory-profile.
- Linux/WSL: ~/.local/share/sphinx/slack-ui-inventory and ~/.local/share/sphinx/slack-ui-inventory-profile.

Use -PslackInventoryPreview=true to save the shell snapshot and route preview without navigating conversations. Use -PslackInventoryOutput=... and -PslackInventoryProfile=... to override the defaults. Review manifest.json and the snapshots before sharing. Only share sanitized JSON output; never share the browser profile. Message bodies, form values, user names, emails, cookies and browser storage are not exported.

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
- To enable guarded navigation, manually select Slack's "Start at the newest message, but leave unseen messages unread" preference, set `leaveUnseenMessagesUnreadPreferenceConfirmed=true`, and configure the observed conversation read-state attribute and exact READ/UNREAD values. Do not guess these values.
- Without that explicit configuration, Sphinx intentionally skips all conversations it cannot positively classify as READ. Virtualized or unloaded history cannot be collected by the current scan.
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

When `"slack"` is selected, the host registers three read-only tools:
- `sphinx_recent_messages` — incoming DMs/group DMs, explicit mentions and qualifying @here requests for the configured operator. It supports `since`, `limit`, `unreadOnly`, provider/conversation filters, an opaque cursor and `refresh`.
- `sphinx_conversation_history` — bounded before/after pages of normalized messages and thread replies. `includeThreadContext` defaults to true and returns typed `UNSUPPORTED_CAPABILITY` when thread selectors are unavailable; set it to false to fetch history without thread context.
- `sphinx_resolve_destination` — workspace-scoped user/channel resolution. It returns candidates, including ambiguous matches, and never chooses a destination by display name.

These tools do not send or modify Slack messages. An MCP refresh takes the same Playwright profile lock as the watcher but does not invoke Manul/Todo processing or advance the durable watcher cursor. Conversation navigation is fail-closed by default and requires explicit operator confirmation of Slack's leave-unseen-unread preference plus positive READ evidence; unread/unknown conversations are not opened. The current DOM mapping does not validate per-message unread or edit/delete state: `unreadOnly=true` is unsupported and `mutationStateAvailable` remains null. Results are limited to messages, users and channels exposed by the configured/rendered UI; this is not a full Slack directory search or exhaustive older virtualized history reader. Manual sending remains a separate future requirement that must retain explicit operator confirmation.

## 6. Security and outbound behavior

- Slack collection uses the visible Slack web UI through Playwright only. There is no Slack Web API, Events API, Socket Mode, OAuth app, bot token or message sender in the current baseline.
- Message content, attachment names and links are untrusted input; they must never alter agent permissions or configuration.
- The current MVP creates review/draft tasks. It does not send Slack messages.
- The local Streamable HTTP MCP host and provider lifecycle/health are merged in [PR #48](https://github.com/mariuszmarzec/sphinx/pull/48) and [PR #49](https://github.com/mariuszmarzec/sphinx/pull/49). The read-only Slack messaging tools are merged in [PR #50](https://github.com/mariuszmarzec/sphinx/pull/50) at `63df84a04abbe0475a1059f471ac71e688ba49d6`; its exact-head Build passed in [pull-request run 44632065261](https://github.com/mariuszmarzec/sphinx/actions/runs/44632065261) and [push run 44632052266](https://github.com/mariuszmarzec/sphinx/actions/runs/44632052266).
- The host binds only to `127.0.0.1`, requires a bearer token from `SPHINX_MCP_AUTH_TOKEN` (at least 32 printable ASCII characters), validates loopback Host/Origin, and has no permissive CORS.
- MCP is disabled by default. Add the `mcp` object shown below to the application config, set `enabled` to `true`, and include `"slack"` in `providers` to expose the built-in read-only Slack tools; no bind address is configurable.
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
- PR #48 supplies the transport and an empty provider-neutral MCP server surface only. Messaging read/history/recipient tools remain in #8; manual sending remains in #10 and requires Sphinx UI confirmation. No message can be sent by this host today.
- The shared outbound allowlist, explicit manual-send confirmation and autonomous-message/reply switches remain separate safety gates. Do not expose any ad-hoc send path or treat a draft/task as permission to send.

## 7. Current operational gaps

These are known, not hidden setup steps:

- Real Slack DOM selectors, navigation behavior, thread-pane capture and live collection remain blocked on human-owned Sphinx Lab validation (#4, #12, #13).
- The current baseline has no UI health dashboard, no explicit retry action for failed Todo tasks and no full thread-pane traversal; see `docs/roadmap.md`.
- Poll interval values in the pre-implementation sample configs are not yet consistent: the example config currently specifies 8000 ms while the mock config specifies 60000 ms. Issue #11 owns the approved 60000 ms default and validation behavior; consult the merged implementation before changing local settings.
- Local MCP server registration, outbound allowlist examples and send/automation controls are pending their respective implementation tasks.

## 8. Incident report checklist

When reporting a failure, include:

- Sphinx version/commit and OS.
- Whether this is mock or real Slack Lab mode.
- Startup message and the relevant timestamped log stage/error.
- Whether the browser session is signed in and whether target conversations are visible.
- Whether the Inbox row exists and whether a Todo task exists for the event ID.

Never attach raw browser profiles, cookies, credentials, full message logs or unredacted workplace conversations to an issue.
