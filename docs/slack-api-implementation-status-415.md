# Slack API implementation status update (#415)

This note supplements `.specification/implementation-status.md` without replacing the existing SDD registry row.

## Implemented API backend slices

- OAuth v2 user authentication and credential lifecycle: #418.
- Kotlin Slack Web API transport, typed errors, scopes, pagination, rate limits and conservative retries: #419.
- User/conversation directory and resolution, including IM/MPIM: #420.
- Conversation history and thread replies across channels, DMs and MPIMs: #421.
- Message search and permalink resolution: #422.
- Guarded message sends, thread replies and reactions through shared outbound policy/audit: #423, pending final exact-head Build validation in PR #455.

The shared MCP facade/tool catalogue remains the public interface; Playwright and API remain independent implementations selected at startup. No implicit fallback is permitted.

## Explicit remaining gaps

- Recent-message intake in API mode.
- Unread conversation/message retrieval in API mode.
- Public guarded mark-as-read application/MCP operation. The low-level `conversations.mark` transport does not constitute a public capability.
- Saved items and user-group operations.
- Full contract parity evidence, cross-backend fixtures/integration tests, live opt-in acceptance, and packaged installation/coexistence evidence.

API message/reaction mutations remain opt-in and default off. They must continue to use exact destination verification, the shared outbound allowlist/authorization, durable audit/denial recording, and non-retryable mutation transport. No live Slack mutation is claimed by this documentation update.
