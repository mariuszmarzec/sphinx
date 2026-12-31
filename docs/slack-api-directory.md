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

## Current implementation boundary

This connector-level slice adds the shared resolver, typed outcomes, cursor paging, cache
integration and offline fake-server tests. The Desktop/MCP adapter and CLI commands that
consume this resolver remain tracked as the integration portion of #420; until they are
wired, API mode continues to fail closed for those public operations and never falls back
to Playwright.
