# Offline Slack mock test matrix

## Default workflow

The Sphinx Slack implementation is developed and accepted against local deterministic Playwright fixtures first. Live Sphinx Lab E2E is a separate phase and must not be confused with fixture verification.

All offline fixtures are synthetic. They use Playwright-managed Chromium, isolated temporary browser contexts, temporary cursor files and temporary SQLite databases; they do not connect to Slack or invoke real outbound sending.

The supported entrypoint validates the scenario catalog before running the full deterministic suite:

```bash
bash scripts/test-slack-e2e.sh offline
```

Focused module/test execution remains available through the Gradle wrapper:

```bash
./gradlew :connectors:slack:test --tests 'dev.mariusz.sphinx.connectors.slack.PlaywrightSlackDomFixtureTest' --no-daemon --stacktrace
./gradlew :connectors:slack:test --tests 'dev.mariusz.sphinx.connectors.slack.SlackMessagingConnectorTest' --no-daemon --stacktrace
./gradlew :connectors:slack:test --tests 'dev.mariusz.sphinx.connectors.slack.SlackIntakeServiceTest' --no-daemon --stacktrace
./gradlew :app:desktop:test --tests 'dev.mariusz.sphinx.desktop.SlackObservationIntakeIsolationTest' --no-daemon --stacktrace
./gradlew :app:desktop:test --tests 'dev.mariusz.sphinx.desktop.SlackDiagnosticLoggerTest' --no-daemon --stacktrace
```

For authenticated live Slack checks without MCP or an LLM, see [slack-e2e-scenarios.md](slack-e2e-scenarios.md).

## Scenario → executable test → invariant

| Scenario | Exact executable coverage | Invariant |
| --- | --- | --- |
| Channel, 1:1 DM and group DM parsing | `PlaywrightSlackDomFixtureTest.Playwright source emits full DM and mention snapshots from mock Slack UI`; `PlaywrightSlackDomFixtureTest.offline mock supports FYI broadcast scenario distinguishing it from channel DM and group DM`; `SlackIntakePolicyTest.incoming direct messages are candidates`; `SlackIntakePolicyTest.incoming group direct messages are candidates` | Conversation kind and identity survive the real Playwright source parser and intake policy. |
| Guarded Group DM manual sending | `PlaywrightSlackUiMessageSenderTest.sends an exact approved message to a group DM using the complete captured member set`; `PlaywrightSlackUiMessageSenderTest.sends to an exact group DM without the optional participant selector profile`; `PlaywrightSlackUiMessageSenderTest.group DM send fails closed when the captured header is bound to another conversation`; `PlaywrightSlackUiMessageSenderTest.group DM send fails closed when the explicit member count does not match visible members`; `PlaywrightSlackUiMessageSenderTest.group DM send fails closed when the approved participant set differs from the captured header`; `PlaywrightSlackUiMessageSenderTest.one-to-one DM send still fails closed when its peer identity selectors are absent` | Group sends require the exact active GROUP_DIRECT_MESSAGE route, complete unique member IDs bound to the same conversation, explicit member count and matching composer. Group capability does not borrow 1:1 DM peer selectors; 1:1 sends retain their own exact peer-ID guard. |
| Direct and multiple distinct user mentions, @here and FYI classification | `PlaywrightSlackDomFixtureTest.mock Slack DOM exposes conversation message mention thread and attachment context`; `PlaywrightSlackDomFixtureTest.Playwright source emits full DM and mention snapshots from mock Slack UI`; `SlackIntakePolicyTest.channel message mentioning configured user is candidate`; `SlackIntakePolicyTest.here mention remains a candidate for downstream Manul decision`; `SlackIntakePolicyTest.FYI and no action @here broadcasts are excluded from personal actions`; `SlackIntakeServiceTest.here mention is passed to Manul instead of being auto-classified as actionable` | The Playwright parser preserves two distinct mentioned user IDs; mapping correctly identifies the current user for either target; actionable @here and FYI/no-action broadcasts remain distinct. |
| Root, replies and latest visible reply | `PlaywrightSlackDomFixtureTest.mock Slack DOM exposes conversation message mention thread and attachment context`; `PlaywrightSlackThreadsViewDomReaderTest.complete global Threads list without an unread divider marks all confirmed entries read`; `PlaywrightSlackThreadsViewDomReaderTest.reader deduplicates repeated root headings in the visible virtualized list` | Root/reply IDs and timestamps remain distinct; latest visible reply is selected without confusing a composer/root duplicate for a reply. |
| Burst, duplicate, retry, cursor and restart | `PlaywrightSlackDomFixtureTest.offline mock supports history paging burst deduplication and reset`; `PlaywrightSlackDomFixtureTest.failed intake is retried and successful cursor survives source restart`; `SlackMessagingConnectorTest.stable cursor excludes newer arrivals and orders equal timestamps by message ID`; `SlackIntakeServiceTest.duplicate message is not sent to Manul twice` | Stable request IDs deduplicate, failed intake does not advance the cursor, and restart does not replay committed work. |
| Older/newer history, empty page and exhaustion | `SlackMessagingConnectorTest.conversation history returns empty success and paginates roots and replies separately`; `SlackMessagingConnectorTest.newer history direction returns oldest page and stable newer cursor`; `SlackMessagingConnectorTest.history cursor is conversation scoped while thread context is always enabled`; `PlaywrightSlackDomFixtureTest.offline mock supports history paging burst deduplication and reset` | Cursors are bound to conversation, direction and thread-context mode; empty/exhausted pages have no next cursor. |
| READ, UNREAD and UNKNOWN; workspace/route guards | `PlaywrightSlackDomFixtureTest.source clicks real Slack sidebar divs and only reads verified same-workspace routes`; `PlaywrightSlackDomFixtureTest.source does not navigate even read conversations without preference confirmation`; `SlackObservationIntakeIsolationTest.refreshed and cached connector reads do not dispatch intake or advance the watcher cursor`; `SlackMessagingConnectorTest.unread only returns typed unsupported because validated message unread state is unavailable` | Only independently known READ targets may be navigated when the preference gate is confirmed; UNREAD/UNKNOWN and wrong routes are never opened or guessed. |
| Edit, delete, reaction and reply UI | `PlaywrightSlackDomFixtureTest.offline mock supports group DM navigation reactions threads edits and deletion` | UI mutations remain synthetic fixture actions and never call a live provider. |
| Missing selector and no matching rows | `PlaywrightSlackDomFixtureTest.missing conversation selector is diagnosed without navigating` | A missing configured selector produces an explicit failure reason and no guessed target. |
| Ambiguous stable-ID selector | `PlaywrightSlackDomFixtureTest.ambiguous stable conversation selector fails closed` | Duplicate stable-ID matches are rejected; the source never chooses the first row. |
| Partial scan and navigation timeout | `PlaywrightSlackDomFixtureTest.conversation scan limit is explicitly reported as partial`; `PlaywrightSlackDomFixtureTest.navigation timeout emits a distinct diagnostic reason` | Candidate truncation and timed-out navigation are observable with explicit reason codes. |
| Browser close/reconnect | `PlaywrightSlackDomFixtureTest.source reconnects after the persistent browser session is closed without replaying the cursor` | A closed browser context is recreated and the durable cursor prevents replay. |
| Refreshed/cached observation versus watcher intake | `SlackObservationIntakeIsolationTest.refreshed and cached connector reads do not dispatch intake or advance the watcher cursor` | MCP-style reads do not write Inbox/cursor or invoke Manul/Todo; only explicit watcher intake may do so. |
| Inbox persistence and task processor | `SlackIntakeServiceTest.persists complete event context before Manul and records task result`; `SlackIntakeServiceTest.Inbox persistence exceptions are diagnosed before being rethrown`; `SlackIntakeServiceTest.final intake result log failure is visible in diagnostics`; `SlackObservationIntakeIsolationTest.refreshed and cached connector reads do not dispatch intake or advance the watcher cursor` | Inbox exceptions are visible and rethrown before task dispatch; task and persistence outcomes share the watcher trace. |
| JSONL privacy, first-write permissions and logger failure isolation | `SlackDiagnosticLoggerTest.diagnostics are append-only structured JSONL with private file permissions`; `SlackDiagnosticLoggerTest.diagnostic file failures are isolated from the application flow` | Allowlisted structured fields only; owner-only file mode is applied before first append where supported; logging failure never changes application behavior. |
| Safe @here diagnostics | `PlaywrightSlackDomFixtureTest.mock Playwright scan emits one privacy-safe correlated diagnostic trace`; `SlackDiagnosticLoggerTest.diagnostics are append-only structured JSONL with private file permissions` | MESSAGE_PARSED records an explicit boolean for @here presence and absence without message text. |
| DOM-originated identifier privacy | `PlaywrightSlackDomFixtureTest.DOM supplied conversation and message IDs are validated before diagnostics`; `SlackDiagnosticLoggerTest.invalid DOM identifiers never enter JSONL diagnostics`; `SlackIntakeServiceTest.diagnostic sanitizes malformed conversation ID`; `SlackIntakeServiceTest.diagnostic sanitizes malformed message ID`; `SlackIntakeServiceTest.diagnostic sanitizes both malformed conversation and message IDs`; `SlackIntakeServiceTest.diagnostic sanitizes overlong message ID`; `SlackIntakeServiceTest.diagnostic sanitizes overlong conversation ID` | Text-like and overlong conversation/message IDs are rejected before diagnostic emission; raw injected values never reach diagnostic events. |
| Intake → JSONL identifier privacy | `SlackDiagnosticLoggerTest.intake diagnostic sanitizes malformed IDs in production JSONL logger`; `SlackDiagnosticLoggerTest.intake diagnostic preserves valid IDs in production JSONL logger` | Production JsonlSlackDiagnosticLogger receives sanitized identifiers from SlackIntakeService.diagnostic(); text-like and overlong IDs are omitted with constant reason codes; valid IDs are preserved. |
| Thread reply ID validation | `PlaywrightSlackDomFixtureTest.DOM supplied conversation and message IDs are validated before diagnostics` (covers text-like and overlong thread reply IDs) | Text-like and overlong thread reply IDs are rejected at the DOM read boundary and the diagnostic boundary; valid replies are preserved. |
| Expected versus actual route identity | `PlaywrightSlackDomFixtureTest.source clicks real Slack sidebar divs and only reads verified same-workspace routes` | Wrong-workspace and wrong-conversation navigation record separately validated expected/actual workspace and conversation IDs, never a URL. |
| One scan → snapshots → connector/cache → intake trace | `PlaywrightSlackDomFixtureTest.mock Playwright scan emits one privacy-safe correlated diagnostic trace`; `SlackMessagingConnectorTest.empty scan cache hit retains source mode and source trace correlation`; `SlackObservationIntakeIsolationTest.refreshed and cached connector reads do not dispatch intake or advance the watcher cursor` | Empty scans retain source mode and source trace independently of snapshots; cache hits reference the scan that populated the cache; watcher intake shares the source trace. |
| Global Threads passive read, guarded navigation and trace/failure correlation | `PlaywrightSlackThreadsViewDomReaderTest.source does not launch or navigate a browser for a passive Threads read`; `PlaywrightSlackThreadsViewDomReaderTest.source reads global Threads from the active mock Playwright page without advancing watcher cursor`; `PlaywrightSlackThreadsViewDomReaderTest.Threads source and connector record FAILED with the same trace when DOM capture throws`; `SlackMessagingConnectorTest.Threads source failures retain the connector trace and emit FAILED diagnostics`; `PlaywrightSlackThreadsViewDomReaderTest.source blocks global Threads navigation unless leave-unseen preference is confirmed`; `PlaywrightSlackThreadsViewDomReaderTest.source navigates only from an exact top level sidebar label and verifies Threads in workspace`; `PlaywrightSlackThreadsViewDomReaderTest.source refuses Threads content after a mock sidebar click switches workspace` | Successful and failed read/navigation paths are exercised through the real connector and Playwright source; source and connector diagnostics share the operation trace and failures are rethrown after recording FAILED. |

The method names above are copied from the current test sources. Keep this table synchronized with executable methods; do not substitute class names or informal descriptions for missing tests.

## Structured diagnostics

The application writes two separate JSONL streams below its application data directory:

- `logs/slack-diagnostics.jsonl`: privacy-safe operational traces. It contains timestamp, trace ID, component, operation name, related source trace ID for cache hits, stage, outcome, source mode, a boolean @here flag, bounded identifiers, expected/actual route workspace and conversation identifiers, reason codes, elapsed milliseconds and counts.
- `logs/slack-intake.jsonl`: existing durable recovery log. It can contain the full inbound event payload so a failed Manul/Todo call can be recovered. Treat it as private user data; do not paste it into issues or chat without redaction.

The diagnostic stream must never contain message text, thread text, sender display names, raw DOM, full URLs/query strings, draft/suggested outbound body, email, password, cookies, local/session storage, access tokens or browser-profile data.

### Find one trace

Replace `<APP_DATA_DIR>` and `<TRACE_ID>` with local values:

```bash
grep '"traceId":"<TRACE_ID>"' <APP_DATA_DIR>/logs/slack-diagnostics.jsonl
```

Pretty-print a trace:

```bash
jq -s --arg trace '<TRACE_ID>' '[.[] | select(.traceId == $trace)]' \
  <APP_DATA_DIR>/logs/slack-diagnostics.jsonl
```

Expected connector/source/intake stage names include `MCP_OPERATION`, `THREADS_VIEW_READ_STARTED`, `THREADS_VIEW_READ_COMPLETED`, `THREADS_VIEW_READ_FAILED`, `THREADS_NAVIGATION_STARTED`, `THREADS_NAVIGATION_COMPLETED`, `THREADS_NAVIGATION_FAILED`, `OBSERVATION_SCAN_STARTED`, `WATCHER_SCAN_STARTED`, `BROWSER_SESSION_CREATE`, `CONVERSATION_CANDIDATES_DISCOVERED`, `CONVERSATION_CANDIDATE_SKIPPED`, `CONVERSATION_NAVIGATION`, `CONVERSATION_SCAN_LIMIT`, `MESSAGE_PARSED`, `WATCHER_MESSAGE_DELIVERY`, `WATCHER_CURSOR_PERSISTED`, `INTAKE_DECISION`, `INBOX_PERSISTENCE`, `INTAKE_LOG_WRITE`, `INTAKE_RESULT_LOG`, `TASK_PROCESSOR` and `INTAKE_COMPLETED`.

For a passive global Threads read or explicit Threads navigation, expect the connector `MCP_OPERATION` and Playwright source lifecycle events to share the same trace ID and operation name (`sphinx_threads_view` or `sphinx_navigate_threads_view`). A source exception must emit a source `*_FAILED` event and a connector `MCP_OPERATION` with outcome `FAILED` before it is rethrown. For an observation-only message read, expect `OBSERVATION_SCAN_*` and no `SLACK_INTAKE` events with that trace ID. For a watcher delivery, source events and intake events must share one trace ID. A cache-hit connector event must carry its own operation trace and the cached source trace in `sourceTraceId`, including when the source scan returned zero snapshots.

### Reproduce a failure

1. Identify the failing named test and fixture path from the Gradle output.
2. Run just that test with `--tests` using the commands above.
3. Capture only the trace ID and safe JSONL diagnostic rows.
4. Keep the fixture, scenario name, exact commit SHA, Gradle command, exit code and sanitized assertion/exception class together.
5. Never attach `slack-intake.jsonl`, the browser profile, raw DOM, message bodies or session artifacts to GitHub.

## Delivery gate

Issue #104 is complete only when every row above has executable test coverage, diagnostic privacy/correlation tests pass, the exact-SHA focused and full Gradle/Playwright suites plus `check assemble` and `build` pass, and this document accurately describes the delivered scenarios. Only then begin the separately reported live Sphinx Lab E2E phase.
