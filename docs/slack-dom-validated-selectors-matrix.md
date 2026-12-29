# Slack DOM validated selectors and coverage matrix

**Purpose:** Evidence ledger for REQ-SLACK-002. This document distinguishes real Sphinx Lab observations, production selector configuration, synthetic offline fixtures, and unresolved live-only behavior.

**Evidence set:** manifest-approved sanitized Sphinx Lab captures from 2026-11-17 through 2026-11-24, including the 32-snapshot inventory referenced by #28 and schema-v6 captures recorded in #84.  
**Code baseline:** `main` at `979ca0467ee0222b8a80cea47b6cc726e601fb73`.  
**Approved specification:** `c72d2d980ead342c2fb363aa97d81840a6307ea4`.

> A selector appearing in a mock fixture is not evidence that Slack uses that selector. A test against synthetic HTML proves offline behavior only. No live Slack navigation or live E2E was performed as part of this matrix.

## Evidence status definitions

- **Captured:** the selector or attribute was observed in a sanitized real Slack capture.
- **Configured / implemented:** production source has a corresponding selector or parser path; this does not by itself prove a live end-to-end result.
- **Mock-only:** selector/value exists only in the deterministic `data-sphinx` fixtures or a test fake.
- **Unknown / pending:** available captures do not establish the behavior. Keep the model fail-closed and do not infer a value.

## 1. Workspace shell and conversation navigation

| Surface | Captured evidence | Production path | Offline test | Status |
|---|---|---|---|---|
| Workspace route | Sanitized routes use `/client/{workspaceId}` and `/client/{workspaceId}/{conversationId}`. | `PlaywrightSlackMessageSource.kt` validates HTTPS Slack host, expected workspace and expected conversation after navigation. | `PlaywrightSlackDomFixtureTest.source clicks real Slack sidebar divs and only reads verified same-workspace routes`; `PlaywrightSlackDomFixtureTest.navigation timeout emits a distinct diagnostic reason`. | Captured route shape; offline route guard only. |
| Channel / 1:1 DM row | `[data-qa="channel-sidebar-channel"]`; attributes `data-qa-channel-sidebar-channel-id` and `data-qa-channel-sidebar-channel-type`. The captures include channel and `im` rows. | Configured via `SlackDomSelectors.conversationItems`, `conversationIdAttribute` and `conversationKindAttribute`; the reader does not rely on a row `href`. | `PlaywrightSlackDomFixtureTest.source clicks real Slack sidebar divs and only reads verified same-workspace routes`. | Captured selector and attributes; fixture exercises production reader. No live E2E claim. |
| Group DM row | No group-DM route was positively identified in the sanitized captures used for this implementation. | Do not claim live MPIM selector validation. The same generic row selector can be exercised with a synthetic `mpim` value, but that is not live evidence. | `PlaywrightSlackDomFixtureTest.offline mock supports group DM navigation reactions threads edits and deletion`. | Mock-only for group DM; live capture required. |
| Missing / ambiguous route candidates | Not a Slack selector observation; these are defensive application behaviors. | Stable IDs are validated and ambiguous candidates fail closed. | `PlaywrightSlackDomFixtureTest.missing conversation selector is diagnosed without navigating`; `PlaywrightSlackDomFixtureTest.ambiguous stable conversation selector fails closed`. | Offline guard coverage. |

## 2. Message rows and identity metadata

| Field | Captured evidence | Production path | Offline test | Status |
|---|---|---|---|---|
| Message row | `[data-qa="message_container"]`. | `SlackDomSelectors.messageContainers`; Threads reader uses `SlackThreadsDomSelectors.messageContainer`. | `PlaywrightSlackDomFixtureTest.Playwright source emits full DM and mention snapshots from mock Slack UI`; `PlaywrightSlackThreadsViewDomReaderTest.global Threads list maps roots and latest visible replies without inferring unread state`. | Captured; fixture coverage. |
| Message timestamp / identity | `data-msg-ts` on message rows; timestamp links expose `data-ts`. | `messageIdAttribute`, `timestampSelector` and `timestampAttribute`; Threads reader validates Slack timestamp format. | `PlaywrightSlackDomFixtureTest.DOM supplied conversation and message IDs are validated before diagnostics`; `PlaywrightSlackThreadsViewDomReaderTest.global Threads list maps roots and latest visible replies without inferring unread state`. | Attribute names and timestamp-shaped values captured. |
| Conversation identity | `data-msg-channel-id` on message rows. | `SlackDomSelectors.messageConversationIdAttribute`; Threads reader cross-checks row identity against root permalink/conversation. | `PlaywrightSlackThreadsViewDomReaderTest.global Threads list maps roots and latest visible replies without inferring unread state`. | Captured; fixture coverage. |
| Message content region | `[data-qa="message_content"]`. Capture tooling deliberately does not export message text. | `SlackDomSelectors.messageText` and `SlackThreadsDomSelectors.messageTextSelector`. | `PlaywrightSlackDomFixtureTest.mock Slack DOM exposes conversation message mention thread and attachment context`. | Selector captured; message bodies are not part of evidence artifacts. |
| Sender identity | `[data-qa="message_sender_name"]` and attribute name `data-message-sender` are present in the evidence. Do not treat mock IDs such as `U-BOB` as real Slack IDs or as proof of a captured production value. | `SlackThreadsDomSelectors.senderNameSelector` and `senderIdAttribute`. The sanitized evidence does not justify claiming complete live sender-ID value coverage for all message views. | Thread-reader fixtures exercise synthetic sender values; `PlaywrightSlackThreadsViewDomReaderTest.global Threads list maps roots and latest visible replies without inferring unread state`. | Attribute/selector observed; full sender-value validation remains partial. |
| Permalink | Sanitized archive paths use `/archives/{conversationId}/p{timestamp}`; Threads message links use `a[data-ts][href*="/archives/"]`. | `SlackPermalinkResolver` validates HTTPS Slack host, conversation ID and timestamp before emitting a permalink. | `PlaywrightSlackThreadsViewDomReaderTest.global Threads list maps roots and latest visible replies without inferring unread state`. | Captured and guarded; mock tests only. |

## 3. Mentions and broadcast classification

| Behavior | Captured evidence | Production path | Offline test | Status |
|---|---|---|---|---|
| Explicit user mention target | `[data-member-id]` / `data-member-id` is present in the sanitized evidence. | `SlackDomSelectors.mentionTargetSelector` and `mentionTargetAttribute`; parser collects safe member IDs. | `PlaywrightSlackDomFixtureTest.mock Slack DOM exposes conversation message mention thread and attachment context`; `PlaywrightSlackDomFixtureTest.Playwright source emits full DM and mention snapshots from mock Slack UI`. | Target IDs captured; complete mention-kind classification is separate. |
| Mention kind | Schema-v3 capture utility allowlists fixed `data-stringify-type` enum values, but the available artifacts do not provide complete coverage of every mention kind in every view. | Runtime must not infer mention kind from display text where the enum is absent. | `SlackMessagingConnectorTest.recent messages include direct group mention and here candidates but exclude own and ordinary messages`. | Partial. |
| `@here` | No dedicated real-DOM attribute/selector was established. The application detects `@here` from message text after parsing; it is not a DOM selector. | `SlackIntakeService.HERE_MENTION_PATTERN` and `SlackIntakePolicy`. Actionable vs FYI remains a downstream policy decision. | `SlackIntakePolicyTest.here mention remains a candidate for downstream Manul decision`; `SlackIntakePolicyTest.actionable here mention is included in personal reads`; `SlackIntakePolicyTest.FYI and no action @here broadcasts are excluded from personal actions`; `SlackIntakeServiceTest.here mention is passed to Manul instead of being auto-classified as actionable`. | Offline policy coverage; no live @here scenario claimed. |

## 4. Global Threads view

The schema-v4/v6 captures concern the **already-open global Threads content view**, not the sidebar click target. The view marker and list are separate DOM roots/portals. Two `[role="list"]` elements can exist, so selecting the first list by DOM order is unsafe.

| Purpose | Captured selector / attribute | Production path | Offline test | Status |
|---|---|---|---|---|
| Active Threads content marker | `[role="group"][aria-label="Threads"]`. | `SlackThreadsDomSelectors.viewContainer`; reader requires one visible marker. | `PlaywrightSlackThreadsViewDomReaderTest.reader ignores a hidden Threads view marker`; `PlaywrightSlackThreadsViewDomReaderTest.reader returns null when the global Threads view is not open`. | Captured; passive reader implemented. This is not proof of sidebar navigation selector. |
| Threads list | `[role="list"]`; multiple lists exist, so reader identifies the unique list containing a valid root-heading structure. | `SlackThreadsDomSelectors.list` plus candidate-root matching. | `PlaywrightSlackThreadsViewDomReaderTest.global Threads list maps roots and latest visible replies without inferring unread state`. | Captured; fixture coverage for uniqueness. |
| Virtualized item | `[role="listitem"][data-qa="virtual-list-item"]`. | `SlackThreadsDomSelectors.listItems`. | `PlaywrightSlackThreadsViewDomReaderTest.reader deduplicates repeated root headings in the visible virtualized list`. | Captured; only currently rendered rows are available. |
| Thread root | Root permalink `a[href*="/archives/"]` with validated conversation ID/timestamp. | `SlackThreadsDomSelectors.rootLink`; `SlackThreadsViewDomReader` validates the permalink and root identity. | `PlaywrightSlackThreadsViewDomReaderTest.global Threads list maps roots and latest visible replies without inferring unread state`. | Captured and implemented. |
| Message rows inside Threads | `[data-qa="message_container"]`, `data-msg-ts`, `data-msg-channel-id`. | `SlackThreadsDomSelectors.messageContainer`, `messageIdAttribute`, `messageConversationIdAttribute`. | `PlaywrightSlackThreadsViewDomReaderTest.global Threads list maps roots and latest visible replies without inferring unread state`. | Captured; parser excludes the root when selecting latest visible reply. |
| Group boundary | `[data-qa="reply_container"] [data-qa="message_input"][data-thread-ts]`; composer carries `data-channel-id` and `data-thread-ts`. | `SlackThreadsDomSelectors.replyComposerSelector`, `replyComposerChannelIdAttribute`, `replyComposerRootTimestampAttribute`. | `PlaywrightSlackThreadsViewDomReaderTest.mismatched composer sentinel does not split the current thread group`. | Captured; composer is a boundary sentinel, not a reply message. |
| Threads sender / timestamp | `[data-qa="message_sender_name"]`, `data-message-sender`, and `a[data-ts][href*="/archives/"]`. | `senderNameSelector`, `senderIdAttribute`, `timestampSelector`, `timestampAttribute`, `messagePermalinkSelector`. | Thread-reader fixture verifies synthetic sender/timestamp fields. | Attribute names observed; do not interpret synthetic fixture values as live captured identities. |

The #84 schema-v6 global Threads capture contains 12 visible list rows and three thread roots, including a partial group at the visible-list boundary. It does not establish a reliable reply count or continuation marker. The reader preserves visible partial groups and leaves unsupported counts/pagination unavailable.

## 5. Per-message thread pane

- Captured: `[data-qa="reply_container"]`; composer `[data-qa="message_input"]` with `data-channel-id`, `data-thread-key` and `data-thread-ts`; the duplicated root row's `data-msg-ts` matches the composer root timestamp.
- Not established: actual reply-message rows inside this per-message pane, reply ordering, or complete reply sender/timestamp mapping from that capture.
- `data-thread-root`, `data-thread-message-id` and `data-sphinx-thread-*` fixture fields are synthetic mock data. They must not be documented as live Slack selectors.
- Offline coverage: `PlaywrightSlackDomFixtureTest.mock Slack DOM exposes conversation message mention thread and attachment context`; global Threads behavior is tested separately by `PlaywrightSlackThreadsViewDomReaderTest.global Threads list maps roots and latest visible replies without inferring unread state`.

## 6. Composer and outbound controls

- Captured in #84: `[data-qa="message_input_container"]`, `[data-qa="message_input"]`; channel and 1:1 DM composer structures were inspected. The capture records the send-action control category but deliberately does not export the `aria-disabled` value.
- Runtime sender checks the actual control state and fails closed unless the native enabled state and `aria-disabled="false"` are both observed; no missing value is treated as enabled.
- Relevant offline tests: `PlaywrightSlackUiMessageSenderTest.does not click when aria-disabled is missing or unknown`; `PlaywrightSlackUiMessageSenderTest.does not click when aria-disabled is true even if the native button is enabled`; `PlaywrightSlackUiMessageSenderTest.refuses ambiguous duplicate composer groups`; `PlaywrightSlackUiMessageSenderTest.refuses a direct message whose captured peer does not match the approved destination`.
- This matrix does not authorize a live send. Keep `slack.sendMessagesEnabled=false` and `outbound.allowlistRegex=[]`; a live send requires separate explicit approval.

## 7. Attachments and reactions

| Area | Captured evidence | Production / test status |
|---|---|---|
| Attachment ID | One `data-file-id` value was safely captured. | ID preservation can be configured through `attachmentSelector` / `attachmentIdAttribute`; the available capture does not establish a stable file-name or file-type selector. `[data-qa="file_name"]` is not a validated selector and must not be configured from this evidence. Mock attachment tests use synthetic `data-sphinx` attributes. |
| Reactions | 2026-12-17 Sphinx Lab capture (`/client/T0CJ373PAR1/C0CJ3899W8K`): one visible message contained a reaction `role="group"` with three `button[aria-pressed="false"]` chips; each chip contained `img[data-qa="emoji"][data-stringify-emoji]`. The same message exposed an Add reaction control (sanitized label kind `add-reaction`). The open picker was a `role="dialog"` containing `button[role="gridcell"][data-qa="emoji_list_item"][data-name]` entries and `button[data-qa="emoji_group_tab_search"]`. | The inventory now preserves bounded aliases only in the captured chip-image and picker-entry contexts. The reaction reader now supports a chip child selector + emoji attribute and exact operator state values on the chip itself (e.g. `aria-pressed="true"/"false"`), while retaining the legacy indicator path for offline fixtures. Offline regression covers the captured chip structure and rejects unknown pressed values. The capture still does not establish a positive live `aria-pressed="true"` case or positive conversation READ evidence. Picker ownership now supports two explicit modes: `EXPLICIT_TARGET_ATTRIBUTES` (the default, requiring exact message and conversation attributes on the picker root) and opt-in `CAUSAL_SINGLETON` (requires no visible picker before clicking the exact message Add reaction control, exactly one visible picker afterward, and continuity of the same DOM node through the final authorization/revalidation gap). The causal mode is covered by offline tests but is not enabled by default and does not waive the positive READ or operator-owned reaction evidence gates. Live reaction capability remains disabled until all live acceptance gates pass. |

## 8. Edit and delete

- Hover capture exposes the accessible-label category `More actions`; it does not establish stable edit/delete action selectors or prove that a deleted/edited state marker is present.
- Production edit/delete selectors remain unsupported. Mock-only actions `data-sphinx-action="edit"` and `data-sphinx-action="delete"` are synthetic.
- Offline mock test: `PlaywrightSlackDomFixtureTest.offline mock supports group DM navigation reactions threads edits and deletion`. This is not live edit/delete evidence.

## 9. Read / unread state

- The 2026-11-30 schema-v6 capture did not contain a labelled READ/UNREAD pair. The follow-up schema-v7 capture now supplies the independently labelled READ cat thread and UNREAD “wale w chuja” thread, with an explicit Unread divider between the latter's root and reply rows.
- Do not infer unread from boldness, font weight, foreground/background color, generic badges or sender-name styling.
- When duplicate rows share a root identity, conflicting unread observations (including a known state paired with `UNKNOWN`) normalize to `UNKNOWN`; identical observations preserve their shared state. Offline regression: `SlackThreadsViewSnapshotTest.duplicate root observations with conflicting unread states collapse to unknown`. This is defensive data normalization only and is not evidence of a live Slack unread signal.
- Schema v7 capture adds `unreadMarkerDetected`, a per-node boolean indicating that an explicit `unread` token was found in the element or one of its four nearest ancestors (`aria-label`, `data-qa`, `data-testid` or class). It deliberately exports no raw label/class. A false value is absence of a detected marker on that DOM node, not a standalone READ signal.
- Operator-labelled live pair from the 2026-11-30 schema-v7 capture: the cat thread is READ (root `1794935736.924989`, latest reply `1794936841.942579`); the thread labelled “wale w chuja” is UNREAD (root `1794935682.674949`, reply `1794935694.518399`). Two explicit unread-marker nodes (`hr` divider and label span) occur in DOM order between the unread thread's root message row and its reply row. The READ cat thread has no such marker in its group.
- The reader scopes explicit unread markers to the selected Threads list's document-order range, maps a marker between rows to the first following virtual list item, and carries that marker into the active thread group. A marker associated with a thread group means **UNREAD**, even if other fields in that group are partial. **READ** requires a latest visible reply, a matching composer boundary confirming that the thread group is complete, no group-scoped marker, and at least one explicit unread marker observed elsewhere in the same selected list. All other cases remain **UNKNOWN**, including marker-less lists, root-only entries without a marker, and partial groups without a matching boundary. Sidebar unread badges outside the Threads list are ignored. Offline regression covers the labelled READ/UNREAD pair shape. Mock-only `data-sphinx-read-state` values remain fixture controls, not production Slack selectors.
- The model deliberately defaults unobserved state to UNKNOWN: `SlackThreadsViewSnapshotTest.unobserved unread state defaults to unknown rather than read`.
- Message-level unread filtering is unsupported: `SlackMessagingConnectorTest.unread only returns typed unsupported because validated message unread state is unavailable`.
- Offline fail-closed regression: `PlaywrightSlackThreadsViewDomReaderTest.typography and unrelated badges never promote unknown Threads state` varies bold/white versus normal/light typography and includes an unrelated generic navigation badge; both global navigation and entry state must remain `UNKNOWN`. This prevents false positives but does not identify a real Slack unread signal.
- The live reader and capture utility must remain passive: they must not open an unread entry or mutate read state. A human may prepare a labelled test pair in the disposable Sphinx Lab workspace before capture; this setup is documented in [the Threads read-state capture runbook](slack-threads-read-unread-capture.md).

## 10. History, virtualization and pagination

- Captured conversation history scroll root: `[data-qa="message_pane"]`. The live backfill resolves exactly one visible pane, scopes message collection to that pane and exact `data-msg-channel-id`, and does not infer a scroll root from ancestor CSS overflow heuristics. It preserves the pre-read viewport by accounting for older content prepended above the original scroll position, then verifies that the initially visible message IDs are visible again. Missing/ambiguous roots or failed viewport restoration return diagnostics rather than silently leaving the user at the history start. The #28 inventory shows bounded scroll/history samples but does not establish a durable Slack pagination/continuation attribute.
- Global Threads uses virtualized rows `[role="listitem"][data-qa="virtual-list-item"]`; only currently rendered rows are available to the reader.
- Offline pagination and cursor behavior is covered by `PlaywrightSlackDomFixtureTest.offline mock supports history paging burst deduplication and reset`, `SlackMessagingConnectorTest.conversation history returns empty success and paginates roots and replies separately`, and `SlackMessagingConnectorTest.history cursor is scoped to conversation and thread context`.
- These tests establish offline behavior, not live completeness of older/newer history navigation.

## 11. Keyboard and focus behavior

The sanitized structural evidence identifies roles, visible controls and some accessible-label categories. It does not establish a complete keyboard/focus contract for every channel, DM, Threads or composer interaction. Do not claim keyboard navigation is live-validated from selector or fixture tests alone. Record future observations against an isolated, separately approved scenario.

## 12. Exact offline test inventory

The following methods exist on the referenced `main` code baseline. They run against deterministic mock HTML, fake providers or snapshot fixtures unless explicitly stated otherwise; none is a live Slack E2E test.

**Conversation reader / mock:**
- `PlaywrightSlackDomFixtureTest.source clicks real Slack sidebar divs and only reads verified same-workspace routes`
- `PlaywrightSlackDomFixtureTest.missing conversation selector is diagnosed without navigating`
- `PlaywrightSlackDomFixtureTest.ambiguous stable conversation selector fails closed`
- `PlaywrightSlackDomFixtureTest.conversation scan limit is explicitly reported as partial`
- `PlaywrightSlackDomFixtureTest.navigation timeout emits a distinct diagnostic reason`
- `PlaywrightSlackDomFixtureTest.DOM supplied conversation and message IDs are validated before diagnostics`
- `PlaywrightSlackDomFixtureTest.mock Slack DOM exposes conversation message mention thread and attachment context`
- `PlaywrightSlackDomFixtureTest.Playwright source emits full DM and mention snapshots from mock Slack UI`
- `PlaywrightSlackDomFixtureTest.offline mock supports group DM navigation reactions threads edits and deletion`
- `PlaywrightSlackDomFixtureTest.offline mock supports FYI broadcast scenario distinguishing it from channel DM and group DM`
- `PlaywrightSlackDomFixtureTest.offline mock supports history paging burst deduplication and reset`

**Global Threads reader / navigation:**
- `PlaywrightSlackThreadsViewDomReaderTest.global Threads list maps roots and latest visible replies without inferring unread state`
- `PlaywrightSlackThreadsViewDomReaderTest.reader deduplicates repeated root headings in the visible virtualized list`
- `PlaywrightSlackThreadsViewDomReaderTest.mismatched composer sentinel does not split the current thread group`
- `PlaywrightSlackThreadsViewDomReaderTest.reader ignores a hidden Threads view marker`
- `PlaywrightSlackThreadsViewDomReaderTest.source does not launch or navigate a browser for a passive Threads read`
- `PlaywrightSlackThreadsViewDomReaderTest.source reads global Threads from the active mock Playwright page without advancing watcher cursor`
- `PlaywrightSlackThreadsViewDomReaderTest.source navigates only from an exact top level sidebar label and verifies Threads in workspace`
- `PlaywrightSlackThreadsViewDomReaderTest.source refuses Threads content after a mock sidebar click switches workspace`
- `PlaywrightSlackThreadsViewDomReaderTest.source does not report navigation when exact label click fails to show Threads view`
- `SlackThreadsDomSelectorsTest.defaults provide both app shell tabs and workspace sidebar tree selectors`

**Policy / unknown-state guards:**
- `SlackIntakePolicyTest.here mention remains a candidate for downstream Manul decision`
- `SlackIntakePolicyTest.actionable here mention is included in personal reads`
- `SlackIntakePolicyTest.FYI and no action @here broadcasts are excluded from personal actions`
- `SlackMessagingConnectorTest.unread only returns typed unsupported because validated message unread state is unavailable`
- `SlackThreadsViewSnapshotTest.unobserved unread state defaults to unknown rather than read`

## 13. Verification boundary

The full offline code baseline was verified on the exact PR #105 head `887ef559d6d79552fd27b45aded2d7ed6ec74408`, subsequently merged to `main` as `979ca0467ee0222b8a80cea47b6cc726e601fb73`. The accepted report records 140 Slack connector tests across 15 classes and 17 desktop tests across 7 classes, plus `check assemble` and `build` exit code 0 using Temurin JDK 21.0.13 and Gradle 8.10. Those results are the existing code baseline; this documentation-only change does not claim a new test execution.

**REQ-SLACK-002 remains `in_progress`.** Live acceptance, seeded scenarios and the independently known READ/UNREAD pair remain open in #4/#12/#59/#60. No live Slack interaction or message send is claimed.


## 14. Capture-derived global Threads fixture (offline-only)

**Fixture:** `connectors/slack/src/test/resources/slack/fixtures/sphinx-lab-schema-v4-threads.html`.  
**Test:** `PlaywrightSlackCaptureDerivedThreadsFixtureTest.sanitized schema v4 capture maps visible groups and retains final partial group`.

**Exact provenance**
- Library manifest: `manifest.json` captured 2026-11-22; its single listed snapshot is `001-workspace-shell-workspace.json`.
- Snapshot: schemaVersion `4`, route `/client/T0CJ373PAR1`, 865 visible nodes.
- Manifest flags: preview-only structural metadata; no message text, form values, cookies/browser storage, network requests or mutating actions. The manifest explicitly says that only the manually selected view was captured and no conversation was opened or scrolled.
- Fixture preserves the captured Threads `role=group` marker, the two distinct `role=list` containers, 11 rendered virtualized rows, three root permalink groups, six message rows, two reply-composer boundaries and allowlisted workspace/channel/member IDs and timestamps.
- Message content nodes are empty and display-name/accessibility labels are removed. The raw accessible label was redacted; `aria-label="Threads"` is a normalized fixture value derived from the captured `ariaLabelKind="threads"` enum, not the recovered raw attribute.
- The final group has no composer sentinel in the captured viewport; the test verifies visible partial-group retention, with `hasMore` and replyCount left null.
- A 1px minimum-height is applied only to the two list containers and the Threads marker so Playwright treats these empty-text sanitized containers as visible; this is test-fixture geometry, not a production selector or live-DOM claim.

This test calls the existing production `SlackThreadsViewDomReader.capture` and `SlackThreadsDomSelectors`, rather than a separate parser. It is offline verification only, not live Slack E2E. The Library manifest currently available for this task lists no separate channel-composer or DM-composer snapshot files; those views are not claimed by this fixture. It does not establish group-DM behavior, edit/delete selectors, unread markers, pagination continuity or keyboard/focus behavior. Unread remains UNKNOWN.

No Gradle test was run specifically for this new fixture when this change was authored; exact-SHA execution evidence must be added separately.
