# Workspace-only configuration migration

The workspace configuration is a separate, versioned JSON document. It owns
workspace identity, the authenticated browser profile location, intake
preferences, and workspace-scoped outbound authorization. It deliberately does
not contain Slack implementation details such as DOM selectors, capability
definitions, interaction strategies, polling/timeout tuning, or feature gates.

The target format is `config/sphinx.workspace.example.json`. A generated user
configuration is normally stored at `~/.config/sphinx/workspace.json`.

## Migration

The migration tool extracts only workspace-owned values from the legacy
`~/.config/sphinx/sphinx.json`:

- Slack workspace name, ID and URL, plus the configured current user ID;
- browser profile directory and workspace-scoped navigation attestation;
- optional initial conversation URL and the user's leave-unseen-messages-unread
  preference;
- DM/group-DM/@here intake preferences;
- outbound regex and Slack-name allowlists, because these are security policy
  scoped to the user's workspace.

Everything else is intentionally excluded. In particular, legacy
`slack.selectors`, `slack.sendMessagesEnabled`, `slack.threadRepliesEnabled`,
polling/timeout settings, MCP settings and Manul command settings are not copied.

The migration is non-destructive: it never edits or removes the source file.
It previews the exact result by default.

Preview:

```bash
python3 scripts/migrate-sphinx-workspace-config.py
```

Write the new file:

```bash
python3 scripts/migrate-sphinx-workspace-config.py --apply
```

Use a custom source or destination:

```bash
python3 scripts/migrate-sphinx-workspace-config.py \
  --source ~/.config/sphinx/sphinx.json \
  --output ~/.config/sphinx/workspace.json
```

An existing destination is never overwritten implicitly. To replace it, pass
`--force`; the previous destination is copied to a timestamped backup first.
The output file is created with owner-only permissions (0600).

Run the standalone migration tests with:

```bash
python3 -m unittest scripts/test_migrate_sphinx_workspace_config.py
```

## Runtime ownership and final cutover

The Desktop runtime now reads `workspace.json` for provider/workspace identity,
intake preferences and workspace security. It loads Slack selectors, scan
policy, timeouts and capability flags from the checked-in classpath resources:

- `connectors/slack/src/main/resources/slack/slack-implementation.json`
- `connectors/slack/src/main/resources/slack/mock-implementation.json`

The user workspace file cannot override implementation keys. Legacy
`slack`, `selectors`, `pollIntervalMillis` and user-supplied capability flags
are ignored by the runtime.

The repository-owned Slack profile enables every implemented outbound connector
capability whose captured selector profile is complete by default:
`sendMessagesEnabled=true` and `threadRepliesEnabled=true`. These flags make
the MCP tools available; they do not authorize a destination. The workspace
allowlist remains the authorization boundary and is still deny-all when missing,
empty or invalid. Each send/reply is checked against the exact canonical
destination and audited before/after the UI operation. Missing selector evidence
continues to disable the affected capability rather than guessing. Autonomous
messages and automatic replies remain separately disabled by default.

App-wide MCP, Manul and autonomous messaging settings remain in `sphinx.json`.

On installer upgrade, if `workspace.json` does not yet exist and the app
config still has the legacy combined schema, the installer runs the migrator
with `--apply --prune-source`. The source is copied to a timestamped backup
before old Slack implementation/security keys are removed from
`sphinx.json`. App-level MCP/Manul/automation settings are preserved.

Manual migration with pruning:

```bash
python3 scripts/migrate-sphinx-workspace-config.py \
  --source ~/.config/sphinx/sphinx.json \
  --output ~/.config/sphinx/workspace.json \
  --apply --prune-source
```

The standard `--apply` mode still keeps the source unchanged. The installer
only uses pruning after the workspace-only destination has been generated
successfully.

When `workspace.json` already exists from a prior non-destructive migration,
use the guarded source-only mode:

```bash
python3 scripts/migrate-sphinx-workspace-config.py \
  --source ~/.config/sphinx/sphinx.json \
  --output ~/.config/sphinx/workspace.json \
  --apply --prune-source-only
```

This mode first compares the workspace identity, intake preferences and
security allowlists in the existing destination with the values derived from
the source. A mismatch or missing destination blocks pruning. It then backs
up the original app config before removing the legacy Slack/security keys.
