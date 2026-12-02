# Slack MCP workflows

This document describes the Slack-only message and conversation workflows exposed by Sphinx. Microsoft Teams is outside the current delivery scope.

## Reading messages and threads

- **sphinx_recent_messages** reads recent messages from the configured workspace. The unreadOnly=true option requires an explicitly configured conversation read-state attribute and exact READ/UNREAD values.
- **sphinx_conversation_history** reads a bounded page for an exact conversation ID and kind. It includes normalized thread context when the configured provider selectors support it.
- **sphinx_message_by_permalink** resolves one exact archive permalink and returns the matching message with all thread replies available in the provider snapshot.
- **sphinx_threads_view** reads the already-open global Threads view. The operator must select it manually.
- **sphinx_navigate_threads_view** is a separate navigation action. It is subject to the same fail-closed read-state safety gate as other browser navigation.
- **sphinx_unread_conversations** inspects the already-visible sidebar and returns conversations with explicit UNREAD state plus an UNKNOWN count. It never opens a conversation, scrolls, marks messages read or advances the watcher cursor.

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

## Offline E2E and live-evidence boundary

The current acceptance suite uses deterministic local HTML fixtures, a local MCP host/client, fake connector/provider adapters and the mock Playwright composer. No real Slack account, browser profile, credential, network call, Slack API or message send is used.

Passing mock E2E proves the Sphinx workflow and safety boundaries against the fixture contracts. It does not prove that the configured selectors match live Slack. Live channel unread status remains UNKNOWN until a separate passive capture validates its exact semantics. The global Threads READ/UNREAD implementation is grounded in the labelled schema-v7 capture and the explicit divider; it does not infer state from styles.
