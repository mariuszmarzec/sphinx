# Slack emoji reactions — acceptance-to-test mapping

**Scope:** post-1.0 follow-up for issue [#193](https://github.com/mariuszmarzec/sphinx/issues/193), implemented in [PR #269](https://github.com/mariuszmarzec/sphinx/pull/269).

**Evidence status:** offline-only. No live Slack session was opened and no real Slack reaction was added or removed. Live mutation remains **NOT RUN / BLOCKED** until the operator designates one harmless test message by workspace, conversation, message ID/timestamp and emoji.

## Acceptance mapping

| Acceptance criterion | Implementation boundary | Offline regression evidence | Status |
|---|---|---|---|
| Provider-neutral ADD/REMOVE command, exact message identity and connector capability | `core/domain/Messaging.kt`; `core/application/MessagingPorts.kt` | `MessagingConnectorContractTest`; SQLite payload/restart tests | PASS |
| ADD and REMOVE only against the already-open exact workspace + conversation + message, including conversation kind | `PlaywrightSlackMessageSource.modifyReactionFromActiveConversation`; route, workspace, conversation ID and conversation kind are rechecked throughout the click lifecycle | `adds the requested reaction through the picker and reports added`; `removes the operator reaction by clicking the chip and reports removed`; `refuses the exact route when the supplied conversation kind does not match the visible Slack row`; workspace/conversation/message mismatch tests | PASS |
| Positive READ evidence; unread or UNKNOWN is never mutated | Explicit sidebar READ-state gate; no navigation or target discovery | `refuses a reaction when the conversation is unread`; `refuses a reaction when the conversation read state is unknown`; exact target visibility and duplicate target tests | PASS |
| Idempotent ADD/REMOVE without blind toggling and exact UI click cardinality | Current operator-owned reaction state read before action; ADD opens picker and selects once (2 clicks), REMOVE clicks once (1 click), no-op clicks zero times | `already held reaction is an idempotent no-op without any provider click`; `removing an absent reaction is an idempotent no-op without any provider click`; add/remove sequence test; click-counter assertions for ADD=2, REMOVE=1, no-op=0 | PASS |
| Fail-closed selectors, unique picker ownership, ambiguity and disabled-control handling | Optional complete evidence-backed selector profile; capability absent by default | `reaction capability requires the complete selector set and the read-state gate`; ambiguous chips/picker entries; picker bound to wrong message/conversation; `does not authorize a disabled add reaction button`; `does not authorize ambiguous duplicate add reaction buttons`; disabled picker entry; `reaction capability requires the complete selector set and the read-state gate` | PASS |
| Failed/ambiguous clicks are not retried or falsely reported as success | Single provider-side click; verify post-state; durable CONFIRMING is non-retryable | `does not retry or report success when the picker click fails after Slack changes the state`; `confirming claim survives restart and remains non retryable`; Desktop panel exposes no retry action while CONFIRMING | PASS |
| MCP operation is explicit, non-read-only and prepare-only; Desktop owns confirmation; later MCP replay returns the stored terminal outcome without a second provider call | `sphinx_modify_emoji_reaction` registers only when the reaction capability and proposal service exist; terminal replay includes `changed`/`postActionState`, while an in-flight `CONFIRMING` replay is unknown and non-retryable | `reaction MCP tool prepares only and confirmation rechecks a reloaded allowlist`; terminal MCP replay returns `CONSUMED`/`changed=true`/`postActionState=added` and provider call count stays one; Desktop replay/unknown-state behavior | PASS |
| Outbound allowlist and durable audit are checked again at confirmation/provider boundary, with the exact target message retained | Shared connector authorization, final pre-click policy callback, message ID in the existing sanitized audit field | `reaction audit retains the exact target message identity across restart`; MCP allowlist-reload test; `a final outbound denial prevents the reaction click`; `reactionCapableConnectorDoesNotInvokeProviderWhenAllowedAuditCannotBePersisted` | PASS |
| requestId replay, payload conflict, concurrent preparation/claim and terminal result durability | Workspace-scoped SQLite key; payload fingerprint; CAS claim; terminal statuses retained | `same request replays while a different exact message conflicts`; concurrent prepare and atomic claim tests; `claim is single use and consumed result is durable`; `claim is single use and consumed result remains durable after ninety one days` | PASS |
| Proposal expiry and cancellation are terminal | Five-minute maximum proposal TTL; cancel/expiry CAS | `claim expires at deadline and cannot be revived`; `pending cancellation is terminal and does not claim provider operation` | PASS |
| Reaction action does not trigger watcher/intake work | Dedicated source operation does not call scan or intake | `reaction modification does not trigger another watcher scan lifecycle` | PASS |
| Operator review displays exact target and has no confirm/cancel controls after claim | Desktop proposal panel | `confirm and cancel forward the exact workspace and request identity`; `confirming proposal explains unknown outcome and exposes no retry action` | PASS |
| Live Slack UI and harmless test-message mutation | Operator-designated dedicated target required; no target may be invented | No live test is authorized or claimed | NOT RUN / BLOCKED |

## Operational defaults and limitations

The optional profile is read from `slack.selectors.reactions`. Required captured fields are:

- `containerSelector`, `reactionButtonSelector`, `reactionEmojiAttribute`, and `operatorReactedIndicatorSelector`;
- `addReactionButtonSelector`;
- `pickerRootSelector`, `pickerEmojiSelector`, `pickerEmojiAttribute`;
- `pickerMessageIdAttribute` and `pickerConversationIdAttribute`.

The reaction capability also requires `slack.selectors.messageConversationIdAttribute` and the complete positive read-state tuple `conversationReadStateAttribute`, `conversationReadValue`, `conversationUnreadValue`. Partial selector profiles are rejected and missing profiles leave the capability disabled. No selector values are shipped or guessed.

**Empty reaction state requirement:** `containerSelector` must identify exactly one reaction region inside the exact message even when that region contains no chips. An absent or ambiguous region is UNKNOWN, not proof that the operator has no reaction. The implementation therefore fails closed rather than adding a reaction when it cannot read the existing state.

- The outbound allowlist remains deny-all when empty or absent.
- MCP prepares a local proposal only. The actual operation is available only through the explicit Desktop Confirm path.
- A proposal moves durably to `CONFIRMING` before the provider call. If the process crashes or the result is ambiguous, the action is not automatically retried.
- SQLite proposal rows are retained indefinitely in this implementation; the regression suite verifies that a terminal request remains replayable after 91 days. No automatic deletion is implemented.
- Offline fixtures prove application behavior against synthetic DOM only. They do not prove compatibility with the current live Slack DOM or verify a live mutation.
- Reaction selectors are optional, have no guessed defaults and must be captured from the actual Slack DOM before the capability can register.
- The outbound allowlist remains deny-all when empty or absent.
- MCP prepares a local proposal only. The actual operation is available only through the explicit Desktop Confirm path.
- A proposal moves durably to `CONFIRMING` before the provider call. If the process crashes or the result is ambiguous, the action is not automatically retried.
- SQLite proposal rows are retained indefinitely in this implementation; the regression suite verifies that a terminal request remains replayable after 91 days. No automatic deletion is implemented.
- Offline fixtures prove application behavior against synthetic DOM only. They do not prove compatibility with the current live Slack DOM or verify a live mutation.
