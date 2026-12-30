# ADR-001: Provider-neutral connector boundary and local MCP hosting

**Status:** Superseded in part by ADR-003 on 2026-12-30  
**Date:** 2026-11-16

## Context

Sphinx currently has a Slack Playwright intake path. The next milestone needs provider-neutral MCP tools and future Teams support without coupling core/application logic to Slack.

## Decision

1. Define provider-neutral references for provider, workspace, user, conversation, message, thread and attachment.
2. Define application ports for recent messages, conversation history, destination resolution and outbound messages.
3. Each connector declares capabilities. Unsupported operations return typed errors.
4. The existing Slack Playwright connector remains UI-only. A second, independent Kotlin Slack Web API backend and startup selection behind one MCP facade are governed by [ADR-003](ADR-003-single-mcp-facade-startup-selected-slack-backend.md). Teams implementation is not part of this milestone.
5. MCP tools depend only on application ports and normalized domain models.
6. Host MCP as a local Sphinx service using MCP Streamable HTTP bound to IPv4 loopback only. Reject remote binding and enforce DNS-rebinding, Host and Origin checks. Do not require bearer authentication; access is intentionally available to local processes on the same machine.
7. The running Sphinx service owns the persistent browser profile. MCP refresh and background polling use one scan coordinator to prevent concurrent Playwright access.

## Canonical destination identity

`<provider>://<workspace-id>/<destination-kind>/<destination-id>`

Only stable provider/workspace/user/channel IDs are used for authorization. Display names are presentation/resolution data only.

## Consequences

- Teams later requires a connector plus contract tests, not new MCP tools.
- MCP is local-only; remote network exposure requires a separate approved requirement.
- The process needs a single profile/scan owner.
