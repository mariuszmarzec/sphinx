# Offline Slack mock test matrix

## Default workflow

The Sphinx Slack implementation is developed and accepted against local deterministic Playwright fixtures first. Live Sphinx Lab E2E is a later phase and must not block this offline matrix.

All fixtures are synthetic. They use a temporary browser profile, temporary cursor and temporary SQLite database. They do not connect to Slack or invoke real outbound sending.

Run from the repository root:

```bash
./gradlew :connectors:slack:test --no-daemon --stacktrace
./gradlew :app:desktop:test --no-daemon --stacktrace
./gradlew check assemble --no-daemon --stacktrace
./gradlew build --no-daemon --stacktrace
```

Run one test:

```bash
./gradlew :connectors:slack:test --tests 'dev.mariusz.sphinx.connectors.slack.PlaywrightSlackDomFixtureTest' --no-daemon --stacktrace
./gradlew :app:desktop:test --tests 'dev.mariusz.sphinx.desktop.SlackObservationIntakeIsolationTest' --no-daemon --stacktrace
./gradlew :app:desktop:test --tests 'dev.mariusz.sphinx.desktop.SlackDiagnosticLoggerTest' --no-daemon --stacktrace
```

GitHub Actions remain disabled. Run the suite locally or through a bounded exact-SHA verification handoff; never ask Manul to implement code.

## Scenario → test → invariant

| Scenario | Existing / added test | Invariant |
| --- | --- | --- |
| Channel, 1:1 DM, group DM and FYI channel parsing | `PlaywrightSlackDomFixtureTest.Playwright source emits full DM and mention snapshots from mock Slack UI`; `...offline mock supports FYI broadcast scenario...` | Conversation kind and identity survive the real Playwright source parser. |
| Direct mention and @here classification | `SlackIntakePolicyTest` | Current-user mention and actionable @here are distinguished; FYI/no-action broadcasts are not treated as a personal action request. Background intake can still pass @here candidates to Manul for judgement. |
| Root + thread replies, reply identity and latest reply | `PlaywrightSlackDomFixtureTest.mock Slack DOM exposes conversation message mention thread and attachment context`; `PlaywrightSlackThreadsViewDomReaderTest` | Root/reply IDs, sender and timestamps are kept distinct; latest visible reply is selected without turning a composer/root duplicate into a reply. |
| Reaction, edit, delete and reply UI | `PlaywrightSlackDomFixtureTest.offline mock supports group DM navigation reactions threads edits and deletion` | Mutations are synthetic fixture actions only; they do not call a live provider. |
| Older history, burst, duplicate request and reset | `PlaywrightSlackDomFixtureTest.offline mock supports history paging burst deduplication and reset` | History is deterministic, request IDs deduplicate, and reset restores the fixture baseline. |
| Sidebar div navigation, read/unread guard and workspace route | `PlaywrightSlackDomFixtureTest.source clicks real Slack sidebar divs and only reads verified same-workspace routes`; `SlackObservationIntakeIsolationTest` | A known READ row may be observed; UNREAD and UNKNOWN are not opened; a same-workspace wrong route and cross-workspace route are rejected. |
| MCP operation names, outcomes and cache/source trace linkage | `SlackObservationIntakeIsolationTest` | `sphinx_recent_messages` and `sphinx_conversation_history` have explicit result records; a refreshed operation passes its trace ID into Playwright; a cache hit has its own operation trace and points to the source trace that populated the cache. |
| Refreshed/cached observation vs watcher intake | `SlackObservationIntakeIsolationTest.refreshed and cached connector reads do not dispatch intake or advance the watcher cursor` | MCP-style reads never write Inbox/cursor or invoke Manul/Todo; only explicit watcher intake may do so. |
| Duplicate intake / retry after persistence failure | `SlackIntakeServiceTest`; `PlaywrightSlackDomFixtureTest.failed intake is retried and successful cursor survives source restart` | Existing messages are not dispatched twice; failed intake does not advance the cursor and can be retried. |
| Empty/recent/history paging, freshness, unsupported unread | `SlackMessagingConnectorTest` | Stable cursor/freshness semantics; unsupported READ/UNREAD remains typed unsupported rather than guessed. |
| Passive global Threads read / route / hidden view / already-open | `PlaywrightSlackThreadsViewDomReaderTest` | Passive read does not launch or navigate; explicit navigation must verify exact view/workspace; unread remains UNKNOWN. |
| Diagnostic JSONL schema, permissions and write failure isolation | `SlackDiagnosticLoggerTest` | Safe structured fields only; private owner-only file permissions where supported; failed diagnostics never break application work. |
| One scan → message snapshots → intake outcome correlation | `PlaywrightSlackDomFixtureTest.mock Playwright scan emits one privacy-safe correlated diagnostic trace`; `SlackObservationIntakeIsolationTest` | All messages from a scan share one trace ID; watcher intake events use that same ID; observation-only reads emit no intake/task events. |
| Browser context close and reconnect | `PlaywrightSlackDomFixtureTest.source reconnects after the persistent browser session is closed without replaying the cursor` | A closed persistent context is recreated, recovery is logged, and the cursor prevents replay. |

The names above are the canonical suite. This matrix is deliberately explicit about which tests are DOM-only and which go through the actual source/connector/intake/SQLite boundary.

## Structured diagnostics

The application writes two separate JSONL streams below its application data directory:

- `logs/slack-diagnostics.jsonl`: privacy-safe operational traces. It contains timestamp, trace ID, component, operation name, related source trace ID for cache hits, stage, outcome, source mode, bounded workspace/conversation/message identifiers, reason codes, elapsed milliseconds and counts.
- `logs/slack-intake.jsonl`: existing durable recovery log. It can contain the full inbound event payload so a failed Manul/Todo call can be recovered. Treat it as private user data; do not paste it into issues or chat without redaction.

The diagnostic stream must never contain message text, thread text, sender display names, raw DOM, full URLs/query strings, draft/suggested outbound body, email, password, cookies, local/session storage, access tokens or browser-profile data.

### Find one trace

Replace `<APP_DATA_DIR>` and `<TRACE_ID>` with the local values:

```bash
grep '"traceId":"<TRACE_ID>"' <APP_DATA_DIR>/logs/slack-diagnostics.jsonl
```

Pretty-print a trace:

```bash
jq -s --arg trace '<TRACE_ID>' '[.[] | select(.traceId == $trace)]' \
  <APP_DATA_DIR>/logs/slack-diagnostics.jsonl
```

Expected connector/source/intake stage names include `MCP_OPERATION`, `OBSERVATION_SCAN_STARTED`, `WATCHER_SCAN_STARTED`, `BROWSER_SESSION_CREATE`, `CONVERSATION_CANDIDATES_DISCOVERED`, `CONVERSATION_CANDIDATE_SKIPPED`, `CONVERSATION_NAVIGATION`, `MESSAGE_PARSED`, `WATCHER_MESSAGE_DELIVERY`, `WATCHER_CURSOR_PERSISTED`, `INTAKE_DECISION`, `INBOX_PERSISTENCE`, `TASK_PROCESSOR` and `INTAKE_COMPLETED`.

For an observation-only read, expect `OBSERVATION_SCAN_*` and no `SLACK_INTAKE` events with that trace ID. For a watcher delivery, the source events and intake events must share one trace ID.

### Reproduce a failure

1. Identify the failing named test and fixture path from the Gradle output.
2. Run just that test with `--tests` using the commands above.
3. Capture only the trace ID and safe JSONL diagnostic rows.
4. Keep the fixture, scenario name, exact commit SHA, Gradle command, exit code and sanitized assertion/exception class together.
5. Never attach `slack-intake.jsonl`, the browser profile, raw DOM, message bodies or session artifacts to GitHub.

## Delivery gate

Issue #104 is complete only when all rows in the mock matrix have executable test coverage, diagnostic privacy/correlation tests pass, the exact-SHA full Gradle/Playwright suite and `check assemble`/`build` pass, and this document accurately describes the delivered scenarios. Only then begin the separately reported live Sphinx Lab E2E phase.
