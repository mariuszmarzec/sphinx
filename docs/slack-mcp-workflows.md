# Slack MCP workflows

This document describes the Slack-only message, conversation and guarded action workflows exposed by Sphinx. The host always registers `sphinx_providers_health`; when the Slack provider is `READY`, it registers eight baseline Slack tools plus up to three conditional guarded tools (`sphinx_send_message`, `sphinx_prepare_manual_send`, and `sphinx_modify_emoji_reaction`). Microsoft Teams is outside the current delivery scope.

## MCP tool discovery and naming

MCP `capabilities.tools` is a capability declaration, not a list of tools. An empty object (`{}`) is valid and means the server supports tools without advertising tool-list change notifications. Clients must discover concrete definitions through `tools/list`; that response is authoritative.

Sphinx retains the legacy `sphinx_*` tool names and additionally registers concise aliases `resolve_destination`, `prepare_manual_send`, `send_message`, and `modify_emoji_reaction` for MCP clients that add the server namespace to raw tool names. The aliases and legacy names call the same handlers and share the same capability, workspace, allowlist, audit and confirmation gates. In OpenCode's default Code Mode with server key `sphinx`, invoke tools through `tools.sphinx`: for example, `tools.sphinx.sphinx_providers_health()`, `tools.sphinx.sphinx_recent_messages(...)`, `tools.sphinx.sphinx_conversation_history(...)`, `tools.sphinx.resolve_destination(...)`, and `tools.sphinx.modify_emoji_reaction(...)`. Use the exact function names and schemas exposed in the current client tool catalogue. With `codemode: false`, OpenCode flattens the names by adding the server prefix. Always use exact names returned by the connected client's `tools/list`; do not infer missing tools from `initialize`.

`sphinx_providers_health` is registered by the host independently of Slack provider health and remains available when the Slack provider fails to start or register its tools. Call it first when diagnosing missing Slack tools; it reports each configured provider's safe lifecycle state and stable failure category. If it is missing from the actual server `tools/list`, check the endpoint/build/transport and client connection. If the server reports `slack READY` but the baseline Slack tools are missing or partial, treat that as a provider-registration/build mismatch and inspect the running build and provider diagnostics. If the tool exists on the server but is not exposed as a callable `tools.sphinx.*` wrapper to the agent, that is a client-side tool-surface/reconnection issue; do not describe it as an empty server tool list. A missing `sphinx_resolve_destination` entry alone is not evidence that the outbound allowlist or send capability is disabled. `capabilities.tools: {}` is valid and is not the tool catalogue.

## Reading messages and threads

- **sphinx_recent_messages** reads recent messages from the configured workspace. The unreadOnly=true option requires an explicitly configured conversation read-state attribute and exact READ/UNREAD values.
- **sphinx_conversation_history** reads a page for an exact conversation ID and kind. On the live Playwright source, refresh targets that conversation and traverses its message scroll container upward, collecting unique messages across virtualized DOM windows without advancing the watcher cursor or invoking intake. The traversal requires exact message-to-conversation identity and positive READ evidence (or the configured read-only workspace attestation plus the leave-unseen preference confirmation). It stops at the detected conversation start, on lack of scroll progress, or at a hard iteration/message limit. If safe traversal cannot be established, Sphinx returns an explicit failure or partial diagnostic; a partial traversal must never be treated as proof that an older message is absent. It includes normalized thread context when the configured provider selectors support it.
- **sphinx_message_by_permalink** resolves one exact archive permalink and returns the matching message with all thread replies available in the provider snapshot.
- **sphinx_thread_by_permalink** resolves an exact observed root/reply permalink from the in-memory provider cache and returns the captured thread root and replies. It is cache-only: it does not refresh Playwright, navigate, scroll or change read state. A cache miss is not proof that the thread is absent from Slack.
- **sphinx_threads_view** reads the already-open global Threads view. The operator must select it manually.
- **sphinx_navigate_threads_view** is a separate navigation action. It is subject to the same fail-closed read-state safety gate as other browser navigation.
- **sphinx_unread_conversations** inspects the already-visible sidebar and returns conversations with explicit UNREAD state plus an UNKNOWN count. It never opens a conversation, scrolls, marks messages read or advances the watcher cursor.

### Read-only navigation in an operator-attested all-READ workspace

For an isolated synthetic workspace whose operator has verified that every conversation is currently READ, `slack.readOnlyNavigationAttestationWorkspaceId` may be set to the exact same value as `slack.workspaceId`. This is a read-only observation aid: it permits navigation for UNKNOWN sidebar rows only when the row has no explicit unread/badge marker. A positively identified UNREAD row remains blocked. The attestation is rejected unless it matches an explicit configured workspace ID. It does not configure or imply the separate Slack leave-unseen preference and it does not authorize message sends or emoji reactions. Reaction execution separately requires an explicit MCP request, an exact allowlist match, a positively READ active target and final-boundary policy/identity revalidation; no Desktop Confirm is added on top of that allowlist authorization.
- **sphinx_resolve_destination** resolves a workspace-scoped user, channel or group direct message by exact provider ID or name to zero, one or multiple candidates. A group DM is represented as a distinct `GROUP_DIRECT_MESSAGE` destination with canonical identity `slack://{workspaceId}/group/{conversationId}`; it is never mapped to one participant or misreported as a channel. Ambiguous names are never auto-selected; a refresh may navigate only under the read-state safety gate.
- **sphinx_prepare_manual_send** is conditionally registered when the confirmation service is available. It prepares an exact message proposal for Desktop review; it does not send, schedule or confirm a message.
- **sphinx_modify_emoji_reaction** is conditionally registered only when reaction support is configured. It prepares an exact-message ADD/REMOVE proposal for Desktop confirmation; the MCP call itself never clicks Slack or navigates.

Recent-message reads remain bounded by the watcher's configured capture limits. Conversation-history refreshes on the live Playwright source perform a separate, targeted upward scroll through the requested conversation and collect messages across virtualized DOM windows. The history response remains deliberately non-exhaustive (`searchExhaustive=false`): scroll progress, provider retention and rendered DOM behavior can still limit coverage, so a missing message must not be reported as definitively absent. The response labels coverage as `PROVIDER_HISTORY_SNAPSHOT` and uses `NO_EXHAUSTIVE_ABSENCE_CLAIM`. A permalink lookup still searches the provider snapshots after a read-safe refresh; it does not jump directly to a message URL or open an unread conversation. A link outside the captured history range returns MESSAGE_NOT_FOUND. It never guesses a nearby message.

### Permalink restrictions

A user-supplied permalink must:
- use HTTPS;
- use the exact configured workspace-specific Slack hostname;
- have no userinfo, non-standard port, query string or fragment;
- match exactly /archives/{C|D|G...}/p{timestamp}.

The shared app.slack.com hostname is deliberately rejected for user-supplied lookup because an archive path on that shared host does not identify a workspace. Configure a workspace-specific Slack hostname (for example https://sphinx-lab.slack.com) to enable this tool. Invalid, foreign, ambiguous and unavailable links fail closed.

## READ / UNREAD semantics

Conversation read state is separate from individual message read state.

Sphinx reports READ or UNREAD only when a configured provider attribute has one of the exact configured values. Missing attributes, unrecognized values, conflicting duplicate sidebar entries and ambiguous evidence remain UNKNOWN. Generic badges, typography, font weight, colors, boldness and unread-looking CSS classes are not user-facing evidence.

The checked-in production example intentionally leaves the conversation read-state selector and values unset. Therefore production READ_UNREAD_STATE remains unsupported until a real, passive Slack capture establishes the exact selector and values. The mock configuration uses data-unread with false = READ and true = UNREAD; that mock contract is not evidence about live Slack DOM.

For live sidebar reconnaissance, run `:connectors:slack:captureSlackSidebarReadStateEvidence` as documented in [the sidebar READ-state capture runbook](slack-sidebar-read-state-evidence-capture.md). Do not use `captureSlackReadStateEvidence` as a substitute: that separate utility captures the global Threads view, not the sidebar attribute consumed by `conversationReadStateAttribute`. The sidebar utility exports only visible conversation IDs/kinds and sanitized candidate attributes; it does not classify READ or enable a capability by itself. A descendant-only marker also cannot be configured as `conversationReadStateAttribute` until the production reader explicitly supports that descendant selector.

sphinx_unread_conversations only inspects the already-visible sidebar; it does not read the message bodies from unread channels. sphinx_recent_messages(unreadOnly=true) filters messages already available in a passive scan/cache and never opens an unread conversation to fetch additional bodies. To avoid silently treating an incomplete scan as "no unread messages", use the conversation summary and respect UNKNOWN/unavailable results.

## Sending to a channel, person or group DM

The send interface has two distinct paths:

1. `sphinx_resolve_destination` resolves an exact provider ID or returns candidates. Ambiguous names are never auto-selected.
2. `sphinx_send_message` is registered only when the manual-send proposal service and `SEND_MESSAGES` capability are available. For an exact destination covered by the configured allowlist, it sends the supplied body directly. For a non-matching destination, it may create a `PENDING_REVIEW` proposal when the allowlist is valid and non-empty; the Sphinx Desktop Inbox then owns the one-time Confirm/Cancel action. An empty or malformed allowlist denies the operation.
3. `sphinx_prepare_manual_send` is proposal-only for destinations outside the allowlist. If the destination is already allowlisted, it returns `DESTINATION_ALREADY_ALLOWLISTED` and directs the caller to `sphinx_send_message`. It never sends or confirms.
4. A direct allowlisted send does **not** wait for Desktop Confirm. Before either path, the agent must have a separate, current operator instruction authorizing the exact workspace, destination and message body. A configured allowlist or feature flag is a technical gate, not operator permission. Verify the resulting message and matching durable audit record; never retry an ambiguous outcome.

The global `SEND_MESSAGES` capability requires the configured composer/editor and uniquely-owned Send control. Recipient identity remains destination-specific: 1:1 DMs require an exact peer USER ID, channels require the exact channel ID/kind, and group DMs require the exact workspace-scoped conversation ID/kind, the exact active route with a positive READ/selected gate, and a composer bound to that same conversation ID. A complete participant-ID selector profile is optional defense in depth; when a destination supplies an approved participant set, Sphinx still requires that optional evidence to match exactly. Group sending does not depend on 1:1 DM peer selectors, and the 1:1 peer guard is not weakened by this separation.

The outbound allowlist uses full-match canonical addresses:
- user / 1:1 DM: slack://{workspaceId}/user/{userId}
- channel: slack://{workspaceId}/channel/{channelId}
- group direct message: slack://{workspaceId}/group/{conversationId}

Both direct sends and proposals require a valid, non-empty allowlist policy; a direct send additionally requires the resolved destination to match an exact canonical-ID or typed name rule. Group DMs use canonical-ID rules only; group names and member usernames never authorize a group send or reaction. The policy is rechecked immediately before the single provider click. Channel/1:1 DM sends require the complete capture-backed composer/send/peer selector profile. A 1:1 DM destination is verified by its exact peer USER ID and never rejected merely because that peer is the configured current user (self-DM is valid). Group-DM sending is available when the exact group conversation ID/kind, active route, READ/selected gate, group-bound composer and uniquely-owned Send control are verifiable. If a destination includes an explicit participant set, the optional complete participant selector profile must verify it exactly; Sphinx never infers member IDs from message authors or display names. A thread reply is a separate guarded path: pass `threadRootTimestamp` and `threadConversationKind` with `destinationKind=CHANNEL`; it uses only the already-open global Threads view and requires `slack.threadRepliesEnabled=true`, `sendMessagesEnabled=true`, a unique exact root and a known latest-reply baseline. An existing draft is never overwritten; the supplied body is preserved exactly; ambiguous send outcomes are never retried. Durable audit is required before and after the provider result.

Production defaults remain `slack.sendMessagesEnabled=false` and `outbound.allowlistRegex=[]`. Do not enable sending or populate the production allowlist merely to run offline E2E tests. Mock tests prove the workflow contract only; they are not evidence of a live Slack send.

## Emoji reaction ADD / REMOVE (post-1.0)

For Slack 1:1 DM reactions, the canonical allowlist identity is the verified peer user (`slack://{workspaceId}/user/{peerUserId}`), not the `D…` conversation ID. The configured DM introduction-row selectors must resolve exactly one peer member ID. Never add a `slack://{workspaceId}/dm/{conversationId}` rule; if peer identity is unavailable, the correct result is a fail-closed identity/configuration diagnostic, not a broader allowlist.

`sphinx_modify_emoji_reaction` is a direct, guarded MCP operation for an exact workspace, conversation, message, emoji and ADD/REMOVE action. It does not create a Desktop proposal and does not require Desktop Confirm when the exact canonical destination is allowlisted. The MCP call invokes the provider only after the connector verifies the already-open exact target, positive READ evidence, complete reaction selectors and fresh outbound authorization immediately before the click. It never navigates or opens a conversation. A group-DM reaction uses the exact `slack://{workspaceId}/group/{conversationId}` canonical address and never maps the group conversation ID to an individual user.

For a Slack 1:1 DM, the outbound allowlist is matched against the verified peer user ID (`slack://{workspaceId}/user/{peerUserId}`), not the `D…` conversation ID. The DM introduction-row peer selectors must resolve exactly one `U…` member. If peer identity is missing or ambiguous, the operation fails closed; never add a fabricated `/dm/{conversationId}` rule to work around it. Channel reactions use the exact channel ID. The provider revalidates the same typed identity after the audit suspension, then records durable audit evidence before and after the provider result.

ADD opens the picker and selects one emoji; REMOVE clicks the operator-owned reaction chip once; an already-satisfied target state is a no-op with zero clicks. The capability is unavailable unless all captured reaction selectors and the positive read-state gate are configured. An empty or missing outbound allowlist denies execution. Unread, UNKNOWN, missing or ambiguous target state fails closed, and an ambiguous provider outcome is never retried.

Offline regression coverage passes as documented in [the acceptance-to-test mapping](slack-emoji-reactions-acceptance.md). **No real Slack reaction has yet been added or removed during validation.** Live reaction validation remains NOT RUN / NOT VERIFIED. Each ADD and each REMOVE requires its own current operator approval for the exact workspace, conversation, message and emoji. The direct MCP call is the execution step after that explicit instruction; there is no additional Desktop Confirm. ADD approval never authorizes REMOVE.

## Live test workspace scope and per-operation authorization

The execution sequence and required evidence for live testing are collected in the [live Sphinx E2E runbook](live-slack-e2e-runbook.md).

The synthetic `Sphinx Lab` workspace (`T0CJ373PAR1`) is the **only** workspace in scope for live acceptance. Its designation as a test workspace is not, by itself, authorization for any mutation. This document and historical broad authorization statements do not grant continuing permission.

Before each send, thread reply, reaction ADD, reaction REMOVE, conversation creation, edit, delete or read-state mutation, obtain a separate, current operator approval for the exact operation, workspace, destination/conversation ID and kind, target message where applicable, and exact message body or emoji. Review those exact values before invoking a direct-send tool or approving a proposal. A successful ADD does not authorize REMOVE; one send/reply does not authorize another send/reply; and an approval for one destination or body does not transfer to another.

For a direct allowlisted `sphinx_send_message`, the current explicit user instruction authorizing the exact workspace, destination and body must exist before the agent calls the tool; this path does not display a Desktop confirmation. For a non-allowlisted send prepared as a proposal, the separate operator approval is still required and Desktop Confirm is an additional single-use product gate. Reaction changes use the direct allowlisted `sphinx_modify_emoji_reaction` MCP operation after separate current approval for the exact workspace, conversation, message and emoji; no Desktop Confirm is added on top of the allowlist. ADD and REMOVE each require their own approval. Exact target identity, positive READ checks where applicable, durable audit and narrowly scoped allowlists remain mandatory. Config flags, allowlists and Desktop Confirm are technical/product gates; none substitutes for the separate exact operator approval. No ambiguous operation may be retried.

## Offline E2E and live-evidence boundary

The current acceptance suite uses deterministic local HTML fixtures, a local MCP host/client, fake connector/provider adapters and the mock Playwright composer. No real Slack account, browser profile, credential, network call, Slack API or message send is used.

Passing mock E2E proves the Sphinx workflow and safety boundaries against the fixture contracts. It does not prove that the configured selectors match live Slack. Live channel unread status remains UNKNOWN until a separate passive capture validates its exact semantics. The global Threads READ/UNREAD implementation is grounded in the labelled schema-v7 capture and the explicit divider; it does not infer state from styles.
