# ADR-003: One MCP facade with startup-selected Slack backends

**Status:** Accepted by operator on 2026-12-30  
**Source:** [Issue #415](https://github.com/mariuszmarzec/sphinx/issues/415)

## Context

Sphinx already exposes Slack operations through a local MCP server backed by a Playwright/UI connector. A second implementation based on the documented Slack Web API is being added in Kotlin and must be usable without replacing or weakening the existing browser implementation.

The MCP client should not need separate tool names, schemas or configuration for the two implementations.

## Decision

1. Sphinx exposes one stable Slack MCP facade. It owns tool registration, JSON schemas, input validation, normalized result shapes and stable error mapping.
2. The facade dispatches to a Slack application/backend interface. MCP code must not depend on Playwright DOM types or Slack Web API transport types.
3. Standard Sphinx startup selects the existing Playwright implementation.
4. The explicit `sphinx api` startup selects the independent Kotlin Slack Web API implementation.
5. The selected backend is immutable for the process lifetime. There is no implicit per-operation fallback, failover or cross-backend retry.
6. Both launch modes expose the same MCP Slack tool names and schemas. Missing authentication, scope or backend capability is returned as a typed operation error; tools are not silently omitted or represented by fabricated empty results.
7. The two backends remain independent implementations. The API backend does not launch or reuse the Playwright browser profile, cookies or authenticated session. The Playwright backend does not use Slack Web API requests.
8. Both modes may run at the same time as separate Sphinx processes, each with independent runtime and authentication state.
9. All API writes remain subject to Sphinx outbound allowlists, operator intent/confirmation, durable audit and no-blind-retry rules.
10. Replacing or removing Playwright is explicitly out of scope. A future migration requires demonstrated functional parity, successful live acceptance on real workflows, a stability period and a separate approved migration decision.

## Consequences

- Existing MCP clients keep one Slack interface when the operator changes the Sphinx startup mode.
- The API implementation can be built and validated independently against the existing tool contract.
- Capabilities may differ between backends, but those differences are reported at runtime through typed errors and safe health metadata.
- OAuth and Kotlin Web API transport are separate delivery steps; until configured, API-mode operations fail closed with `AUTHENTICATION_REQUIRED`.
- Tests must run the shared MCP contract against both implementations and retain the existing Playwright regression suite.
