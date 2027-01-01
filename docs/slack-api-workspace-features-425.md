# Slack API workspace features: personal to-dos and user groups

Parent: [#415](https://github.com/mariuszmarzec/sphinx/issues/415)  
Implementation slice: [#425](https://github.com/mariuszmarzec/sphinx/issues/425)

This document describes the documented Slack Web API operations used by Sphinx's
user-token backend. It does not describe browser scraping, undocumented Edge endpoints,
or a Playwright fallback.

## Endpoint and scope matrix

| Capability | Slack method | HTTP | User scope | Result / restriction |
|---|---|---:|---|---|
| List personal to-dos | `todos.list` | POST | `todos:read` | Lists the authenticated user's to-dos, including saved messages/files and manual tasks. Supports status filter, sort and cursor pagination; API limit is at most 50 per page. |
| Create personal or message to-do | `todos.create` | POST | `todos:write` | Creates a free-text task or a to-do sourced from an accessible message using both channel ID and message timestamp. |
| Update one to-do | `todos.update` | POST | `todos:write` | Updates supported fields such as status, due date, snooze time and manual-task title. Due date `0` clears the date. |
| List workspace user groups | `usergroups.list` | GET | `usergroups:read` | Returns workspace groups; optional flags control disabled groups, member IDs and counts. This method does not expose cursor pagination or a limit parameter. |
| List group members | `usergroups.users.list` | GET | `usergroups:read` | Returns the current member IDs for one group. Sphinx derives current-user membership from this list. |
| Create user group | `usergroups.create` | POST | `usergroups:write` | Creates a group with name and optional handle, description and channel assignments. |
| Update group metadata | `usergroups.update` | POST | `usergroups:write` | Updates the named group and optional metadata/channel fields. |
| Replace group members | `usergroups.users.update` | POST | `usergroups:write` | Replaces the complete membership set. This is not an additive operation. Workspace user-group management must be enabled for the acting user. |

The OAuth matrix requests **user scopes only**. Sphinx does not request bot scopes for
this public-client PKCE flow. Slack API `missing_scope` errors remain typed and include
the missing scope names; the user must reconnect the account after granting the required
permissions.

## Personal to-dos and saved items

Slack's current personal saved-items experience is represented through the to-dos API.
The adapter uses `todos.list` to enumerate to-dos of the authenticated user and preserves
source metadata such as message channel/timestamp, file ID, permalink, due/completed dates
and status. It does not expose other users' private to-dos.

Supported list statuses are `pending`, `completed`, `snoozed` and `all`. Sphinx defaults
to `all` so completed records are not silently hidden. Slack cursor values are opaque;
the shared paginator preserves them unchanged and reports incomplete results when its
configured page bound is reached.

The adapter uses `todos.create` for a free-text personal task or a message-sourced saved
item. Message-sourced creation requires both `channel_id` and `message_ts`; it is not
combined with a manual title. Slack rejects a duplicate save of the same message.

The adapter uses `todos.update` for one-item changes. It validates status and timestamp
inputs before sending a mutation. A due date of Unix timestamp `0` clears the due date;
omitting the argument leaves the due date unchanged. Snoozing requires a positive
`date_snoozed_until` value. Updating a manual todo title is bounded to the API's title
length limit.

### Explicitly unsupported

- There is no documented `todos.delete` endpoint. Sphinx does not emulate deletion by
  changing status or by using an undocumented endpoint.
- There is no documented `todos.clear_completed` bulk operation. Completed records are
  retained and can be filtered by requesting `status=completed` or `status=all`.
- Legacy `stars.list` is deprecated and does not provide a complete view of the current
  saved-items experience. Sphinx does not use it as a fallback.
- Salesforce-backed to-dos may permit fewer updates than personal/manual to-dos. Slack's
  response is authoritative; Sphinx surfaces unsupported/missing-scope errors rather than
  pretending an update succeeded.

## User groups

Sphinx uses the official `usergroups.*` methods. The group-list method is a single
non-paginated read according to its Web API contract. Member IDs are included only when
requested and actually present in the returned payload; no member list is inferred from
message history.

Metadata create/update operations are separate, non-retrying writes. Missing scope and
workspace feature restrictions are surfaced as typed errors.

### Membership replacement safety

Slack's `usergroups.users.update` replaces the group's entire membership list. It does
not append or remove a single member. Sphinx's low-level adapter therefore requires all
of the following before a replacement:

1. A previously observed exact member-ID set supplied as `expectedCurrentMemberIds`.
2. A non-empty new member-ID set.
3. The exact phrase `REPLACE_MEMBERS:<usergroup-id>`.
4. A fresh read of current members that still matches the supplied snapshot.
5. A non-retrying mutation followed by a read-back that must equal the requested set.

If the live membership differs from the caller's snapshot, the replacement is rejected
before any mutation. This prevents overwriting another administrator's intervening change.
The MCP/application layer must still apply its normal authorization and audit policy before
exposing this operation to an agent or user.

## Transport and error handling

All reads are explicitly marked `READ_ONLY` and use the shared bounded read retry,
rate-limit and cursor machinery. All create/update/membership operations are marked
`MUTATING`; the transport never retries them after an ambiguous response. Error response
bodies, tokens and raw request payloads are not copied into logs or exception text.

## Common MCP read facade (#426)

The shared `SlackApplicationApi` contract exposes these read-only MCP tools in the same
catalogue for both backend modes:

- `sphinx_list_todos` — list the authenticated user's items with status, sort, page size
  and an opaque continuation cursor.
- `sphinx_list_user_groups` — list workspace groups with optional member IDs/counts.
- `sphinx_list_user_group_members` — read the member IDs for one exact group.

API mode delegates to the Kotlin Web API client. Playwright mode returns an explicit
`UNSUPPORTED_CAPABILITY` result for these API-only reads; it never falls back to HTTP or
changes the selected backend. The MCP tools are annotated read-only.

Todo creation/updates and user-group create/update/membership replacement remain low-level
client capabilities only. They are intentionally not exposed through MCP until a shared
workspace-mutation authorization and durable-audit policy is integrated. The low-level
membership replacement still requires an explicit confirmation phrase, a current-member
snapshot match and post-write read-back.

## Acceptance boundary

The Kotlin client, offline HTTP contract tests, application adapter and shared read-tool
catalogue cover the supported operations. This is not evidence of live Slack workspace
acceptance. Exact-head CI and live opt-in acceptance remain separate parent-plan gates.
