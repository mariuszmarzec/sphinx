# ADR-002: Outbound authorization and opt-in automation

**Status:** Proposed in Specification PR #20; security policy approved by operator on 2026-11-16  
**Date:** 2026-11-16

## Shared regex allowlist

- Every provider send passes through one shared application authorization service.
- Empty/missing allowlist denies all.
- Invalid patterns/rules are not silently skipped; outbound becomes invalid/deny-all and a visible diagnostic is produced.
- Regex matches the complete canonical destination `<provider>://<workspace-id>/<kind>/<stable-id>`.
- Display names do not authorize.
- Use a linear-time safe regex engine (prefer RE2/J on JVM) or prove equivalent ReDoS resistance.

## Manual MCP sends

- MCP prepares a pending message without provider side effect.
- Sphinx shows exact destination, thread and body to the operator.
- Only explicit confirmation in Sphinx UI authorizes send.
- Confirmation is single-use, expires after five minutes and is bound to exact destination/body.
- Re-check allowlist immediately before send.

## Autonomous messages/replies

- Autonomous agent messages and automatic replies are allowed capabilities.
- `automaticMessages.enabled` and `automaticReplies.enabled` default to false; missing values are also false.
- The switches are independent.
- Disabled mode may collect, classify and create drafts/tasks but cannot send automatically.
- When explicitly enabled, automation may send without per-message confirmation, because the operator opted in through configuration.
- Every send remains subject to the shared allowlist and audit.
- Require idempotency, rate limits, self-echo suppression, loop protection and a global outbound emergency disable.

## Consequences

Manual and autonomous operations are separate. A configured automation switch never grants a connector bypass around authorization. Fresh/default Sphinx installations cannot autonomously send messages.
