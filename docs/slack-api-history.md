# Slack API conversation history and thread replies

Issue: [#421](https://github.com/mariuszmarzec/sphinx/issues/421)

## Methods and scope

The API adapter reads history using `conversations.history` and thread messages using
`conversations.replies`. It uses the selected workspace/user OAuth account and never
starts Playwright or navigates Slack UI. The repository-owned OAuth user scope matrix includes
`channels:history`, `groups:history`, `im:history`, and `mpim:history` for the four
conversation types.

Missing history permissions, non-membership and private-conversation access failures are
returned as typed provider failures; they are not reported as empty conversations.

## Pagination and time bounds

Conversation history accepts a page size, opaque cursor, and optional ISO-8601 `oldest` and
`latest` values. Time bounds are converted to Slack microsecond timestamps and sent with
`inclusive=true`. Slack cursors are passed through unchanged. A page is marked `COMPLETE`
only when Slack reports no `has_more` and no next cursor; otherwise its metadata is
`PARTIAL` and the response exposes any available continuation cursor.

Slack cursor history is an older-history continuation. An unanchored `NEWER` request is
rejected explicitly rather than pretending that reversing an opaque cursor is supported.

## Message normalization

The adapter normalizes author IDs/names, Slack timestamps, text, mentions, attachments/files,
permalink, edits/deletes when present, and reactions (including counts, user IDs and whether
the current user reacted). Slack does not guarantee a permalink in a history response, so the
adapter optionally resolves missing links using `chat.getPermalink`, with a configurable
per-page lookup bound. Failure to resolve an optional permalink does not fail the history page.

## Thread contexts

For each thread root observed in a history page, the adapter can fetch `conversations.replies`
using a bounded number of thread inspections. When a history item is itself a reply, its
`thread_ts` selects the canonical root. Direct thread lookup also accepts a timestamp of any
message in that thread; Slack returns the root first, and the adapter excludes that actual root
from the reply list.

Thread context has explicit completeness:

- `COMPLETE`: Slack proved the thread has no further pages (including an explicitly empty root
  with `reply_count=0`);
- `PARTIAL`: the replies page bound was reached and a continuation cursor is available;
- `UNKNOWN`: the provider denied or failed the reply lookup, or the per-page thread inspection
  bound was reached before this thread could be inspected. An empty array must not be interpreted
  as an empty thread.

Thread reply records preserve the same provider metadata as top-level history messages:
attachments/files, edit/delete state, reactions, permalink and mention evidence.

The same history contract works for public/private channels, 1:1 DMs and MPIMs.

## MCP integration boundary

The API implementation of the shared `SlackApplicationApi` exposes
`READ_CONVERSATION_HISTORY` and `READ_THREADS` only when the history adapter is connected.
The common MCP `sphinx_conversation_history` response serializes thread completeness, replies,
reactions, attachments and cursor metadata. Global recent-message aggregation, message sending,
reactions as mutations, global Threads-view navigation and other not-yet-wired API operations
remain explicitly unavailable; there is no Playwright fallback.

## Verification

`SlackApiHistoryClientTest` uses a local fake HTTP server and covers channel/DM/MPIM reads,
time bounds and cursor forwarding, root/reply timestamps, metadata normalization, permalink
lookups, explicit empty threads, partial reply paging, inaccessible history and unknown
thread context. `SlackApiDirectoryApplicationApiTest` verifies that the shared MCP application
returns the native API history and advertises only the supported history/thread capabilities.
