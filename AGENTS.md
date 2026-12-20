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

## Documentation sync
For every implementation change, check whether the existing specification,
decision records, implementation status, architecture guide, runbooks, or
topic-specific documentation would become incomplete or misleading. Update the
canonical existing page in the same change when needed. Behavior-neutral
refactors do not require documentation churn if the contract remains accurate;
state why in the completion summary.

Before finishing, report verification and the specification/documentation
paths changed (or why no update was required).
