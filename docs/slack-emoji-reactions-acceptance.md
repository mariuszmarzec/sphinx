# Slack emoji reactions — acceptance-to-test mapping

**Scope:** post-1.0 follow-up for issue [#193](https://github.com/mariuszmarzec/sphinx/issues/193), implemented in [PR #269](https://github.com/mariuszmarzec/sphinx/pull/269).

**Evidence status:** offline implementation verified; live UI structure is captured read-only in synthetic workspace `T0CJ373PAR1`. The positive READ code gate was completed in PR [#350](https://github.com/mariuszmarzec/sphinx/pull/350), merged as `e7a6e84f2e6eca63622e91bc19cdf0d875ceceb2`. This is an implementation fix, not live selector or mutation evidence. No reaction has been added or removed by Sphinx during acceptance. Live ADD/REMOVE remains **NOT RUN / NOT VERIFIED** until exact target identity, current READ evidence, live selectors, provider result and audit evidence are captured. Allowlisted MCP operations do not require a separate Desktop confirmation. See the [live Sphinx E2E runbook](live-slack-e2e-runbook.md).

**Current continuation fixture (2026-12-26):** Sphinx Lab workspace `T0CJ373PAR1`; already-existing Group DM `C0D14PH3BG8`; authenticated runtime browser profile `~/.local/share/sphinx/playwright-slack-profile`. For continuation issue #351, prove the previous worker is stopped and the profile is not in use before touching it. Preserve the profile and its browser storage. The separate capture-utility profiles are not substitutes for this runtime profile.

## Acceptance mapping

| Acceptance criterion | Implementation boundary | Offline regression evidence | Status |
|---|---|---|---|
| Provider-neutral ADD/REMOVE command, exact message identity and connector capability | `core/domain/Messaging.kt`; `core/application/MessagingPorts.kt` | `MessagingConnectorContractTest`; SQLite payload/restart tests | PASS |
| ADD and REMOVE only against the already-open exact workspace + conversation + message, including conversation kind | `PlaywrightSlackMessageSource.modifyReactionFromActiveConversation`; route, workspace, conversation ID and conversation kind are rechecked throughout the click lifecycle | `adds the requested reaction through the picker and reports added`; `removes the operator reaction by clicking the chip and reports removed`; `refuses the exact route when the supplied conversation kind does not match the visible Slack row`; workspace/conversation/message mismatch tests | PASS |
| Positive READ evidence; unread or UNKNOWN is never mutated | Explicit sidebar READ-state gate; no navigation or target discovery | `refuses a reaction when the conversation is unread`; `refuses a reaction when the conversation read state is unknown`; exact target visibility and duplicate target tests | PASS |
| Idempotent ADD/REMOVE without blind toggling and exact UI click cardinality | Current operator-owned reaction state read before action; ADD opens picker and selects once (2 clicks), REMOVE clicks once (1 click), no-op clicks zero times | `already held reaction is an idempotent no-op without any provider click`; `removing an absent reaction is an idempotent no-op without any provider click`; add/remove sequence test; click-counter assertions for ADD=2, REMOVE=1, no-op=0 | PASS |
| Fail-closed selectors, unique picker ownership, ambiguity and disabled-control handling; both observed Slack add-button labels | Optional complete evidence-backed selector profile; capability absent by default; exact selector may match the captured `Add reaction` or `Add a reaction` UI label | `reaction capability requires the complete selector set and the read-state gate`; `adds reaction when captured Slack add button uses Add a reaction label`; ambiguous chips/picker entries; picker bound to wrong message/conversation; disabled/duplicate add control; disabled picker entry | PASS |
| Failed/ambiguous clicks are not retried or falsely reported as success | Single provider-side click; verify post-state; durable CONFIRMING is non-retryable | `does not retry or report success when the picker click fails after Slack changes the state`; `confirming claim survives restart and remains non retryable`; Desktop panel exposes no retry action while CONFIRMING | PASS |
| MCP operation is explicit, destructive and idempotent; an exact allowlist match executes immediately without Desktop confirmation; replay returns the stored result without a second provider call | `sphinx_modify_emoji_reaction` calls `EmojiReactionProposalService.executeIfAllowlisted`; schema is `workspaceId` plus nested `message.conversation`/`message.id`; annotations are `readOnly=false`, `destructive=true`, `idempotent=true`, `openWorld=true`; durable CAS claims one provider attempt | `reaction MCP tool executes allowlisted targets directly and rechecks allowlist at click boundary`; core service tests prove direct execution/replay and deny-all behavior; terminal MCP replay returns the full `EmojiReactionResult` with provider invocation count one | PASS |
| Outbound allowlist and durable audit are checked at connector and UI boundaries, with the exact target retained on pre- and post-provider audit records | `CapabilityAwareMessagingConnector.modifyReaction`; `OutboundReactionAuthorization`; `SlackMessagingConnector` final-boundary callback; `PlaywrightSlackMessageSource` exact route/READ/message/name revalidation; reaction audit remains canonical-ID bound | Existing empty-policy, audit, reload and exact-target tests plus `slack channel name allowlist authorizes reaction while audit remains bound to conversation id`; `reaction is denied when the live channel identity changes during authorization audit`; `policy reloaded during the suspending audit denies name authorized reaction before UI preparation`; channel/1:1-DM resolver fixtures; group-DM rejection fixture. PR #309 exact-head Build #1966 passed; post-merge Build #1970 passed. | OFFLINE VERIFIED; LIVE NOT RUN |
| requestId replay, payload conflict, concurrent preparation/claim and terminal result durability | Workspace-scoped SQLite key; payload fingerprint; CAS claim; terminal statuses retained | `same request replays while a different exact message conflicts`; concurrent prepare and atomic claim tests; `claim is single use and consumed result is durable`; `claim is single use and consumed result remains durable after ninety one days` | PASS |
| Proposal expiry and cancellation are terminal | Five-minute maximum proposal TTL; cancel/expiry CAS | `claim expires at deadline and cannot be revived`; `pending cancellation is terminal and does not claim provider operation` | PASS |
| Reaction action does not trigger watcher/intake work | Dedicated source operation does not call scan or intake | `reaction modification does not trigger another watcher scan lifecycle` | PASS |
| Direct MCP result returns the exact target/outcome without a Desktop review step | `SlackMcpProviderModule` serializes the terminal `EmojiReactionResult`; allowlisted requests are not left in the Desktop review queue | MCP integration test checks `CONSUMED`, exact message identity, `changed`, and no pending review; final-boundary policy reload returns `OUTBOUND_DENIED` with zero provider click | PASS |
| Live Slack UI and harmless test-message mutation | Create a synthetic message through the supported Sphinx manual-send flow in Sphinx Lab, then use its exact returned workspace/conversation/message identity; complete live selectors and a narrow allowlist are required | No live test has been executed or claimed yet | NOT RUN / NOT VERIFIED |

## Slack name allowlist on reactions

Reaction authorization may use `slackNameAllowlist` only when the Playwright source can resolve a typed destination from the already-open exact conversation and target message:

- A channel reaction uses the single visible configured conversation-title node, normalized without a leading `#`, and remains bound to the exact channel/conversation ID.
- A 1:1 DM reaction uses the configured introduction-row member ID plus its dedicated username node. Display names, message-author labels and arbitrary member links are never fallbacks.
- Group DMs do not resolve to an individual user handle. A group conversation can still be authorized by its existing canonical-ID rule, but not by a USER name rule.
- The typed destination is re-resolved after the suspending audit callback and must remain identical immediately before the provider-side click. A changed or unavailable identity fails closed.
- Reaction audit records continue to store the canonical conversation ID and exact target message ID; the name is only an additional allowlist selector.

Offline fixture tests for channel-name extraction, exact 1:1 DM peer extraction and group-DM rejection passed in PR #309 exact-head Build #1966. This does not prove that the configured selectors match the current live Sphinx Lab DOM; live selector validation remains NOT RUN.

## Read-only Sphinx Lab UI capture — 2026-12-25 review

Two existing sanitized schema-v7 captures were reviewed without performing a Slack mutation:

- The 2026-12-17 capture at `/client/T0CJ373PAR1/C0CJ3899W8K` shows three reaction-chip buttons with `aria-pressed=false`, an `add-reaction` control, a visible `role=dialog` picker and 131 `emoji_list_item` entries. This establishes the captured UI structure for existing chips, the Add reaction affordance and the emoji picker.
- The 2026-12-24 capture at `/client/T0CJ373PAR1` shows the exact message container `C0CK3QVB8AC / 1794935682.674949` with a reaction button `aria-pressed=true` and child emoji metadata `data-stringify-emoji=100`. The read-only Slack provider lookup for that same message reports one `:100:` reaction held by the connected Sphinx Tester identity.

Both artifacts are sanitized structural metadata only: no message bodies, form values, browser storage/cookies or network requests were exported; no mutating message action was used. The existing positive chip was present before this review. No Sphinx ADD or REMOVE was executed, and no reaction was changed.

**Result:** reaction-chip display, positive/negative pressed-state rendering, Add reaction affordance and picker structure have read-only UI evidence. Sphinx live ADD/REMOVE execution, positive READ gate under the active runtime configuration, durable audit and post-mutation verification remain **NOT RUN / NOT VERIFIED**. Do not mark the live mutation acceptance as PASS based on a pre-existing chip.

## Operational defaults and limitations

The optional profile is read from `slack.selectors.reactions`. The complete profile includes:

- `containerSelector`, `reactionButtonSelector`, and `reactionEmojiAttribute`;
- exactly one operator-owned state strategy: `operatorReactedAttribute` with exact `operatorReactedValue` / `operatorNotReactedValue` values (the captured Slack chip uses `aria-pressed="true"/"false"`), or the legacy `operatorReactedIndicatorSelector` used by older offline fixtures;
- `addReactionButtonSelector`;
- `pickerRootSelector`, `pickerEmojiSelector`, and `pickerEmojiAttribute`;
- an explicit picker ownership mode.

Picker ownership has two supported modes:

- `EXPLICIT_TARGET_ATTRIBUTES` is the default and requires both `pickerMessageIdAttribute` and `pickerConversationIdAttribute`; the visible picker must match the exact target IDs.
- `CAUSAL_SINGLETON` is opt-in. Set both picker owner attributes to null. The Sphinx-managed page must have no visible picker before it clicks the unique Add reaction control inside the exact target message. After that click, exactly one picker must become visible. Sphinx retains the actual picker DOM node and revalidates that the same node is still the sole visible picker immediately before the final emoji click, including across the authorization/audit wait. A pre-existing or replaced dialog is rejected.

The reaction capability also requires `slack.selectors.messageConversationIdAttribute` and an explicit positive READ pair: `conversationReadStateAttribute` plus `conversationReadValue`. `conversationUnreadValue` is optional and is used only to classify an exact UNREAD value; when it is absent, every non-READ or missing value remains UNKNOWN and therefore cannot authorize a reaction. Picker ownership mode does not weaken the READ gate. Partial selector profiles are rejected and missing READ evidence leaves the capability disabled. No selector values are shipped or guessed.

**Empty reaction state requirement:** `containerSelector` must identify exactly one reaction region inside the exact message even when that region contains no chips. An absent or ambiguous region is UNKNOWN, not proof that the operator has no reaction. The implementation therefore fails closed rather than adding a reaction when it cannot read the existing state.

- The outbound allowlist remains deny-all when empty or absent.
- An explicit MCP call executes immediately when the exact canonical destination matches the outbound allowlist. It does not create a new Desktop review task or require Desktop Confirm. Non-allowlisted targets are denied.
- A proposal moves durably to `CONFIRMING` before the provider call. If the process crashes or the result is ambiguous, the action is not automatically retried.
- SQLite proposal rows are retained indefinitely in this implementation; the regression suite verifies that a terminal request remains replayable after 91 days. No automatic deletion is implemented.
- Offline fixtures prove application behavior against synthetic DOM only. They do not prove compatibility with the current live Slack DOM or verify a live mutation. Live acceptance remains NOT RUN / NOT VERIFIED until the exact harmless test message, positive READ evidence, live selectors, provider result and audit are verified. The outbound allowlist authorizes normal explicit MCP reaction requests; the live acceptance runbook still restricts its test mutation to a message designated for that test.
- Reaction selectors are optional, have no guessed defaults and must be captured from the actual Slack DOM before the capability can register.
- The live ADD acceptance must produce a positive operator-owned `aria-pressed="true"` chip on the exact synthetic test message, with matching provider and audit evidence, before attempting REMOVE. The 2026-12-24 read-only capture now shows an existing `aria-pressed="true"` chip for `:100:` on message `C0CK3QVB8AC / 1794935682.674949`; the provider read identifies the connected Sphinx Tester as its owner. This is positive evidence that the UI can render an owned reaction state, but it is **not** evidence that Sphinx ADD created it. The ADD/REMOVE operations remain NOT RUN.
- Capture a positive READ value for the exact test conversation and a distinct UNREAD value on a known test conversation. Do not equate missing unread markers, normal font weight or generic styling with READ.
- If the live Slack picker has no message/conversation owner attributes, use `CAUSAL_SINGLETON` only after confirming the pre-click no-visible-picker condition and the unique dialog opened by the exact target's Add reaction control. The same dialog node must remain present through authorization.
- The outbound allowlist remains deny-all when empty or absent.
- An explicit MCP call executes immediately when the exact canonical destination matches the outbound allowlist. It does not create a new Desktop review task or require Desktop Confirm. Non-allowlisted targets are denied.
- A proposal moves durably to `CONFIRMING` before the provider call. If the process crashes or the result is ambiguous, the action is not automatically retried.
- SQLite proposal rows are retained indefinitely in this implementation; the regression suite verifies that a terminal request remains replayable after 91 days. No automatic deletion is implemented.
- Offline fixtures prove application behavior against synthetic DOM only. They do not prove compatibility with the current live Slack DOM or verify a live mutation.
