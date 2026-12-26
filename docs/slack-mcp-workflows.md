# Slack MCP workflows

This document describes the Slack-only message, conversation and guarded action workflows exposed by Sphinx. The provider has seven baseline MCP tools and up to two conditional proposal tools: manual-send preparation and emoji-reaction preparation. Microsoft Teams is outside the current delivery scope.

## MCP tool discovery and naming

MCP `capabilities.tools` is a capability declaration, not a list of tools. An empty object (`{}`) is valid and means the server supports tools without advertising tool-list change notifications. Clients must discover concrete definitions through `tools/list`; that response is authoritative.

Sphinx retains the legacy `sphinx_*` tool names and additionally registers concise aliases `resolve_destination`, `prepare_manual_send`, `send_message`, and `modify_emoji_reaction` for MCP clients that add the server namespace to raw tool names. The aliases and legacy names call the same handlers and share the same capability, workspace, allowlist, audit and Desktop-confirmation gates. In OpenCode's default Code Mode with server key `sphinx`, use `tools.sphinx.resolve_destination(...)` and `tools.sphinx.prepare_manual_send(...)`. With `codemode: false`, OpenCode flattens the names by adding the server prefix. Always use exact names returned by the connected client's `tools/list`; do not infer missing tools from `initialize`.

`sphinx_providers_health` is registered by the host independently of Slack provider health. If it is missing from `tools/list`, check that the client is connected to the expected Sphinx endpoint and running build, then inspect the MCP transport/handshake and client-side tool catalogue. A missing `sphinx_resolve_destination` entry alone is not evidence that the outbound allowlist or send capability is disabled.

## Reading messages and threads

- **sphinx_recent_messages** reads recent messages from the configured workspace. The unreadOnly=true option requires an explicitly configured conversation read-state attribute and exact READ/UNREAD values.
- **sphinx_conversation_history** reads a bounded page for an exact conversation ID and kind. It includes normalized thread context when the configured provider selectors support it.
- **sphinx_message_by_permalink** resolves one exact archive permalink and returns the matching message with all thread replies available in the provider snapshot.
- **sphinx_threads_view** reads the already-open global Threads view. The operator must select it manually.
- **sphinx_navigate_threads_view** is a separate navigation action. It is subject to the same fail-closed read-state safety gate as other browser navigation.
- **sphinx_unread_conversations** inspects the already-visible sidebar and returns conversations with explicit UNREAD state plus an UNKNOWN count. It never opens a conversation, scrolls, marks messages read or advances the watcher cursor.
- **sphinx_resolve_destination** resolves a workspace-scoped name or exact provider ID to zero, one or multiple candidates. Ambiguous names are never auto-selected; a refresh may navigate only under the read-state safety gate.
- **sphinx_prepare_manual_send** is conditionally registered when the confirmation service is available. It prepares an exact message proposal for Desktop review; it does not send, schedule or confirm a message.
- **sphinx_modify_emoji_reaction** is conditionally registered only when reaction support is configured. It prepares an exact-message ADD/REMOVE proposal for Desktop confirmation; the MCP call itself never clicks Slack or navigates.

All history and recent-message reads are bounded by the provider's configured capture/paging limits. A permalink lookup searches the bounded provider snapshots after a read-safe refresh; it does not jump directly to a message URL or open an unread conversation. A link outside the captured history range returns MESSAGE_NOT_FOUND. It never guesses a nearby message.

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

## Sending to a channel or person

The sending workflow is deliberately split into preparation, operator review and the final provider click:

1. sphinx_resolve_destination resolves an exact provider ID or returns candidates. Ambiguous names are never auto-selected.
2. sphinx_prepare_manual_send creates a short-lived proposal. It does not send, schedule or confirm a message.
3. The desktop Sphinx review panel shows the exact recipient, canonical destination and exact message body. The operator may Confirm or Cancel.
4. Only the desktop Confirm action consumes the one-time token and proceeds to the UI sender. There is no MCP confirm/send tool.

The outbound allowlist uses full-match canonical addresses:
- user / 1:1 DM: slack://{workspaceId}/user/{userId}
- channel: slack://{workspaceId}/channel/{channelId}

Both destinations must have a matching explicit allowlist rule. Missing, empty or malformed allowlists deny all sends. The common policy is checked before preparation reaches the sender and rechecked immediately before the single UI click. An existing draft is never overwritten; the confirmed body is preserved exactly; ambiguous send outcomes are never retried. Durable audit is required before and after the provider result.

Production defaults remain slack.sendMessagesEnabled=false and outbound.allowlistRegex=[]. Do not enable sending or populate the production allowlist merely to run offline E2E tests. Mock tests prove the workflow contract only; they are not evidence of a live Slack send.

## Emoji reaction ADD / REMOVE (post-1.0)

`sphinx_modify_emoji_reaction` is a prepare-only MCP operation. It accepts an exact workspace identity, nested message/conversation identity (including conversation kind), emoji, ADD/REMOVE action and a unique request ID. It creates a durable proposal for the Desktop panel; the MCP call does not open a browser, navigate Slack or mutate the workspace.

The operator reviews the exact workspace, conversation, message, emoji and action in Sphinx Desktop. Only the single-use Desktop Confirm path can invoke the provider operation. The provider requires the exact target to remain in the already-open conversation, positive READ evidence, an unambiguous complete selector profile and a fresh outbound allowlist authorization immediately before the UI click. Audit evidence is recorded before and after the provider result. Unread, UNKNOWN, missing or ambiguous target state fails closed; an ambiguous provider outcome is never retried.

ADD opens the picker and selects one emoji (two UI clicks); REMOVE clicks the operator-owned reaction chip once; an already-satisfied target state is a no-op with zero clicks. The capability is unavailable unless all captured reaction selectors and the positive read-state gate are configured. An empty or missing outbound allowlist denies execution.

Offline regression coverage passes as documented in [the acceptance-to-test mapping](slack-emoji-reactions-acceptance.md). **No real Slack reaction has yet been added or removed during validation.** Live reaction validation remains NOT RUN / NOT VERIFIED. The Sphinx Lab designation only limits the workspace in which a separately approved test may be considered; it is not permission to mutate Slack. Each ADD and each REMOVE requires its own current operator approval for the exact workspace, conversation, message and emoji, followed by review and Desktop confirmation. ADD approval never authorizes REMOVE.

## Live test workspace scope and per-operation authorization

The execution sequence and required evidence for live testing are collected in the [live Sphinx E2E runbook](live-slack-e2e-runbook.md).

The synthetic `Sphinx Lab` workspace (`T0CJ373PAR1`) is the **only** workspace in scope for live acceptance. Its designation as a test workspace is not, by itself, authorization for any mutation. This document and historical broad authorization statements do not grant continuing permission.

Before each send, thread reply, reaction ADD, reaction REMOVE, conversation creation, edit, delete or read-state mutation, obtain a separate, current operator approval for the exact operation, workspace, destination/conversation ID and kind, target message where applicable, and exact message body or emoji. Review those exact values before the operation's Desktop confirmation. A successful ADD does not authorize REMOVE; one send/reply does not authorize another send/reply; and an approval for one destination or body does not transfer to another.

Application-level safeguards remain in force independently: manual sends and reaction changes still use the single-use Desktop confirmation flow, exact target identity and positive READ checks remain required where applicable, durable audit must record the exact target/outcome, and outbound allowlists must be narrowly scoped to the exact synthetic workspace/conversation. Config flags, allowlists and Desktop Confirm are technical/product gates; none substitutes for the separate exact operator approval. No ambiguous operation may be retried.

## Offline E2E and live-evidence boundary

The current acceptance suite uses deterministic local HTML fixtures, a local MCP host/client, fake connector/provider adapters and the mock Playwright composer. No real Slack account, browser profile, credential, network call, Slack API or message send is used.

Passing mock E2E proves the Sphinx workflow and safety boundaries against the fixture contracts. It does not prove that the configured selectors match live Slack. Live channel unread status remains UNKNOWN until a separate passive capture validates its exact semantics. The global Threads READ/UNREAD implementation is grounded in the labelled schema-v7 capture and the explicit divider; it does not infer state from styles.
