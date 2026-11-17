# Sphinx Lab Slack DOM evidence

**Observed:** 2026-11-17  
**Workspace:** `sphinx-lab` (`T0CJ373PAR1`)  
**Capture:** manifest-listed, sanitized Playwright inventory; 32 current snapshots across 8 channels and 3 direct/group DM routes. Two sidebar candidates were conservatively skipped. The archive also contained older JSON files not listed in the manifest; those are not part of this evidence set.

This document records only structural/accessibility observations. It intentionally contains no message bodies, user names, email addresses, cookies, browser storage, authentication data or session artifacts. Repeated hover/scroll snapshots can contain the same DOM nodes, so raw node counts are not unique-message counts.

## Observed structural selectors

| Purpose | Observed selector / attribute | Evidence and caveat |
| --- | --- | --- |
| Sidebar conversation row | `[data-qa="channel-sidebar-channel"]` | Clickable non-anchor row; navigation is observed through the resulting same-workspace URL, not an `href` on the row. |
| Workspace conversation header | `[data-qa="view_header"]` | Present in channel/DM snapshots. |
| Conversation history pane | `[data-qa="message_pane"]` | Correct scroll root for the visible history; older content may be virtualized. |
| Message container | `[data-qa="message_container"]` | Observed in channel and thread snapshots. |
| Message content region | `[data-qa="message_content"]` | Structural content element; do not use its text in selector reconnaissance artifacts. |
| Composer container | `[data-qa="message_input_container"]` | Observed in conversation views. |
| Composer input | `[data-qa="message_input"]` | Observed in conversation views; no input value is exported. |
| Thread reply container | `[data-qa="reply_container"]` | Present in thread-related snapshots. |
| Context menu action | accessible label category `More actions` | Visible in hover snapshots; this is a role/name observation, not a stable DOM attribute selector. |
| Thread action | accessible label category `Reply in thread` | Visible in hover snapshots; this is a role/name observation, not a stable DOM attribute selector. |

## Interaction observations

- The initial open conversation was captured in addition to sidebar navigation.
- Hovering a bounded sample of messages exposes contextual action controls.
- Thread-related snapshots expose reply containers and the thread action.
- The conversation list uses non-anchor sidebar rows; code that expects `href` on every navigation item will not discover these conversations.
- The history container can be positioned at the newest message. Sampling only toward increasing `scrollTop` misses older history; the inventory tool now samples positions away from the current offset.

## Not yet established

The current evidence is not sufficient to configure the production watcher completely. Exact selectors/attributes and live behavior for the following still need safe, value-level DOM evidence and isolated tests:

- stable message ID and conversation ID on each message;
- sender/member ID and display-name element;
- machine-readable message timestamp and permalink;
- mention target IDs, including direct mentions and `@here` semantics;
- attachment identifier/type/name metadata;
- reaction controls/state;
- unread/read state and reliable history pagination across route changes;
- edit/delete behavior and complete thread-pane traversal.

The original snapshot schema deliberately omitted arbitrary attribute names and values, so absence of these details from the JSON does **not** prove Slack lacks them. The follow-up inventory schema adds attribute-name discovery and emits only values matching strict Slack ID/timestamp/permalink patterns; it still excludes arbitrary text, form values, credentials and storage. A fresh capture using that schema is required before finalizing the remaining selectors.

## Verification boundary

These are real Sphinx Lab DOM observations, not a complete live E2E result. Mock fixtures and mock tests must remain explicitly separate from live Slack verification. Live E2E must run in an isolated environment and never on the machine hosting Manul.
