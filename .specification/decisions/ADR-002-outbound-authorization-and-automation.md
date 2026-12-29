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

- The allowlist is the default authorization boundary for manual sends.
- When a resolved destination matches a canonical-address regex or a workspace/kind-scoped Slack name regex, `sphinx_send_message` sends it through the already-open, verified composer without a Desktop confirmation dialog. Durable audit and the final policy check remain mandatory.
- When the destination does not match (`NO_MATCH`), a valid and non-empty allowlist may route the exact destination/body to a short-lived Sphinx Desktop review proposal. Empty or invalid policy never creates an approval proposal and always denies sending.
- Only explicit confirmation in Sphinx UI authorizes the non-matching one-time exception. The token is single-use, expires after five minutes and is bound to exact destination/body; it is never exposed to MCP.
- A manual exception is audited as `MANUAL_OPERATOR_APPROVAL`. The policy must still be valid and non-empty at confirmation and immediately before the send click.
- The provider still sends only through the already-open exact conversation and validated composer; approval does not grant navigation, retry or thread-reply capability.
- A thread reply is authorized against the canonical channel destination, exactly like a top-level channel message. If that channel matches the allowlist, the reply is sent directly without Desktop confirmation; if it does not match, the reply is denied and no one-time approval proposal is created. The thread feature flag, exact-root/composer checks, final policy revalidation and durable audit remain mandatory.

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
