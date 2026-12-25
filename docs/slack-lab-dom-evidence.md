# Sphinx Lab Slack DOM evidence

**Observed:** 2026-11-17  
**Workspace:** `sphinx-lab` (`T0CJ373PAR1`)  
**Capture:** manifest-listed, sanitized Playwright inventory; 32 current snapshots across 8 channels and 3 direct-message routes. Two sidebar candidates were conservatively skipped. No Group DM route was positively identified. The archive also contained older JSON files not listed in the manifest; those are not part of this evidence set.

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

The current evidence is not sufficient to configure the production watcher completely. Schema v2 has already confirmed message IDs, conversation IDs, timestamp-shaped values and same-workspace permalink paths. The remaining gaps are:

- the actual value of `data-message-sender` and a stable sender-name element selector;
- complete mention classification (the runtime collects observed `data-member-id` values, but v2 did not capture `data-stringify-type`);
- attachment type/name metadata beyond the one observed file ID;
- reaction identity/count extraction;
- reliable unread/read-state detection and history pagination across route changes;
- complete thread-pane reply-to-root mapping and sender/timestamp fields;
- edit/delete state detection.

The original snapshot schema deliberately omitted arbitrary attribute names and values, so absence of these details from the JSON does **not** prove Slack lacks them. The follow-up inventory schema adds attribute-name discovery and emits only values matching strict Slack ID/timestamp/permalink patterns; it still excludes arbitrary text, form values, credentials and storage. A fresh schema-v3 capture is required before finalizing the remaining selectors.

## Verification boundary

These are real Sphinx Lab DOM observations, not a complete live E2E result. Mock fixtures and mock tests must remain explicitly separate from live Slack verification. Live E2E must run in an isolated environment and never on the machine hosting Manul.

## Requirement → Evidence → Selector → Test Matrix

A requirement-to-evidence ledger is maintained in [slack-dom-validated-selectors-matrix.md](slack-dom-validated-selectors-matrix.md). It explicitly separates captured real Slack attributes, production implementation, synthetic mock selectors and unresolved live-only behavior. A passing mock test is not presented as live DOM verification. The matrix documents:

- Which acceptance criteria have live DOM evidence (schema v2–v4 captures)
- Which selectors are configured from evidence vs. placeholders
- Which scenarios have deterministic mock test coverage
- Remaining gaps requiring fresh live captures

**Verification reference:** the code baseline was fully verified on PR #105 head `887ef559d6d79552fd27b45aded2d7ed6ec74408` before its merge to `main` as `979ca0467ee0222b8a80cea47b6cc726e601fb73` (140 Slack connector tests / 15 classes; 17 desktop tests / 7 classes; `check assemble` and `build` exit 0). This documentation-only update does not claim a new test run. No live Slack E2E has been performed; live acceptance remains open on #4, #12, #59 and #60.


## Identity and message metadata — operator capture schema v2

**Capture date:** 2026-11-17, 18:40:34–18:42:40 UTC  
**Manifest:** 32 snapshots, all listed in `manifest.json`; schema version 2  
**Routes:** 8 channel IDs and 4 direct-message IDs visible in the sidebar; 3 DM routes opened and captured. One additional unread DM route was deliberately skipped. No group-DM route was positively identified in this capture.

| Purpose | Observed DOM selector / attribute | Result |
| --- | --- | --- |
| Sidebar item | `[data-qa="channel-sidebar-channel"]` | Clickable `div`, not an anchor; its `href` is absent. |
| Sidebar conversation ID | `data-qa-channel-sidebar-channel-id` | Captured stable `C…` / `D…` IDs. The parent `[data-qa="virtual-list-item"]` has `role="treeitem"`, `id` and `data-item-key` matching the conversation ID. |
| Message container | `[data-qa="message_container"]` | Present across channel and DM captures. |
| Message ID | `data-msg-ts` | Captured Slack timestamp-shaped identifiers on message containers. |
| Message conversation ID | `data-msg-channel-id` | Captured channel/DM ID on message containers. |
| Message content region | `[data-qa="message_content"]` | Confirmed as the content subtree. The inventory does not export its text. |
| Sender ID | `data-message-sender` | Attribute name observed on author buttons, but its value was intentionally not emitted by schema v2. Do not configure the production sender selector until schema v3 confirms the value is a Slack member ID. |
| Mention target ID | `[data-member-id]` / `data-member-id` (also `data-stringify-id`) | Safe user IDs emitted for mention-like nodes. The runtime can collect the observed member IDs; surrounding `data-stringify-type` was not emitted in v2, so mention classification remains incomplete. |
| Message timestamp | `[data-ts]` / `data-ts` | Timestamp-shaped values captured on timestamp/link nodes. Runtime parses the Slack timestamp value from this attribute. |
| Message permalink | `a[href*='/archives/']` under message content | Sanitized archive path captured, e.g. `/archives/{conversationId}/p{timestamp}`; query and fragment are omitted. Runtime resolves only when conversation ID and timestamp match the visible message. |
| Attachment ID | `[data-file-id]` / `data-file-id` | One stable file ID was captured in the archive. The example selector can preserve it; the capture does not establish file type, file name selector or a complete attachment schema. |
| Thread root marker | `[data-qa="message_input"][data-thread-ts]` | Thread composer carries the conversation ID and root timestamp. |
| Thread reply structure | `[data-qa="reply_container"]` | Observed in thread-panel snapshots, but the complete reply-to-root mapping and sender/timestamp fields are not yet proven. |
| Reaction state | buttons with `aria-pressed="true"` / `"false"` | State attributes are visible. Emoji names/counts and a dedicated reaction selector are not yet established. |

### Important runtime incompatibilities discovered

The original production reader required every navigation item to provide an `href`, so it skipped the observed non-anchor rows. The implementation for issue [#12](https://github.com/mariuszmarzec/sphinx/issues/12) now reads the conversation ID from `data-qa-channel-sidebar-channel-id`, clicks the row, and accepts its contents only after the browser reaches a Slack conversation route with both the expected workspace ID and conversation ID. It does not synthesize a route from an absent `href`.

The reader checks the row and nearby ancestors for unread markers and badge elements before clicking; detection failures are treated as unsafe and skipped. This is conservative protection, not proof that every Slack read-state indicator has been identified. Current conversations can be read without clicking. The live path accepts only HTTPS Slack hosts and Slack-shaped workspace/conversation IDs.

The example config now uses the observed sidebar selectors, `data-msg-ts`, `data-msg-channel-id`, `[data-qa="message_container"]` and `[data-qa="message_content"]`. Other selectors remain placeholders until their exact values are captured and validated.

### Coverage limitations

- Eight channels are represented, but only the first channel has two explicit history-scroll snapshots. The manifest reports no scrollable history container for most other routes.
- One DM route was deliberately skipped due to an unread/badge indicator. The manifest also reports one DM with no rendered message containers.
- The capture contains three direct-message routes; it does not establish group-DM behavior.
- Thread panel, reaction controls and one attachment are visible, but not enough metadata is present to claim complete extraction.
- The 156 message-container occurrences are repeated observations across snapshots, not 156 unique messages.

These observations establish useful selectors and show where the current runtime needs changes. They do **not** constitute complete REQ-SLACK-002 verification or isolated live E2E coverage.


## Capture utility schema v3 — merged 2026-11-17

PR [#35](https://github.com/mariuszmarzec/sphinx/pull/35) is merged at `bde03dec234ab7a5f525f0b512c7243f6c1f60c3`; Build run [44154064597](https://github.com/mariuszmarzec/sphinx/actions/runs/44154064597) passed.

Schema v3 extends the **capture utility**, not the uploaded schema-v2 archive:

- `data-message-sender` is emitted only when its value matches the strict Slack member ID pattern `U[A-Z0-9]{6,30}`.
- `data-qa-channel-sidebar-channel-type` is emitted only for a fixed allowlist of conversation-kind enums.
- `data-stringify-type` is emitted only for fixed enum values such as user/broadcast/channel/emoji/file.
- Structural `data-qa` tokens can now include safe words for sender/author/name/timestamp/permalink/file/reaction/attachment; free-form labels and text remain excluded.
- Reaction accessible labels are categorized generically; their original text is still not exported.

**Next evidence step:** run one fresh schema-v3 capture and inspect the actual allowed sender IDs, conversation-kind enum values and newly visible structural tokens. The existing uploaded archive remains historical schema v2 and does not contain sender-ID values.

## Evidence-backed message metadata selectors — current implementation branch

The schema-v2 archive is sufficient to configure a small set of values without inferring sender identity:

- Timestamp: `[data-ts]` / `data-ts`.
- Permalink: `a[href*='/archives/']`; the runtime resolves the relative path against the currently open Slack page and accepts it only when the archive conversation ID and message timestamp exactly match the visible message.
- Mention target: `[data-member-id]` / `data-member-id`. This collects the observed stable member IDs but does not infer mention type from unavailable `data-stringify-type` evidence.
- Attachment: `[data-file-id]` / `data-file-id`; one observed file ID is preserved as provider-neutral `AttachmentMetadata.id`. File type and a stable display-name selector are still unknown.

The example config deliberately leaves sender ID and sender display-name selectors as placeholders. The v2 archive only proves that `data-message-sender` exists; it does not expose its value. A fresh schema-v3 capture is still required before wiring the sender field.

The permalink resolver rejects non-Slack hosts, insecure URLs, unexpected ports, and links whose conversation ID or timestamp differs from the message being read. Mock fixtures retain their synthetic links and are not considered live evidence.

## Runtime non-anchor sidebar navigation — PR implementation

The Playwright reader now supports the observed sidebar row shape directly:

- `[data-qa="channel-sidebar-channel"]` is the configured navigation selector.
- `data-qa-channel-sidebar-channel-id` supplies the conversation ID; no `href` is required.
- `data-qa-channel-sidebar-channel-type` supplies the allowlisted conversation-kind value.
- The reader clicks a row and waits for a route matching `/client/{expectedWorkspaceId}/{expectedConversationId}` on an HTTPS Slack host before reading message containers.
- Rows with unread/badge markers are skipped before interaction. Detection checks the row, its ancestors, and descendants inside the observed `[data-qa="virtual-list-item"]` wrapper; it includes class-based unread indicators and generic badge elements. If marker inspection fails, the row is skipped.
- Rows that lead to a different workspace, a different conversation, or no conversation route are not read.
- The mock-only fixture exercises channel and DM clicks, wrapper/class/descendant badge detection, cross-workspace and wrong-conversation rejection, and the read-only cursor boundary.

This is selector-backed runtime implementation plus deterministic mock coverage. It does **not** claim a successful live Sphinx Lab navigation/E2E run. The exact sender selector/value and remaining message metadata still require a fresh schema-v3 capture before the complete reader can be considered live-validated.



## Fresh operator archive — 2026-11-21 (schema-v3 snapshots)

The uploaded archive contains 24 manifest-listed snapshots captured from workspace `T0CJ373PAR1`. The manifest itself is schema version 1; each individual snapshot is schema version 3. The capture reports no message text, form values, cookies/storage, network requests, or explicit mutating message actions. Bounded history scrolling was declined. Two sidebar candidates were skipped: one duplicate route and one unread/badge-marked item.

Snapshot kinds:
- 1 workspace shell;
- 1 search panel;
- 8 channel views and 2 direct-message views;
- hover samples (9 first-level, 1 second-level, 1 third-level);
- 1 snapshot labeled `thread-panel`.

**This archive does not establish the global Threads view.** All 24 manifest route paths are channel routes. Across the snapshots, `ariaLabelKind=threads` does not occur. The one thread-panel-labelled snapshot is still on channel route `/client/T0CJ373PAR1/C0CK3QVB8AC`; it must not be confused with the global left-sidebar Threads view.

### Per-message thread-pane evidence

The later `009-message-hover-3-C0CK3QVB8AC.json` snapshot contains:
- one `[data-qa="reply_container"]`;
- a thread composer at `[data-qa="message_input"]`, with observed attribute names `data-channel-id`, `data-thread-key`, and `data-thread-ts`;
- a root message rendered again in a `[data-qa="message_container"]` row; its `data-msg-ts` matches the composer's `data-thread-ts` and its `data-msg-channel-id` matches the composer's `data-channel-id`.

The observed `reply_container` subtree contains the composer and controls, but **no reply message-container rows**. The archive therefore proves a thread-root association and composer location, not extraction of actual latest replies, sender/timestamp metadata, or reply ordering. Do not configure the existing `threadMessageContainers` as `[data-qa="message_container"]` based on this alone; that selector would also match ordinary channel rows and the duplicated root.

### Unread evidence gap

Across all 24 snapshots:
- no attribute name contains `unread`;
- no class token was retained in any node's `classes` array;
- computed font weight, foreground color and background color are absent;
- 72 generic badge nodes occur across repeated snapshots, but no evidence associates them with the global Threads item or a specific Threads row.

The schema-v3 inventory recognized accessible labels such as `Threads` as `ariaLabelKind=threads`, but none was present in this archive. It did capture two `reply-in-thread` labels, which are contextual message actions, not the global Threads navigation entry.

### Schema v4 visual metadata

The inventory now adds allowlisted computed `fontWeight`, `color`, and `backgroundColor` values per visible node. Only normalized CSS rgb/rgba color strings and numeric weights in the 100–900 range are emitted. It still does not export element text, raw aria labels, style attributes, class names, input values, cookies, storage or network data. This supports comparing bold/white and normal row styling in the next capture without treating visual style as unread truth prematurely.

**Next evidence:** [#64 — capture global Slack Threads view and unread row styling](https://github.com/mariuszmarzec/sphinx/issues/64). The operator must open the global Threads item manually in the dedicated browser and capture that view passively. A read and unread row should be included only if both already exist; no entry should be opened or marked read.


## Global Threads view — operator capture schema v4 (2026-11-21)

**Archive:** `slack-ui-inventory(3).zip`  
**Snapshot:** `001-workspace-shell-workspace.json`  
**Workspace:** `T0CJ373PAR1`  
**Manifest:** one schema-v4 snapshot, 870 visible nodes; route remains `/client/T0CJ373PAR1`. The operator had manually selected the global **Threads** sidebar view before passive capture. The collector did not navigate, open a thread, scroll or perform a mutating message action.

### Global view and list structure

The inventory contains a unique active-view marker classified as `ariaLabelKind=threads`, on a `div[role=group]`. The global Threads content list is rendered in a separate DOM root/portal rather than beneath that marker. There are two `[role=list]` elements on the page (the other is an unrelated onboarding checklist), so selecting the first list by document order is unsafe. The Threads list is the unique list containing the observed thread-heading row pattern.

Observed selectors and relationships:

| Purpose | Selector / attribute | Evidence |
| --- | --- | --- |
| Active global Threads view marker | `[role="group"][aria-label="Threads"]` | Unique group node classified as `threads`; this is a view marker, not the left-sidebar navigation control. |
| Candidate list | `[role="list"]` | Two lists exist; select the unique candidate with thread heading rows, not by index. |
| Virtualized row | `[role="listitem"][data-qa="virtual-list-item"]` | Contains one thread header, message row, or reply-composer boundary. |
| Thread heading link | `a[href*="/archives/"]` | Relative archive permalink embeds the root conversation ID and root timestamp. |
| Thread conversation ID | descendant `[data-channel-id]`, attribute `data-channel-id` | Must match the conversation ID in the root permalink. |
| Message row | `[data-qa="message_container"]` | One message per list item in this capture. |
| Message identity | `data-msg-ts`, `data-msg-channel-id` | Root and reply timestamps are distinct; each row carries its conversation ID. |
| Message body | `[data-qa="message_content"]` | Visible message content region. |
| Sender identity/name | `[data-qa="message_sender_name"][data-message-sender]` | Sender ID is exposed on the button; its visible label is the sender name. |
| Message timestamp/permalink | `a[data-ts][href*="/archives/"]` | `data-ts` matches `data-msg-ts`; the relative permalink is validated against the conversation and timestamp. |
| Thread group boundary | `[data-qa="reply_container"] [data-qa="message_input"][data-thread-ts]` | Composer carries `data-channel-id` and `data-thread-ts` matching the thread header/root. It is a boundary marker, not a reply row. |

This single capture contained three thread-heading rows, six message rows and two matching composer boundary rows. The third group was only partially represented at the visible-list boundary and had no composer sentinel in the snapshot. The parser therefore retains visible partial groups. The archive does not expose a trustworthy reply count or pagination/continuation marker; `replyCount` and `hasMore` remain null.

Latest visible reply is selected from the observed message rows by the greatest validated Slack timestamp, excluding the root message itself. The parser does not treat the composer or the duplicated root as a reply. The root and reply permalinks are emitted only after HTTPS Slack-host, conversation-ID and message-timestamp validation.

### Unread evidence

This archive does **not** establish read/unread state:

- No captured attribute name contains `unread` on the global Threads entries.
- No row-level ARIA selected/current state or explicit unread marker was observed.
- All visible virtual-list rows have normal `fontWeight=400` and transparent backgrounds. The thread heading link is `fontWeight=700` and sender-name buttons are `fontWeight=900` across the sample; these are not a paired read/unread comparison and cannot safely be interpreted as unread.
- The unique `ariaLabelKind=threads` node is the active content-view marker, not a proven sidebar navigation unread indicator.
- The capture has no known read + unread entry pair.

Accordingly, both global navigation and entry unread values remain `UNKNOWN`. No visual heuristic is enabled. The active left-sidebar navigation control's selector/route transition is also not established by this archive; the screenshot confirms the UI location, but not the DOM contract needed for safe automated clicking.

### Implementation from this evidence

Branch `feat/global-slack-threads-read` adds an evidence-backed passive reader:

- `SlackThreadsViewDomReader` identifies the active view and the unique matching list, groups entries by root permalink/channel ID and matching composer sentinel, and extracts the latest visible reply, sender, timestamp, permalink and mention IDs.
- `SlackThreadsViewReader.readThreadsViewNow()` reads only an already-running browser page under the shared Playwright profile mutex. It does not launch a browser, navigate, click the sidebar, open a thread, scroll, advance the watcher cursor or invoke Manul intake.
- The reader verifies the current `/client/{teamId}` against `workspaceId` (or a team ID embedded in `workspaceUrl`). If the workspace ID cannot be established or the current page belongs to another workspace, it returns null. When `workspaceUrl` is only a workspace root/slug, set the explicit `workspaceId` in config.
- An absent/ambiguous Threads view returns null. Unread remains `UNKNOWN`; unsupported counts and pagination remain null.
- `PlaywrightSlackThreadsViewDomReaderTest` adds deterministic DOM fixture coverage for multiple groups, latest reply extraction, mention fields, root-only entries, permalink validation and a non-Threads page.

This completes the global-view capture and structural extraction evidence. Automated navigation to the Threads sidebar item, unread classification and isolated live E2E remain separate follow-ups.


## Provider read-only evidence review — 2026-12-25 (UI-capture boundary)

**Source:** read-only evidence collected through the connected Sphinx Lab Slack workspace (team ID `T0CJ373PAR1`; links resolve on `sphinx-lab.slack.com`). This section records **provider/API evidence only**. It is **not** Sphinx Desktop UI acceptance and it is **not** proof of historical completeness, pagination or terminal state beyond the returned terminal response. The provider read was performed with no Slack mutation.

### A / Thread retrieval — provider evidence (not UI acceptance)

- Public channel `#thread-tests` (`C0CJD6AQ5RA`), root `1795900433.979959`: `read_thread` returned the exact root plus two replies (`1795900729.203999`, `1795900733.318719`), each with exact sender ID, timestamp, `thread_ts` and stable order; `has_more=false`; `next_cursor` empty.
- Public channel `#all-sphinx-lab` (`C0CK3QVB8AC`), root `1794935651.840789`: exact root plus two replies; `has_more=false`.
- DM `D0CJBB1SMAM`, root `1794935614.816389`: exact root plus two replies; `has_more=false`. This confirms the provider API has real channel **and** DM thread examples, not only fixtures.
- A second channel thread root `1794935736.924989`: one reply; `has_more=false`.

These are Slack-provider reads. They establish that the provider exposes real thread examples with terminal `has_more=false`, but they do **not** establish Sphinx Desktop UI thread-pane row extraction, reply ordering, sender/timestamp mapping, or completeness/pagination for the UI. Thread UI-acceptance boundary remains **UNKNOWN** (see REQ-SLACK-002 live pending in #12/#59/#60).

### B / Reactions — provider evidence (not UI mutation proof)

- Existing reactions are visible in `#all-sphinx-lab`: message `1794935682.674949` has `:100:` and message `1794940857.378119` has `:eyes:`.
- A `has:reaction` search returned these existing examples. This proves reaction **state can be read** from the workspace. It does **not** prove the Sphinx UI can add or remove a reaction, and **no reaction was added or removed**. Live reaction ADD/REMOVE remains **NOT RUN / NOT VERIFIED** (see `slack-emoji-reactions-acceptance.md`).

### C / Group DM — UNKNOWN (no usable listing)

- A read-only search for existing MPIM/group-DM evidence returned no conversation. `slack_list_user_conversations` produced no usable result in this connector session.
- Group DM UI identity, participant set and composer therefore remain **UNKNOWN**. Absence of a group DM **must not be inferred from the failed listing**, and no group DM was created.

### Fresh read-only UI capture — infeasible in this environment

The repository's Playwright harness (`:connectors:slack:captureSlackUiInventory`, `SlackUiInventoryCapture`) is the only capture path for live UI evidence. It is **headed**, runs a **dedicated browser profile**, and is **operator-interactive** (`standardInput = System.in`; READY → CAPTURE → CLEARED prompts; a non-interactive run cancels on `readlnOrNull()` returning null). It supports **thread-pane purposes only** (`empty-thread-reply`, `thread-reply-draft-state`) and has **no reaction display/composer purpose and no Group DM enumeration**. In the current automated runtime there is no operator to complete Slack sign-in in the dedicated profile, and private browser profile/cookie/token inspection is prohibited by the task.

Consequently a **new** read-only UI capture of the live Sphinx Lab workspace could not be produced by that automated run. This limitation applies to that execution path; it does not negate historical sanitized UI captures reviewed in the retrospective section below. In particular, the 2026-12-17 reaction-chip/picker capture and 2026-12-24 Threads snapshot provide existing B and A structural evidence. The interactive thread-pane task itself cannot enumerate Group DMs or capture reaction controls; no historical capture reviewed so far identifies a positive Group DM route. Group DM remains **UNKNOWN**.

## Retrospective review of existing Sphinx Lab UI captures — 2026-12-25

The Library contains additional sanitized captures which were not included in the earlier Manul reconciliation. They were reviewed locally without opening a browser profile or performing any workspace interaction. The evidence below is from the exact synthetic workspace `T0CJ373PAR1`; provider reads were independently checked through the connected Slack read-only API.

### A / Global Threads view and short-thread extraction

Capture: `sphinx-slack-thread-evidence-20261224-232858.zip`, schema v7, captured 2026-12-24. The manifest identifies workspace `T0CJ373PAR1`, purpose `empty-thread-reply`, `previewOnly=true`, and reports no message text, form values, browser storage/cookies, network requests or mutating message actions. Its `threadPaneEvidence` is `AVAILABLE` for conversation `C0CK3QVB8AC`, root `1794935682.674949`, with one visible Threads marker, one visible content-view marker, one visible list, 15 visible thread rows, one root observation, one composer rendering and an empty draft.

The snapshot contains three exact root groups in `#all-sphinx-lab` (`C0CK3QVB8AC`), with the following message rows and sender IDs:

| Root timestamp | Visible message timestamps in order (root first) | Sender IDs in the same order |
|---|---|---|
| `1794935736.924989` | `1794935736.924989`, `1794936841.942579` | `U0CJD7XMS12`, `U0CJ98TCXPC` |
| `1794935682.674949` | `1794935682.674949`, `1794935694.518399` | `U0CJD7XMS12`, `U0CJ98TCXPC` |
| `1794935651.840789` | `1794935651.840789`, `1794935669.458449`, `1794935670.031989` | `U0CJ98TCXPC`, `U0CJD7XMS12`, `U0CJD7XMS12` |

For each group, the snapshot contains `message_container` rows with `data-msg-ts` and `data-msg-channel-id`, sender buttons with `data-message-sender`, timestamp/permalink anchors with `data-ts`, and a `reply_container` containing a `message_input` boundary whose `data-channel-id` and `data-thread-ts` match the root. The matching read-only Slack provider calls returned the same root/reply identities and order, with `has_more=false` and an empty continuation cursor for these short threads.

This is positive UI/provider evidence for **short visible thread groups**, root-to-conversation binding, reply ordering, sender/timestamp mapping and the matching composer boundary. It supersedes the earlier statement that no per-message reply rows were present in any available capture. It does **not** prove long-thread pagination, completeness of virtualized history outside the captured viewport, or a terminal completeness signal for arbitrary threads. Those remain **UNKNOWN**.

The specific #thread-tests root `1795900433.979959` is provider-confirmed (root plus two replies) but is not present in this 2026-12-24 UI snapshot. Do not attribute this exact root to the UI capture.

### B / Emoji reaction UI structure and existing positive chip state

Two existing sanitized captures provide complementary evidence:

- `sphinx-slack-selector-capture-20261217-235037.zip` (schema v7, route `/client/T0CJ373PAR1/C0CJ3899W8K`, channel `#mentions`) records the reaction-chip structure: three buttons with `aria-pressed=false`, an `add-reaction` control, a visible `role=dialog` picker and 131 `emoji_list_item` grid entries. This establishes the captured Add reaction/picker UI structure, not a successful mutation.
- `sphinx-slack-thread-evidence-20261224-232858.zip` records a reaction chip inside the exact message container for root `1794935682.674949`: the chip button has `aria-pressed=true`; its child `img[data-qa="emoji"]` exposes `data-stringify-emoji="100"`. A separate read-only provider lookup for that same message reports `:100:` held by the connected Sphinx Tester identity (`U0CJ98TCXPC`).

Together these captures prove that the Sphinx Lab UI renders reaction chips, exposes an Add reaction control and emoji picker, and can render a positive operator-owned chip state. **No reaction was added or removed by Sphinx during this evidence review.** Live Sphinx ADD/REMOVE behavior, final authorization, durable audit and post-mutation verification remain **NOT RUN / NOT VERIFIED**. The positive `aria-pressed=true` chip was already present in the captured workspace; it is not evidence that the Sphinx ADD action created it.

### C / Group DM route reconciliation

The mapped 53-state sanitized archive (`sphinx-slack-fixtures-mapped-post247-20261215.tar.gz`) labels four states as `direct-message-conversation` (`dm-01` to `dm-04`) and four as `dm-conversation-panel`; it contains no `group-direct-message` surface. The original operator capture note for the earlier schema-v2 inventory lists four Slack `D…` DM IDs, with three routes opened and captured and one unread route skipped; it explicitly says no Group DM route was positively identified. The later 110-state sanitizer replaced dynamic conversation identifiers and values with fixture references, so it cannot establish a real `G…` route or participant set.

This resolves the wording mismatch: older references to “direct/group DM routes” were imprecise. The available mapped captures establish **1:1 DM routes only**, not a Group DM. They do not prove that no Group DM exists elsewhere in the workspace. Group DM identity, participants and composer remain **UNKNOWN** pending an exact real `G…` route and matching participant/composer evidence.

### Safety posture (unchanged; active runtime config not verified)

No send/reply, reaction add/remove, edit/delete, read-state mutation, private profile/cookie/token inspection, or outbound configuration change was performed in this review.

**Do not treat the repository example config as proof of the active runtime configuration.** `config/sphinx.example.json` sets `sendMessagesEnabled=false`, `threadRepliesEnabled=false`, both automatic messaging/reply toggles to `false`, and `outbound.allowlistRegex=[]`. However, the preceding read-only reconciliation reported that the operator's separate `sphinx.json` still had `sendMessagesEnabled=true` and `threadRepliesEnabled=true`; those values were not changed or independently re-verified in this review. Therefore the active runtime outbound configuration is **NOT VERIFIED / NOT SAFE TO ASSUME DISABLED**. Before any live outbound acceptance, the operator must confirm the active configuration has both send/reply toggles false, automatic messaging/replies disabled, and an empty outbound allowlist. No live PASS is claimed.
