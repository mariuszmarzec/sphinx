# Shared Slack workspace-feature MCP tools

This document describes the provider-neutral, read-only MCP surface for personal Slack to-dos and user groups.

## Shared tool catalogue

The same tool names, input schemas and read-only annotations are registered for both startup-selected Slack backends:

| MCP tool | Purpose | Important inputs |
| --- | --- | --- |
| `sphinx_list_todos` | List personal to-dos, including manually-created items and saved messages/files | `status`, `sortBy`, `sortDirection`, `pageSize`, `cursor` |
| `sphinx_list_user_groups` | List workspace user groups | `includeDisabled`, `includeUsers`, `includeCount` |
| `sphinx_list_user_group_members` | Read member IDs for one exact user group | `userGroupId` |

All tools accept optional `providerId` and `workspaceId` guards. A supplied workspace or provider that does not match the selected runtime is rejected.

## Capability advertisement

Capability advertisement is optimistic and identical in both implementations: every `ConnectorCapability` remains advertised, including operations that one backend or the current OAuth account cannot yet execute. The no-OAuth API bootstrap also keeps the complete capability set so the MCP tools do not disappear before login.

A capability flag is not an authorization grant and does not claim that a provider operation is implemented. Unsupported operations and missing scopes are reported at invocation time as typed errors (`UNSUPPORTED_CAPABILITY`, `AUTHENTICATION_REQUIRED`, `SLACK_MISSING_SCOPE`, or a provider-specific unavailable result). There is no hidden backend switch or fallback.

## Backend behavior

The runtime selects one implementation at process startup. The default `sphinx` command selects Playwright; `sphinx api` selects the official Slack Web API adapter.

- **API backend:** these reads use the selected OAuth account. Listing personal todos requires the `todos:read` user scope. Listing user groups and group members requires `usergroups:read`.
- **Playwright backend:** the tools remain present in the shared catalogue but return `UNSUPPORTED_CAPABILITY`. They do not attempt an API request and do not switch backend.
- **No connected API account:** the API bootstrap returns an actionable `AUTHENTICATION_REQUIRED` error without borrowing the Playwright browser session.
- **Missing OAuth scope or provider failures:** return typed errors; they are not represented as empty results.

## Pagination and safety

Todo listing is bounded to 1–50 items per page. The `cursor` is opaque and must be passed back unchanged. The result reports `isComplete`, `nextCursor` and `pagesFetched`; a consumer must not interpret a partial page as a complete inventory.

The three MCP tools are annotated read-only, non-destructive and idempotent. User-group membership changes and todo mutations are deliberately not exposed through this shared MCP surface. Those lower-level API operations require separate shared authorization, audit and confirmation design before they can be registered.

## Offline acceptance coverage

The JVM test suite exercises:

- API adapter mapping for todos, user groups and member IDs using a fake Slack Web API server.
- Execution of all three read tools through a local MCP host.
- Identical tool names, JSON schemas and safety annotations for API and Playwright application adapters.
- Explicit `UNSUPPORTED_CAPABILITY` results from Playwright and `AUTHENTICATION_REQUIRED` when API OAuth is not configured.

These tests use local fixtures/fake HTTP responses. They do not claim a live Slack workspace acceptance run.
