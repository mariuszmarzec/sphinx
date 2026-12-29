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

## Important rollout boundary

This format and migrator define the workspace-only target and safely extract
the data. The application runtime must be switched to read `workspace.json`
and repository-owned Slack defaults as a separate cutover; do not delete the
legacy `sphinx.json` until that runtime cutover has been verified. This tool
does not silently rewrite the old file or claim that the runtime has already
switched formats.
