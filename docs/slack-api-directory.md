# Slack API directory and conversation resolution

Issue: [#420](https://github.com/mariuszmarzec/sphinx/issues/420)

## Supported Slack methods

| Operation | Slack Web API | Auth requirement / behavior |
|---|---|---|
| Enumerate accessible users | `users.list` | User token with `users:read`; cursor-paged |
| Resolve exact user ID | `users.info` | User token with `users:read` |
| Resolve exact email | `users.lookupByEmail` | User token with `users:read.email`; missing scope remains a typed `MISSING_SCOPE` error |
| Enumerate conversations | `conversations.list` | Separately requests `public_channel`, `private_channel`, `im`, and `mpim` types with cursor pagination |
| Resume/open DM or MPIM | `conversations.open` | Uses canonical user IDs; `prevent_creation=true` by default; mutation is never automatically retried |

## Resolution semantics

The connector returns all best-ranked candidates rather than choosing an arbitrary match.
An exact username/display name/real name or email may still be ambiguous when several users
match. Results carry one of `UNIQUE`, `AMBIGUOUS`, `NOT_FOUND`, or `INCOMPLETE`.
A bounded page result with a remaining cursor is never represented as a definitive
not-found result.

Conversation records preserve an explicit kind: `CHANNEL`, `DIRECT_MESSAGE`, or
`GROUP_DIRECT_MESSAGE`. Public/private channel flags, archived state, membership state,
and member IDs are preserved only when Slack returns those fields. DM and MPIM are not
collapsed into channel records.

## Cache and visibility

The directory cache is isolated by workspace, keyed by operation and filters, and uses an
explicit TTL. Only complete pages are cached. A conversation open invalidates the workspace
directory cache. The API only returns conversations and users visible to the authenticated
Slack user; it cannot enumerate private conversations the user cannot access. Email lookup
does not silently fall back to a name search when its scope is missing.

## Shared application, MCP and CLI integration

The same `SlackApiDirectoryClient` is used by:

- `SlackApiDirectoryApplicationApi`, the API implementation of the existing
  `SlackApplicationApi` contract used by the shared MCP tool catalogue;
- `SlackApiDirectoryCommand`, exposed as `sphinx api users`,
  `sphinx api resolve`, `sphinx api conversations`, and `sphinx api open`.

Both adapters use `SlackApiDirectoryClientFactory` and the same exact workspace/user
account selector (`workspace.id:workspace.currentUserId`). When several OAuth accounts
are connected, the runtime never chooses the first account or falls back to Playwright.
Email addresses are used for matching but are not printed by the CLI.

Examples:

```bash
sphinx api users "Alex" --limit 20
sphinx api resolve user "U123456"
sphinx api resolve channel "engineering"
sphinx api resolve mpim "Alex,Sam"
sphinx api conversations all
sphinx api conversations im
sphinx api open U123456
sphinx api open U123456,U234567
```

Opening a DM/MPIM uses `prevent_creation=true` by default. A caller must explicitly add
`--allow-create` to opt into creating a new conversation.

The API application advertises only the three directory capabilities implemented here.
Conversation history, message sends, reactions, thread operations and navigation remain
explicitly unavailable in API mode until their adapters are implemented; they fail with
`SLACK_API_OPERATION_NOT_IMPLEMENTED` after authentication. Before a matching OAuth account
is configured, protected operations fail with `AUTHENTICATION_REQUIRED`. Neither state
falls back to the Playwright browser session.
