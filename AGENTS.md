# Agent instructions

## Specification and project documentation
- Start with [the Sphinx specification workflow](.specification/README.md).
- Treat `.specification/` as the existing source of truth for requirements,
  specs, decisions, and implementation status. Follow its configuration and
  established SDD lifecycle; do not create a parallel specification system.
- Consult [architecture](docs/architecture.md),
  [operations runbook](docs/operations-runbook.md), and the relevant
  topic-specific guide under `docs/` before changing the corresponding area.
- Keep specifications and implementation status synchronized when a change
  affects requirements, scope, decisions, or delivery state.
- Do not commit credentials, workspace captures containing secrets, or
  machine-specific runtime state.

## MCP tool discovery
- Treat the presence of `capabilities.tools` as the server's declaration that it supports tools; its object contents are capability metadata, not the tool catalogue. An empty `capabilities.tools: {}` is valid and does not mean there are no tools.
- Always call MCP `tools/list` and use the exact returned `tools[].name` values. Do not infer the catalogue from `initialize` or invent names such as `mcp__sphinx__resolve_destination`.
- Sphinx keeps legacy `sphinx_*` names and also exposes concise aliases `resolve_destination`, `prepare_manual_send`, `send_message`, and `modify_emoji_reaction` for MCP clients that already namespace tools by server ID. In OpenCode's default Code Mode, use `tools.sphinx.resolve_destination(...)` and `tools.sphinx.prepare_manual_send(...)`; with `codemode: false`, the flat names receive the server prefix.
- `sphinx_providers_health` is the always-registered baseline tool. If it is absent from `tools/list`, investigate the endpoint, running Sphinx build, MCP transport/handshake or client-side catalogue rather than blaming the outbound allowlist.

## Documentation sync
For every implementation change, check whether the existing specification,
decision records, implementation status, architecture guide, runbooks, or
topic-specific documentation would become incomplete or misleading. Update the
canonical existing page in the same change when needed. Behavior-neutral
refactors do not require documentation churn if the contract remains accurate;
state why in the completion summary.

Before finishing, report verification and the specification/documentation
paths changed (or why no update was required).
