# Slack DOM Validated Selectors Matrix

**Purpose:** Map REQ-SLACK-002 acceptance criteria → DOM evidence → selector/source path → test method.
**Base commit:** `979ca0467ee0222b8a80cea47b6cc726e601fb73` (main)
**Approved spec:** `c72d2d980ead342c2fb363aa97d81840a6307ea4` (messaging-platform.md)

All selectors below are **evidence-backed** from Sphinx Lab captures (schema v2–v4, 2026-11-17/21). No selector is inferred from display text or styling. Mock fixtures use synthetic `data-sphinx` attributes for deterministic offline tests; real selectors map to observed `data-qa` attributes.

---

## 1. Channel conversation

| Acceptance criterion | DOM evidence (slack-lab-dom-evidence.md) | Selector / source path | Test method |
|---|---|---|---|
| Channel list navigation | §16 "Sidebar item" `[data-qa="channel-sidebar-channel"]`, `data-qa-channel-sidebar-channel-id`, `data-qa-channel-sidebar-channel-type="channel"` | `SlackDomSelectors.conversationItems = "[data-qa='channel-sidebar-channel']"`<br>`conversationIdAttribute = "data-qa-channel-sidebar-channel-id"`<br>`conversationKindAttribute = "data-qa-channel-sidebar-channel-type"` | `PlaywrightSlackDomFixtureTest.source clicks real Slack sidebar divs and only reads verified same-workspace routes` |
| Channel messages | §16 "Message container" `[data-qa="message_container"]`<br>§16 "Message ID" `data-msg-ts`<br>§16 "Message conversation ID" `data-msg-channel-id` | `SlackDomSelectors.messageContainers = "[data-qa='message_container']"`<br>`messageIdAttribute = "data-msg-ts"`<br>`messageConversationIdAttribute = "data-msg-channel-id"` | `PlaywrightSlackDomFixtureTest.Playwright source emits full DM and mention snapshots from mock Slack UI` |
| Channel message content | §16 "Message content region" `[data-qa="message_content"]` | `SlackDomSelectors.messageText = "[data-qa='message_content']"` (mapped via mock `[data-sphinx='message-text']`) | Same as above |
| Sender identity | §16 "Sender ID" `data-message-sender` — **value not captured in schema v2**; schema v3 allows `U[A-Z0-9]{6,30}` pattern | `SlackDomSelectors.senderIdSelector = "[data-qa='message_sender_name']"`<br>`senderIdAttribute = "data-message-sender"` — **placeholder until schema v3 capture confirms value** | Not yet testable live; mock uses `[data-sphinx='sender']` / `data-user-id` |

---

## 2. 1:1 Direct Message (DM)

| Acceptance criterion | DOM evidence | Selector / source path | Test method |
|---|---|---|---|
| DM list navigation | §16 "Sidebar item" `[data-qa="channel-sidebar-channel"]`, `data-qa-channel-sidebar-channel-type="im"` | Same selectors as channel; `conversationKindAttribute` value `"im"` distinguishes | `PlaywrightSlackDomFixtureTest.source clicks real Slack sidebar divs...` (DMOCK123 row) |
| DM messages | Same as channel | Same as channel | `PlaywrightSlackDomFixtureTest.Playwright source emits full DM and mention snapshots...` (DM message at ts 1794852200.000100) |
| DM peer identity (for send) | Not yet captured in schema v2–v4 | `SlackDomSelectors.directMessagePeerRowSelector`, `directMessagePeerMemberSelector`, `directMessagePeerMemberIdAttribute` — **all null/placeholder** | Not implemented; send path unavailable for DM until capture |

---

## 3. Group DM (MPIM)

| Acceptance criterion | DOM evidence | Selector / source path | Test method |
|---|---|---|---|
| Group DM list navigation | §16 "Sidebar item" `[data-qa="channel-sidebar-channel"]`, `data-qa-channel-sidebar-channel-type="mpim"` — **no group DM route positively identified in schema v2 capture** (§16 "Coverage limitations") | Same selectors; `conversationKindAttribute` value `"mpim"` distinguishes | `PlaywrightSlackDomFixtureTest.offline mock supports group DM navigation reactions threads edits and deletion` (mock `G-MOCK-GROUP`) |
| Group DM messages | Same as channel | Same as channel | Same test (group message at ts 1794852300.000100) |
| **Gap** | No live schema capture of group DM route (§16: "The capture contains three direct-message routes; it does not establish group-DM behavior") | Selectors mirror channel/DM; not live-validated | Mock-only coverage |

---

## 4. Mentions (explicit user mentions)

| Acceptance criterion | DOM evidence | Selector / source path | Test method |
|---|---|---|---|
| Mention target detection | §16 "Mention target ID" `[data-member-id]` / `data-member-id` (also `data-stringify-id`); `data-stringify-type` not emitted in v2 | `SlackDomSelectors.mentionTargetSelector = "[data-member-id]"`<br>`mentionTargetAttribute = "data-member-id"` | `PlaywrightSlackDomFixtureTest.mock Slack DOM exposes conversation message mention thread and attachment context` (collects `U-MARIUSZ`, `U-BOB`) |
| Mention classification | `data-stringify-type` enum not captured in v2; schema v3 emits for fixed enum (user/broadcast/channel/emoji/file) | **Incomplete** — runtime collects observed member IDs but does not classify mention type | `SlackIntakePolicyTest` distinguishes `@here` vs user mention; `SlackIntakeServiceTest.here mention is passed to Manul instead of being auto-classified as actionable` |

---

## 5. Qualifying @here

| Acceptance criterion | DOM evidence | Selector / source path | Test method |
|---|---|---|---|
| @here detection | Not a distinct DOM attribute in v2–v4; detected via text `@here` in message content | `SlackIntakeService.HERE_MENTION_PATTERN` regex on message text | `PlaywrightSlackDomFixtureTest.Playwright source emits full DM and mention snapshots...` (`hasHereMention = true` for channel message) |
| @here classification (actionable vs FYI) | No DOM evidence; heuristic on message text | `SlackIntakePolicy.isActionableHereMention()` — text-based; `SlackIntakeServiceTest.here mention is passed to Manul instead of being auto-classified as actionable` | `SlackIntakePolicyTest`: `action @here vs FYI while preserving intake candidates`; `here mention remains a candidate for downstream Manul decision` |

---

## 6. Threads

| Acceptance criterion | DOM evidence | Selector / source path | Test method |
|---|---|---|---|
| Thread root identification | §17 "Thread root marker" `[data-qa="message_input"][data-thread-ts]`<br>§17 "Per-message thread-pane evidence" `reply_container` contains composer with `data-thread-ts` matching root `data-msg-ts` | `SlackThreadsDomSelectors.threadRootAttribute = "data-thread-root"` (mock)<br>`threadContextSelector = "[data-qa='reply_container']"` | `PlaywrightSlackDomFixtureTest.mock Slack DOM exposes conversation message mention thread and attachment context` (2 thread replies) |
| Latest visible reply extraction | §17 "Global Threads view" schema v4: `[role="listitem"][data-qa="virtual-list-item"]` → message row `[data-qa="message_container"]` with `data-msg-ts`; latest = greatest timestamp excluding root | `SlackThreadsDomSelectors.viewContainer = "[role='group'][aria-label='Threads']"`<br>`list = "[role='list']"`<br>`listItems = "[role='listitem'][data-qa='virtual-list-item']"`<br>`rootLink = "a[href*='/archives/']"` | `PlaywrightSlackThreadsViewDomReaderTest.global Threads list maps roots and latest visible replies without inferring unread state` |
| Thread sender/timestamp | §17 "Sender identity/name" `[data-qa="message_sender_name"][data-message-sender]`<br>§17 "Timestamp/permalink" `a[data-ts][href*="/archives/"]` | `SlackThreadsDomSelectors.threadMessageSenderIdSelector = "[data-qa='message_sender_name']"`<br>`threadMessageSenderIdAttribute = "data-message-sender"`<br>`threadMessageTimestampSelector = "a[data-ts]"`<br>`threadMessageTimestampAttribute = "data-ts"` | `PlaywrightSlackThreadsViewDomReaderTest` (sender `U-BOB`, timestamps validated) |

---

## 7. Attachments

| Acceptance criterion | DOM evidence | Selector / source path | Test method |
|---|---|---|---|
| Attachment ID | §16 "Attachment ID" `[data-file-id]` / `data-file-id` (one stable file ID captured) | `SlackDomSelectors.attachmentSelector = "[data-file-id]"`<br>`attachmentIdAttribute = "data-file-id"` | `PlaywrightSlackDomFixtureTest.mock Slack DOM exposes... attachment context` (`F-MOCK-RELEASE-PLAN`) |
| Attachment name/type | §16: "The example selector can preserve it; the capture does not establish file type, file name selector or a complete attachment schema" | `SlackDomSelectors.attachmentNameSelector = "[data-qa='file_name']"` — **placeholder, not live-validated** | Mock uses `[data-sphinx='attachment-name']` (synthetic) |

---

## 8. Edit / Delete

| Acceptance criterion | DOM evidence | Selector / source path | Test method |
|---|---|---|---|
| Edit detection | Not captured in schema v2–v4; hover snapshots show "More actions" accessible label (§16 "Context menu action") | No validated DOM selector; mock uses `[data-sphinx-action='edit']`, `[data-sphinx='edit-form']`, `[data-sphinx-action='save-edit']` (synthetic) | `PlaywrightSlackDomFixtureTest.offline mock supports group DM navigation reactions threads edits and deletion` |
| Delete detection | Same as edit | No validated DOM selector; mock uses `[data-sphinx-action='delete']` | Same test |
| **Gap** | No live schema capture of edit/delete state markers | Selectors remain null/placeholder in `SlackDomSelectors` | Mock-only coverage |

---

## 9. Unread / Read state

| Acceptance criterion | DOM evidence | Selector / source path | Test method |
|---|---|---|---|
| Sidebar unread detection | §16 "Unread evidence gap": no attribute contains `unread`, no class tokens retained, no computed styles captured; 72 generic badges but no association with Threads entries | `SlackDomSelectors.conversationReadStateAttribute = "data-sphinx-read-state"` (mock-only)<br>`conversationReadValue = "read"`<br>`conversationUnreadValue = "unread"` | `PlaywrightSlackDomFixtureTest.source clicks real Slack sidebar divs...` (read-only navigation; unread rows `GUNREAD1`, `DUNREAD2`, `DUNREAD3` skipped) |
| Message-level unread | Not captured | **Unsupported** — `unreadOnly=true` returns `UNSUPPORTED_CAPABILITY` | `SlackMessagingConnectorTest.unread only returns typed unsupported because validated message unread state is unavailable` |
| Global Threads unread | §17 "Unread evidence": no unread attribute, no ARIA selected/current state, font-weight/color not a paired read/unread comparison | `SlackThreadsDomSelectors` — no unread selector | `PlaywrightSlackThreadsViewDomReaderTest... without inferring unread state` |
| **Gap** | No known read + unread entry pair in any capture | Cannot configure production read-state selectors | Blocked on fresh capture with paired read/unread rows |

---

## 10. Navigation & Route Validation

| Acceptance criterion | DOM evidence | Selector / source path | Test method |
|---|---|---|---|
| Same-workspace route verification | §16 "Important runtime incompatibilities": click sidebar row → wait for `/client/{expectedWorkspaceId}/{expectedConversationId}` | `PlaywrightSlackMessageSource` navigation logic: clicks `[data-qa="channel-sidebar-channel"]`, validates URL route | `PlaywrightSlackDomFixtureTest.source clicks real Slack sidebar divs and only reads verified same-workspace routes` (blocks `DOTHER99` cross-workspace, `DMISMATCH` wrong conversation) |
| Preference gate | Not DOM; config flag | `PlaywrightSlackConfig.leaveUnseenMessagesUnreadPreferenceConfirmed` | `PlaywrightSlackDomFixtureTest.source does not navigate even read conversations without preference confirmation` |
| Global Threads navigation | §17 "Implementation": searches semantic tablist/tree for unique exact "Threads" label, verifies same-workspace Threads view | `SlackDomSelectors.threads.sidebarTabList = "[role='tablist']"`<br>`sidebarTabs = "[role='tab']"`<br>`sidebarTree = "[role='tree']"` | `PlaywrightSlackThreadsViewDomReaderTest.source blocks global Threads navigation unless leave-unseen preference is confirmed` |

---

## 11. Virtualized History / Pagination

| Acceptance criterion | DOM evidence | Selector / source path | Test method |
|---|---|---|---|
| History container | §16 "Conversation history pane" `[data-qa="message_pane"]` — correct scroll root; older content may be virtualized | Not directly mapped; `SlackSnapshotReader` uses Playwright scroll/evaluate | `PlaywrightSlackDomFixtureTest.offline mock supports history paging burst deduplication and reset` (`[data-sphinx='load-older']`) |
| Older/newer cursors | §17: "The archive does not expose a trustworthy reply count or pagination/continuation marker; `replyCount` and `hasMore` remain null" | `SlackMessagingConnector` cursor logic (stable timestamp + message ID) | `SlackMessagingConnectorTest.conversation history returns empty success and paginates roots and replies separately` |
| **Gap** | No live capture of virtualized scroll / pagination markers | Cursors work on observed rendered snapshots only | Mock-only coverage |

---

## 12. Burst / Deduplication / Cursor Recovery

| Acceptance criterion | DOM evidence | Selector / source path | Test method |
|---|---|---|---|
| Stable request ID deduplication | Not DOM; application-level | `SlackMessagingConfig.requestId`; `SlackMessagingConnector` deduplication map | `PlaywrightSlackDomFixtureTest.offline mock supports history paging burst deduplication and reset` (duplicate request ID rejected) |
| Burst send (test helper) | Not DOM; mock helper | Mock `[data-sphinx='burst']` adds 3 messages with `burst-N` request IDs | Same test |
| Cursor persistence across restart | Not DOM; file-based cursor | `PlaywrightSlackConfig.cursorFile` | `PlaywrightSlackDomFixtureTest.failed intake is retried and successful cursor survives source restart` |
| Browser reconnect without replay | Not DOM; Playwright context | `PlaywrightSlackMessageSource.resetBrowserSession()` | `PlaywrightSlackDomFixtureTest.source reconnects after the persistent browser session is closed without replaying the cursor` |

---

## Summary: Coverage Status

| Area | Live DOM evidence | Selectors configured | Mock test coverage | Live E2E |
|---|---|---|---|---|
| Channel | ✅ schema v2–v4 | ✅ | ✅ | ❌ blocked |
| 1:1 DM | ✅ schema v2–v4 | ✅ | ✅ | ❌ blocked |
| Group DM | ❌ (no route captured) | ✅ (mirror) | ✅ (mock) | ❌ blocked |
| User mentions | ✅ partial (IDs only) | ✅ | ✅ | ❌ blocked |
| @here | ❌ (text heuristic) | ✅ (regex) | ✅ | ❌ blocked |
| Threads | ✅ schema v4 (global view) | ✅ | ✅ | ❌ blocked |
| Attachments | ✅ partial (ID only) | ✅ | ✅ | ❌ blocked |
| Edit/Delete | ❌ | ❌ (placeholders) | ✅ (mock only) | ❌ blocked |
| Unread/Read | ❌ (no paired evidence) | ❌ (mock only) | ✅ (read-only guard) | ❌ blocked |
| Navigation | ✅ route validation | ✅ | ✅ | ❌ blocked |
| History pagination | ❌ (no pagination markers) | N/A (app logic) | ✅ (mock) | ❌ blocked |
| Burst/Dedup/Cursor | N/A (app logic) | N/A | ✅ | ❌ blocked |

---

## Test Method Inventory (executable)

| Test class | Method | Requirement covered |
|---|---|---|
| `PlaywrightSlackDomFixtureTest` | `on demand MCP read scans snapshots without advancing the watcher cursor` | Observation isolation |
| `PlaywrightSlackDomFixtureTest` | `source reports scan lifecycle and cursor persistence` | Cursor behavior |
| `PlaywrightSlackDomFixtureTest` | `source reconnects after the persistent browser session is closed...` | Reconnect / no replay |
| `PlaywrightSlackDomFixtureTest` | `mock Slack DOM exposes conversation message mention thread and attachment context` | Channel, DM, mentions, threads, attachments |
| `PlaywrightSlackDomFixtureTest` | `Playwright source emits full DM and mention snapshots from mock Slack UI` | Full snapshot pipeline |
| `PlaywrightSlackDomFixtureTest` | `offline mock supports group DM navigation reactions threads edits and deletion` | Group DM, reactions, threads, edit, delete |
| `PlaywrightSlackDomFixtureTest` | `offline mock supports FYI broadcast scenario...` | FYI classification |
| `PlaywrightSlackDomFixtureTest` | `offline mock supports history paging burst deduplication and reset` | History, burst, dedup, reset |
| `PlaywrightSlackDomFixtureTest` | `source clicks real Slack sidebar divs and only reads verified same-workspace routes` | Navigation, route guards |
| `PlaywrightSlackDomFixtureTest` | `source does not navigate even read conversations without preference confirmation` | Preference gate |
| `PlaywrightSlackDomFixtureTest` | `mock Playwright scan emits one privacy-safe correlated diagnostic trace` | Diagnostics |
| `PlaywrightSlackDomFixtureTest` | `missing conversation selector is diagnosed without navigating` | Selector failure visibility |
| `PlaywrightSlackDomFixtureTest` | `ambiguous stable conversation selector fails closed` | Ambiguous selector rejection |
| `PlaywrightSlackDomFixtureTest` | `conversation scan limit is explicitly reported as partial` | Partial scan |
| `PlaywrightSlackDomFixtureTest` | `navigation timeout emits a distinct diagnostic reason` | Timeout |
| `PlaywrightSlackDomFixtureTest` | `DOM supplied conversation and message IDs are validated before diagnostics` | ID validation / privacy |
| `PlaywrightSlackThreadsViewDomReaderTest` | `global Threads list maps roots and latest visible replies without inferring unread state` | Global Threads passive read |
| `PlaywrightSlackThreadsViewDomReaderTest` | `reader deduplicates repeated root headings in the visible virtualized list` | Thread dedup |
| `PlaywrightSlackThreadsViewDomReaderTest` | `source does not launch or navigate a browser for a passive Threads read` | Passive read guard |
| `PlaywrightSlackThreadsViewDomReaderTest` | `source reads global Threads from the active mock Playwright page...` | Passive read |
| `PlaywrightSlackThreadsViewDomReaderTest` | `source blocks global Threads navigation unless leave-unseen preference is confirmed` | Navigation gate |
| `PlaywrightSlackThreadsViewDomReaderTest` | `source navigates only from an exact top level sidebar label...` | Navigation specificity |
| `PlaywrightSlackThreadsViewDomReaderTest` | `source refuses Threads content after a mock sidebar click switches workspace` | Cross-workspace rejection |
| `SlackThreadsDomSelectorsTest` | `defaults provide both app shell tabs and workspace sidebar tree selectors` | Selector defaults |

---

**All 35 tests in the three core test classes pass on base commit `979ca0467ee0222b8a80cea47b6cc726e601fb73`.**

*No live Slack E2E has been performed. Live acceptance remains blocked on issues #4, #12, #59, #60.*