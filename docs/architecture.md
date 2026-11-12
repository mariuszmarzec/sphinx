# Architecture

## Direction of dependencies

```text
app:desktop
   |\
   | +--> infrastructure:sqlite --> core:application --> core:domain
   |                                  ^
   +--> connectors:slack ------------+
   +--> infrastructure:manul --------+
```

`core:domain` has no infrastructure dependencies. `core:application` defines ports and use cases. Connectors and infrastructure modules implement those ports. The UI depends on application-facing contracts and does not know where a message came from.

## Message lifecycle

```text
MessageSource
  -> IncomingMessage (normalized)
  -> InboxRepository.addIncomingMessage (idempotent)
  -> InboxItem(status = NEW, priority = NORMAL)
  -> user reviews / updates status / saves a draft
```

The unique key `(source, source_message_id)` prevents the same external message from being inserted twice when a source replays an event.

## Manul boundary

`PromptExecutor` is the application-facing port. `ManulPromptAdapter` only starts the local Manul CLI and returns its output. It does not receive Slack tokens, send messages, mutate Todo, or create Manul tasks. Future analysis use cases can depend on `PromptExecutor`, while the rest of the application remains independent of Manul.

## Future reply sending

When explicitly introduced, sending must be a separate outbound port and use case. Draft generation, approval, and delivery must remain separate operations. The initial application has no sender implementation and no send capability.

## Source connector strategy

A source connector implements `MessageSource` and emits normalized `IncomingMessage` values. The Slack mapper accepts a source-neutral snapshot, so the eventual collection mechanism can be changed without changing the inbox domain:

- approved Slack API/event connector;
- permitted browser/UI connector;
- manual import or another source.

Connector-specific credentials and session state must remain in the connector module, not in the domain or UI.
