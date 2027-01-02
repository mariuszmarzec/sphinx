# Slack API implementation status update (#415)

**Reviewed:** 2027-01-02

This note supplements `.specification/implementation-status.md`. It distinguishes merged implementation slices from the remaining end-to-end and live-acceptance gates.

## Implemented and merged slices

- **OAuth v2 and credential lifecycle — #418.** User OAuth, callback handling, workspace/account credentials and OS credential storage are in the API startup path.
- **Web API transport — #419.** Typed transport errors, scope metadata, bounded pagination, rate limits and conservative retries are implemented. Mutations are not blindly retried.
- **Directory and resolution — #420.** User and conversation resolution is workspace-scoped and handles channels, 1:1 DMs and MPIMs.
- **Guarded writes — #458.** API message/reply and reaction mutations use the shared outbound authorization and audit path. Mutation retries remain disabled; runtime flags and exact-target authorization still govern execution.
- **Unread inventory — #460.** API mode reads a bounded conversation inventory with explicit READ/UNREAD/UNKNOWN states and completeness/error metadata. This does not implement a public mark-as-read operation.
- **Todos and user groups — #464.** The low-level API client supports personal todo list/create/update with cursor pagination, user-group list/create/update/member reads and guarded membership replacement. Todo/group writes are not registered as common MCP tools.
- **Side-by-side backends — #463.** Standard `sphinx` remains Playwright; `sphinx api` selects the API implementation at process startup. Config, data, logs and MCP ports are independently configurable. There is no implicit backend fallback.

## Shared MCP surface

- **Acceptance map — #462.** Documents offline and live acceptance coverage and makes the distinction between mocked API success and real-workspace evidence explicit.
- **Shared todo/group reads — #467 (open).** Adds `sphinx_list_todos`, `sphinx_list_user_groups` and `sphinx_list_user_group_members` to the same catalogue for both backends. API mode uses the OAuth Web API client; Playwright returns an explicit `UNSUPPORTED_CAPABILITY`. API bootstrap preserves the catalogue before OAuth login and operations return typed authentication/scope errors. The API/Playwright names, schemas and safety annotations are tested for parity.

History/thread and message-search API adapters are present in the shared application layer. Their issue-level acceptance remains open until the complete fixture, parity and opt-in live gates below are met.

## Remaining acceptance gaps

- Full API/Playwright contract parity for all public Slack operations, including normalized outputs and error envelopes, is tracked by #427.
- An opt-in live comparison against an explicitly selected disposable workspace is still required. Offline fixtures do not prove live Slack permissions, token scopes or provider behavior.
- Public guarded mark-as-read is not exposed as a common MCP operation. A low-level API transport method does not by itself satisfy the application-level authorization, audit and operator-intent contract.
- API-mode recent-message intake and exhaustive conversation/thread coverage still need explicit parity and acceptance evidence.
- A future Playwright migration or removal requires a separate approval after parity, live acceptance, a reliability period, operator sign-off and rollback rehearsal. #463 intentionally keeps Playwright as the default.

## Safety boundary

All mutation paths must continue to use exact workspace/conversation/message identity, the shared outbound allowlist and authorization, durable audit/denial recording, and non-retrying mutation transport. API capability advertisement is optimistic and does not grant authorization or prove an operation is implemented; unavailable operations and missing scopes must return typed errors.

No live Slack workspace acceptance or live Slack mutation is claimed by this documentation.
