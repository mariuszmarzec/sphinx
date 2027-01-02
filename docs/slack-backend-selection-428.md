# Slack backend selection, coexistence and rollback (#428)

Parent: [#415](https://github.com/mariuszmarzec/sphinx/issues/415)  
Installer/runtime slice: [#428](https://github.com/mariuszmarzec/sphinx/issues/428)

## Default behavior remains Playwright

The existing command remains unchanged:

```bash
sphinx
```

It selects `PLAYWRIGHT`, uses the workspace's configured browser profile and starts the existing watcher/runtime. This is the compatibility default for upgraded installations and existing MCP clients.

API mode is explicit:

```bash
sphinx api
sphinx api login
sphinx api accounts
sphinx api logout T0123456789:U0123456789
```

The `api` argument selects `SlackBackendMode.API` once at process startup. OAuth subcommands run without starting the Desktop UI, MCP server or Playwright. `sphinx api` starts the same Desktop shell and shared MCP facade, but constructs the Kotlin Web API backend; it does not launch a browser or reuse browser cookies/profile storage.

The public MCP tool catalogue is shared. Tool names and schemas do not change with the backend. A feature that is not supported by the selected backend returns an explicit capability error; the process never falls back to the other implementation. Backend selection is not changed in response to a transient error.

## Independent side-by-side instances

By default, the installer and runtime continue to use their existing locations:

| Data | Linux/macOS default | Windows default |
|---|---|---|
| App/workspace config | `~/.config/sphinx` | `%LOCALAPPDATA%/Sphinx` |
| SQLite, logs, diagnostics, browser profile root | `~/.local/share/sphinx` | `%LOCALAPPDATA%/Sphinx` |
| MCP port | `38700` | `38700` |

For side-by-side operation, set **both** directory overrides on each process. The values must be absolute paths. Each configuration must also have a different `mcp.port`.

Example Playwright instance:

```bash
SPHINX_CONFIG_DIR="$HOME/.config/sphinx-playwright" \
SPHINX_DATA_DIR="$HOME/.local/share/sphinx-playwright" \
sphinx
```

Example API instance:

```bash
SPHINX_CONFIG_DIR="$HOME/.config/sphinx-api" \
SPHINX_DATA_DIR="$HOME/.local/share/sphinx-api" \
sphinx api
```

Set `mcp.port` to `38700` in the Playwright `sphinx.json` and `38701` in the API `sphinx.json` (or any two free ports). The two `workspace.json` files must identify the intended Slack workspace and current user. If `browserProfileDirectory` is set explicitly in a Playwright workspace file, it must be an absolute path unique to that instance; otherwise the profile defaults below that instance's `SPHINX_DATA_DIR`. API mode does not start or use a browser profile. Do not copy one instance's SQLite database, logs or Playwright profile into the other instance's data directory.

The environment overrides are honored consistently by the installer, `scripts/sphinx.sh`, runtime config lookup and diagnostics paths:

- `SPHINX_CONFIG_DIR`: directory containing `sphinx.json` and `workspace.json`.
- `SPHINX_DATA_DIR`: directory containing SQLite databases, logs, crash/diagnostic state and the Playwright profile root.

Windows Git Bash callers may pass paths understood by `cygpath`; the launcher/installer converts them to Windows paths before starting the JVM. Without overrides, existing paths are unchanged.

### Credentials and profiles stay separate

Playwright authentication remains in the configured browser profile. API authentication uses the operating system credential store (Windows Credential Manager, macOS Keychain or Linux Secret Service) and selects the account by the exact `workspace.id:currentUserId` pair from that instance's workspace configuration. API mode does not read browser storage; Playwright mode does not read API tokens from the OS vault.

The native credential vault is per OS user and keyed by workspace/user identity, not by `SPHINX_DATA_DIR`. Two API instances for the same Slack user therefore refer to the same protected OS credential record, while their database, cache, logs, MCP port and application configuration remain separate. `sphinx api accounts` displays identity and scope counts only; it never prints tokens.

### Backend identity and diagnostics

The Desktop startup status explicitly says either:

- `Playwright Slack backend selected`
- `Kotlin Slack API backend selected. No browser session was started.`

The lifecycle log records `SLACK_BACKEND_PLAYWRIGHT_SELECTED` or
`SLACK_BACKEND_API_SELECTED`. Logs, crash state and SQLite live below the selected
`SPHINX_DATA_DIR`, so simultaneous instances do not write to the same diagnostic or
application-data files. Diagnostic records contain the backend selection event, not OAuth
tokens or the contents of configuration files.

## API OAuth and scopes

Complete the one-time Slack app setup and user OAuth consent described in
[Slack API user OAuth](slack-api-oauth.md). API mode uses a public-client PKCE flow and
user scopes only; no bot token or browser-profile cookie reuse is involved.

Requested scopes are versioned in the repository's `SlackOAuthScopeMatrix.kt`. A new API
capability must add its documented user scope through a reviewed change. An API account
missing a required scope receives a typed `SLACK_MISSING_SCOPE` result; it is not silently
retried through Playwright.

## Feature support and gaps

The shared facade keeps MCP tools stable, but support is capability-specific:

- API backend: OAuth user/token lifecycle, directory resolution, conversation history and
  threads, message search/permalinks, guarded sends/replies/reactions, and the workspace
  feature slices listed in the parent acceptance matrix as they merge.
- Playwright backend: existing browser-backed reads, watcher and guarded UI operations.
- API-only read operations in Playwright mode return `UNSUPPORTED_CAPABILITY`; they do not
  issue Web API requests.
- Recent-message watcher intake and public guarded mark-as-read are not claimed as API
  parity merely because low-level Slack endpoints exist. See the [API acceptance matrix](slack-api-acceptance-matrix-427.md).

The same MCP catalogue is not a claim that every tool succeeds on every backend. Capability
results and exact acceptance evidence are authoritative.

## Upgrade safety and rollback

- Installer upgrades preserve existing app configuration and workspace configuration.
  The legacy combined config migration remains one-way and does not rewrite an existing
  split installation.
- No existing MCP tool names, URLs or client configuration are migrated or renamed.
- The API backend is opt-in. The default `sphinx` command remains Playwright.
- To roll back, stop the API instance and run `sphinx` with the original/default config and
  data directories. Do not delete the OS credential record or Playwright browser profile
  as part of routine rollback.
- The API directory/data overrides are process-scoped environment variables. Removing them
  returns the CLI/runtime to the historical default directories; it does not copy or merge
  state between instances.

## Future migration is a separate decision

Sphinx will not automatically migrate or deprecate Playwright. Any future migration needs
all of the following, tracked and approved separately:

1. Full MCP contract parity for the required tool catalogue, JSON schemas, normalized
   results and error envelopes.
2. Live read-only acceptance in a disposable/authorized Slack workspace for each required
   conversation type and feature.
3. Separately opted-in live mutation acceptance with allowlist, durable audit and verified
   no-retry behavior.
4. A documented reliability period with representative production usage and diagnostics.
5. Explicit operator sign-off, rollback rehearsal and a separately reviewed ADR/issue.

Until those gates are met, Playwright remains supported and the default. There is no
automatic migration, silent backend switch or Playwright deprecation in this change.
