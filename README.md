# Sphinx

A local-first personal communication inbox. The first milestone collects and organizes messages, tracks which conversations need attention, and stores suggested replies. Sending messages is intentionally not implemented in the MVP.

## Current scope

- Normalized message and conversation domain model.
- Inbox application service and source/repository ports.
- SQLite persistence with source-message deduplication.
- Slack message mapper that can be reused by a future approved API connector, browser-based connector, or import source.
- `ManulPromptAdapter` as a thin boundary around the installed `manul --prompt` command.
- Compose Desktop shell for the inbox.

## Explicit non-goals for the first milestone

- No automatic Slack replies.
- No Slack credentials or session scraping implementation.
- No automatic Manul task creation or Todo mutation.
- No autonomous agent loop.

The future sending capability must remain a separate module/port from reply generation. Message ingestion and analysis must never send a Slack message as a side effect.

## Modules

| Module | Responsibility |
| --- | --- |
| `core:domain` | Normalized messages, conversations, inbox state |
| `core:application` | Use cases and ports |
| `connectors:slack` | Slack payload-to-domain mapping; source implementations are added separately |
| `infrastructure:sqlite` | Local inbox persistence and deduplication |
| `infrastructure:manul` | Process adapter for `manul --prompt` |
| `app:desktop` | Compose Desktop shell |

## Requirements

- JDK 21
- Gradle 9.7.0 (or the included Gradle wrapper once generated)
- `manul` on `PATH` only when the Manul adapter is used

## Build and run

```bash
gradle assemble
gradle :app:desktop:run
```

## Local data

The SQLite repository accepts an explicit database path. Keep the database in a user-local application data directory, never inside the repository. Database files are excluded by `.gitignore`. The MVP stores message content as plaintext in SQLite; filesystem permissions are restricted where supported, but database encryption is not implemented yet.

## Manul adapter note

The adapter currently invokes `manul --prompt <prompt>` and returns stdout as plain text. Verify the installed Manul CLI's exact argument and output contract before enabling it in the application. Prompt text is passed as a process argument in this initial adapter; this may be visible to other local processes through process listings. A stdin-based transport should be preferred if the installed CLI supports it.
