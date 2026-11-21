# Architecture

## High-level flow

```text
Slack Web UI
    |
    v
PlaywrightSlackMessageSource
    |  DOM selectors supplied by local config
    |  per-conversation persistent cursor
    v
SlackIntakePolicy
    |-- incoming DM / group DM
    |-- configured user ID mention
    |-- @here candidate
    v
SlackIntakeService
    |-- SQLite Inbox (source deduplication)
    |-- JSONL receipt log (full event payload)
    v
ManulPromptAdapter
    |  zsh -lic 'manul --prompt "" --todo-local --json'
    |  full event JSON on stdin
    v
Manul dedicated slack_intake execution
    |-- OpenCode role: manul-slack-intake
    |-- Manul-owned Todo Local MCP only
    |-- list/get/create tools only
    v
Todo Local root task
    +-- child task: proposed reply draft
```

There is no Slack API connector and no message sender. Observation navigation is fail-closed: by default Sphinx does not open conversations. It may navigate only when the operator has manually enabled Slack's "Start at the newest message, but leave unseen messages unread" preference, explicitly confirms that in config, and the configured DOM exposes a positive READ state for the target. UNREAD and UNKNOWN targets are skipped. Sphinx never changes the preference or tries to restore read cursors.

## Message capture

PlaywrightSlackMessageSource launches a persistent Chromium context in a dedicated Sphinx profile. It scans only the rendered UI, using SlackDomSelectors supplied in the local sphinx.json.

Selectors are intentionally not hardcoded. The actual Slack DOM must be inspected in Sphinx Lab before the watcher is considered operational. The collector reads only conversations it can positively classify as READ from an explicitly configured DOM attribute. Missing or inconclusive evidence is UNKNOWN and is skipped; absence of an unread badge is not proof that a conversation is read. Navigation is disabled by default. It is enabled only when `slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true` is set by the operator after manually selecting Slack's **Start at the newest message, but leave unseen messages unread** preference. Sphinx never changes that preference. This confirmation is an operator assertion, not a guarantee against Slack behavior changing or a concurrent unread transition; leave navigation disabled when strict zero-side-effect observation is required.

The cursor is stored at slack-message-cursor.json. The first observation of a conversation baselines the history already present; subsequent new messages are emitted in timestamp order. The cursor advances only after the downstream intake handler returns, so an interrupted task/log operation does not acknowledge the message in the cursor prematurely.

## Trigger policy

- Incoming direct messages and group direct messages are candidates by default.
- Public/private channel messages are candidates when a mention target ID matches slack.currentUserId.
- @here messages are passed as candidates. Manul decides whether the text/thread requires every notified person to contribute. Broadcasts and FYI messages should be ignored.
- Messages authored by the configured user are ignored.

## Full event context passed to Manul

The event JSON contains a stable event ID, trigger type, configured user ID, workspace name/URL, conversation ID/name/kind, sender ID/display name, message ID/timestamp/text/permalink, thread root and available thread text, mention target IDs, @here flag and attachment links/names.

Thread context is limited by what the selector profile can read from the UI. Full thread-pane traversal is a later selector-profile enhancement after inspection of the real interface.

## Manul boundary and safety

SlackEventTaskProcessor is the application port. ManulPromptAdapter invokes the explicit --todo-local mode through a login Zsh shell and passes event JSON through stdin, not process arguments.

The Manul mode uses a separate slack_intake execution kind and reserved agent role. Its OpenCode allowlist is restricted to Manul's local Todo list/get/create tools. Fiteo credentials and unrelated tool access are removed. If the local Todo MCP is unavailable or its reserved name is occupied, the agent receives no tools and must report TODO_UNAVAILABLE.

The prompt asks Manul to:
1. check active Todo tasks for the Sphinx event ID;
2. create one root task describing the Slack discussion and why the operator should review it;
3. create exactly one child task with a proposed reply, explicitly marked as a draft;
4. for @here, create a task only if the content/thread clearly expects each notified person to contribute;
5. report partial creation if the root succeeds but the child fails.

The normal manul --prompt query mode is unchanged and remains tool-free.

## Persistence and fallback

SQLite stores normalized Inbox messages and deduplicates by source, conversation ID and source message ID. JsonlIntakeEventLogger appends the full event payload before the Manul call and records the result, task IDs and failure reason.

When Manul or Todo Local is unavailable, the message remains in the Inbox and the log records the fallback outcome. If the log filesystem itself fails, the SQLite message row remains and the Manul attempt still proceeds.

Both SQLite and JSONL currently store private message content in plaintext. POSIX file permissions are restricted where supported; Windows uses the application-data directory ACLs.

## Future sending

Any future MessageSender must be a separate outbound port and use case. Draft generation, operator approval, and message delivery must not be coupled. There is no Slack sending implementation in this project state.
