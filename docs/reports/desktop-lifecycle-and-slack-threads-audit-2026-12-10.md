# Desktop Lifecycle and Slack Threads Reader — Audit and Evidence Reconciliation

**Date:** 2026-12-10  
**Repository:** mariuszmarzec/sphinx  
**Baseline Commit:** `b72cb4cc698ac0e31180b3fbf2774360704736fa`  
**Approved Specification:** `c72d2d980ead342c2fb363aa97d81840a6307ea4` (messaging-platform.md)  
**Feature Branch:** `fix/desktop-lifecycle-and-slack-threads-verification`  
**Related Issues:** #15 (REQ-OPS-001), #12/#57/#59/#60 (REQ-SLACK-002), #13/#26/#60 (REQ-TEST-001)

---

## Executive Summary

This report reconciles the December 10, 2026 Desktop lifecycle and Slack Threads observations with the code that is actually present on the PR #154 baseline.

The PR #154 branch contains three changes: a correction to the offline Slack mock fixture test, an implementation-status registry update, and this report. It does **not** add or modify the Desktop runtime lifecycle implementation or the Slack Threads DOM reader. Those diagnostic changes were already merged in PRs #149–#152.

**Current evidence supports:**
1. Desktop startup reaches `RUNTIME_STARTED`, but the user's later Gradle `exit value 1` has not been explained. Existing logs do not establish whether the JVM exited explicitly, was terminated externally, or failed in another way.
2. The passive Slack Threads read sees a visible Threads view marker and list-like DOM, but identifies zero valid root rows. The supplied DOM evidence does not establish why the global list is unavailable.
3. The implementation agent reports 204 passing tests locally. The PR GitHub Actions Build workflow also passed, although some test task outputs were restored from Gradle cache.

**No root cause is claimed for the Desktop process termination or the Slack global Threads extraction failure.** The relevant live acceptance remains open.

---

## 1. Desktop Runtime Lifecycle Audit (REQ-OPS-001)

### 1.1 Remaining diagnostic gaps

The earlier PRs #149–#152 added startup/Compose lifecycle events, an uncaught-exception handler, and HotSpot fatal-error-file configuration. The following gaps remain in the current implementation:

| Remaining gap | Impact | Evidence |
|----------------|--------|----------|
| No JVM shutdown hook or signal-triggered runtime cleanup | A JVM shutdown sequence initiated by SIGTERM or explicit exit does not currently have a dedicated hook that calls `SphinxDesktopRuntime.close()` | No `addShutdownHook` registration in the reviewed Desktop code |
| No per-run correlation in lifecycle events | Two or more JVMs append to the same file, making it difficult to identify which run produced the last event | Current records include PID but no run ID, parent PID, or build commit |
| Uncaught-exception handler has limited coverage | It does not generally observe explicit `System.exit`, SIGKILL, or every native fatal termination | Handler is registered with `Thread.setDefaultUncaughtExceptionHandler`; HotSpot fatal logs are configured separately |
| No bounded rotation for the app-level logs | Repeated launches/failures can grow the append-only lifecycle/crash logs | No rotation or retention code found in `DesktopCrashDiagnostics` |
| The reported exit-code-1 termination is unexplained | The application reached `RUNTIME_STARTED`, but the later reason for JVM termination is not known | No shutdown marker, uncaught-exception report, or HotSpot `hs_err` file was present in the supplied logs |

The remainder of this section documents what instrumentation already exists and what it does not establish.

### 1.2 Existing diagnostics in merged PRs #149–#152

The following capabilities already exist on the PR #154 base branch. They are reviewed here but are **not source-code changes in PR #154**.

**Desktop lifecycle and crash diagnostics**
- `Main.kt` calls `DesktopCrashDiagnostics.install()` before Compose startup.
- Startup and Compose callbacks append events to `~/.local/share/sphinx/logs/desktop-lifecycle.log` on Linux/WSL. Events include `MAIN_ENTERED`, renderer bootstrap boundaries, Compose startup, runtime creation/start, window close request, runtime disposal/close, and Compose application exit.
- Each lifecycle record currently includes UTC timestamp, event, thread name, PID, and Java version. It does not include a per-run ID, parent PID, or build commit. Multiple JVMs append to the same file.
- `DesktopCrashDiagnostics` installs a default uncaught-exception handler and appends Java stack traces to `~/.local/share/sphinx/logs/desktop-crash.log` on Linux/WSL.
- `app/desktop/build.gradle.kts` configures `-XX:ErrorFile=~/.local/share/sphinx/logs/hs_err_pid%p.log` (absolute path at runtime) for JavaExec processes. This is HotSpot's separate fatal-error report, not an application stack trace written by `DesktopCrashDiagnostics`.

**Important gaps and limitations**
- There is no `Runtime.getRuntime().addShutdownHook(...)` or equivalent JVM shutdown-hook registration in the reviewed implementation.
- No signal handler or shutdown hook is currently responsible for calling `SphinxDesktopRuntime.close()` on SIGTERM/SIGINT.
- No 10-file / 5-MB crash-log rotation implementation was found.
- The lifecycle log is a shared append-only file without a run ID. It cannot reliably correlate a termination to one launch when multiple JVMs are involved.
- An uncaught-exception handler does not observe every process exit. It cannot generally intercept `System.exit`, SIGKILL, or every native fatal termination. A HotSpot `hs_err` file is created only for fatal JVM errors that HotSpot can report.
- The observed last event `RUNTIME_STARTED` therefore narrows the lifecycle phase but does not identify the later exit cause.

**Runtime shutdown behavior already present**
- `SphinxDesktopRuntime.close()` is idempotent and attempts each cleanup action independently, then aggregates failures into an `IllegalStateException` with suppressed exceptions.
- `Main.kt` calls `runtime.close()` from Compose `DisposableEffect.onDispose`. If that call throws, the following `RUNTIME_CLOSED` event is not written. There is no separate JVM hook that guarantees the cleanup path is reached.

These facts support further instrumentation, but they do not prove that the user's exit-code-1 problem is fixed.

### 1.3 Existing regression tests

The current base includes these relevant tests:

**`SphinxDesktopRuntimeLifecycleTest.kt`**
- `desktop runtime survives restart without replaying a persisted event and close is idempotent`
- `desktop runtime recovers across a cold JVM restart without redispatching a persisted event`

These verify runtime durability/restart and idempotent close. They do not test a JVM shutdown hook or reproduce the user's unexplained Gradle exit code.

**`DesktopCrashDiagnosticsTest.kt`**
- `appends uncaught failure stack traces to the local crash log` — calls the append helper directly.
- `records startup lifecycle events even when no uncaught exception occurs` — verifies a startup event can be appended.

These tests do not install the process-wide uncaught handler, test a real JVM shutdown hook, or verify signal-driven cleanup.

---

## 2. Slack Threads View DOM Reader Audit (REQ-SLACK-002)

### 2.1 Observed live DOM evidence

The passive `sphinx_threads_view` request was made against workspace `T0CJ373PAR1` (SPHINX_LAB). The response was:

- `THREADS_VIEW_NOT_OPEN_OR_UNAVAILABLE`
- `reason=THREADS_LIST_NOT_FOUND`
- `viewMarkerCount=1`, `visibleViewMarkerCount=1`
- `visibleListCount=1`, `matchingListCount=0`
- `configuredListItemCount=10`, `semanticListItemCount=10`
- `validRootIdentityCount=0`
- `rootIdentityDiagnostics.inspectedRows=10`
- page-level archive-link and channel-ID counts: 7 each.

The configured view-container selector in `SlackThreadsDomSelectors` is `[role='group'][aria-label='Threads']`. The captured allowlisted marker-subtree `data-qa` values included `ia_view_header_threads`, `threads_view`, `threads_view_column`, `threads_view_header`, `message_container`, `reply_container`, `slack_kit_list`, and `virtual-list-item`. The supplied capture does **not** establish a `data-sphinx="threads-list"` marker.

Within the marker subtree, diagnostics reported one list, nine `listitem` nodes, nine `virtual-list-item` nodes, seven archive links, and seven channel-ID nodes. Ten candidate rows were inspected for root identity; none passed validation:

| Rejection reason | Count |
|------------------|-------|
| `ARCHIVE_LINK_UNPARSEABLE` | 3 |
| `ROW_HAS_MESSAGE_CONTAINER` | 4 |
| `ROW_HAS_NO_ARCHIVE_LINK` | 1 |
| `ROW_HAS_REPLY_COMPOSER` | 2 |

**What this proves:** the Threads view marker was visible, a list-like structure was present, and the reader correctly rejected all ten inspected candidates as unverified roots.

**What this does not prove:** it does not prove that the global Threads root list itself was rendered, that Slack replaced it with a single-thread panel, or that one particular DOM selector is the root cause. The evidence is consistent with the currently visible content being an open thread, but selector drift, list virtualization/portals, or a different Slack DOM layout remain possible explanations.

The reader's fail-closed behavior is appropriate given zero valid root identities. The underlying global Threads extraction problem remains unresolved.

### 2.2 Existing reader diagnostics in merged PRs #149–#152

The merged reader changes provide:
- Structural `visibleDomShape` diagnostics scoped to the visible Threads marker, in addition to page-level counts.
- Root identity rejection reasons, including `ARCHIVE_LINK_UNPARSEABLE`, `ROW_HAS_MESSAGE_CONTAINER`, `ROW_HAS_NO_ARCHIVE_LINK`, and `ROW_HAS_REPLY_COMPOSER`.
- A fail-closed result when no candidate row has a verifiable root identity.

The reader still returns `THREADS_LIST_NOT_FOUND` when no candidate list has a valid root identity. PR #154 does not change the reader, add a new selector, or restore global Threads extraction.

**Regression coverage already in the base**
- `PlaywrightSlackThreadsViewDomReaderTest` verifies root-identity rejection diagnostics and the paired READ/UNREAD fixture behavior.
- These are offline fixture tests. They do not establish that the current live Slack DOM contains a recoverable global list.

### 2.3 Sanitized diagnostic excerpt

The live response's relevant structural fields were:

```json
{
  "error": "THREADS_VIEW_NOT_OPEN_OR_UNAVAILABLE",
  "detail": {
    "reason": "THREADS_LIST_NOT_FOUND",
    "viewMarkerCount": 1,
    "visibleViewMarkerCount": 1,
    "visibleListCount": 1,
    "matchingListCount": 0,
    "configuredListItemCount": 10,
    "semanticListItemCount": 10,
    "validRootIdentityCount": 0,
    "rootIdentityDiagnostics": {
      "inspectedRows": 10,
      "reasonCounts": {
        "ARCHIVE_LINK_UNPARSEABLE": 3,
        "ROW_HAS_MESSAGE_CONTAINER": 4,
        "ROW_HAS_NO_ARCHIVE_LINK": 1,
        "ROW_HAS_REPLY_COMPOSER": 2
      }
    },
    "visibleDomShape": {
      "markerVisibleListCount": 1,
      "markerVisibleListItemCount": 9,
      "markerVisibleVirtualListItemCount": 9
    }
  }
}
```

This excerpt demonstrates why the tool rejected the current DOM snapshot. It is not evidence that the global Threads list is available, nor that the single-open-thread hypothesis has been proven.

---

## 3. Test Infrastructure Fix (REQ-TEST-001)

### 3.1 Issue Identified

The test `PlaywrightSlackDomFixtureTest.configured data unread attribute reports unread conversation and filters unread messages` was failing due to:

1. Mock workspace HTML format changed to include `data-sphinx="conversation"` attribute
2. HTML file uses CRLF line endings (`\r\n`) while test used LF (`\n`)

### 3.2 Fix Applied

**File: `connectors/slack/src/test/kotlin/dev/mariusz/sphinx/connectors/slack/PlaywrightSlackDomFixtureTest.kt`**
- Updated string replacement patterns to match current HTML format (include `data-sphinx="conversation"`)
- Added line ending normalization: `.replace("\r\n", "\n")` before string replacement

---

## 4. Verification Evidence

### 4.1 Implementation-agent reported local verification

The delivery summary supplied for this PR reports:

- `./gradlew build` — successful;
- 204 tests passed: Slack 140, desktop 30, SQLite 11, automation 23;
- Temurin JDK 21.0.13 / Gradle 9.7.0.

This is recorded as implementation-agent-reported local evidence. This report does not include the local console/test XML output, so the exact test execution details are not independently reproduced here.

### 4.2 GitHub Actions verification for this PR

The PR Build workflow [#48616413342](https://github.com/mariuszmarzec/sphinx/actions/runs/48616413342) completed successfully.

The job log reports:

```text
BUILD SUCCESSFUL in 2m 3s
41 actionable tasks: 13 executed, 19 from cache, 9 up-to-date
```

The CI log shows `:connectors:slack:test` executing. Several other module test tasks, including `:app:desktop:test`, `:core:automation:test`, and `:infrastructure:sqlite:test`, were restored from Gradle cache. Therefore, the green workflow verifies the branch's build/check result, but should not be described as a fresh execution of all 204 tests in that job.

### 4.3 Scope of verification

- The Slack fixture test change normalizes CRLF to LF and updates the replacement patterns to match the fixture's current `data-sphinx="conversation"` attribute.
- Offline root-identity rejection tests are present in the merged base.
- Runtime restart/idempotent-close tests are present in the merged base.
- No live Desktop exit-code-1 reproduction or fix is demonstrated by this PR.
- No live global Threads list recovery is demonstrated by this PR.
- No live Slack read-state mutation, navigation, or message sending was performed.

---

## 5. Requirement Status Updates

The registry follows the approved vocabulary: `verified` requires merged implementation plus passing, relevant evidence. Because PR #154 is still open and the relevant live acceptance is incomplete, the statuses below remain conservative.

| Requirement | Previous status on main | Status on this PR | Reason |
|-------------|-------------------------|-------------------|--------|
| **REQ-OPS-001** — health and recoverable inbox | `in_progress` | **`in_progress`** | Existing health, persistence, retry, and restart tests provide useful offline evidence. The user's Desktop process exit-code-1 termination remains unexplained; this PR does not add a shutdown hook or prove signal-driven cleanup. |
| **REQ-SLACK-002** — real Slack DOM validation and global Threads | `implemented` | **`implemented`** | The reader and diagnostics are merged, but the latest passive live read returned zero valid root identities. The approved live DOM/navigation/unread/virtualized-history acceptance remains incomplete. |
| **REQ-TEST-001** — isolated verification | `in_progress` | **`in_progress`** | Offline fixture and contract tests pass/reuse passing task outputs, but the approved requirement separately calls for isolated live Slack E2E. Do not mark the full requirement verified while that gate remains pending. |

The fixture correction in this PR is a valid test-infrastructure fix. It does not complete the outstanding live acceptance criteria for REQ-SLACK-002 or REQ-TEST-001.

---

## 6. Files Changed

### 6.1 Files changed by PR #154

| File | Change | Scope |
|------|--------|-------|
| `connectors/slack/src/test/kotlin/dev/mariusz/sphinx/connectors/slack/PlaywrightSlackDomFixtureTest.kt` | Normalize fixture line endings and match the current `data-sphinx="conversation"` attribute | Actual test fix in this PR |
| `.specification/implementation-status.md` | Reconcile requirement status/evidence to the approved status vocabulary | Documentation/registry |
| `docs/reports/desktop-lifecycle-and-slack-threads-audit-2026-12-10.md` | This audit and evidence-reconciliation report | Documentation |

### 6.2 Existing implementation reviewed, not changed by PR #154

| File | Existing behavior |
|------|-------------------|
| `app/desktop/src/main/kotlin/.../Main.kt` | Installs crash diagnostics and records startup/Compose/runtime events. |
| `app/desktop/src/main/kotlin/.../DesktopCrashDiagnostics.kt` | Appends lifecycle events and uncaught Java stack traces; does not register a JVM shutdown hook or rotate logs. |
| `app/desktop/src/main/kotlin/.../SphinxDesktopRuntime.kt` | Provides idempotent start/close and attempts resource cleanup while aggregating failures. |
| `app/desktop/build.gradle.kts` | Configures HotSpot `-XX:ErrorFile` for JavaExec processes. |
| `connectors/slack/src/main/kotlin/.../SlackThreadsViewDomReader.kt` | Performs fail-closed root identity validation and exposes structural DOM/rejection diagnostics. |
| `app/desktop/src/test/kotlin/.../DesktopCrashDiagnosticsTest.kt` | Tests direct crash-report append and startup-event append helpers. |
| `app/desktop/src/test/kotlin/.../SphinxDesktopRuntimeLifecycleTest.kt` | Tests idempotent close and cold-JVM restart persistence behavior. |
| `connectors/slack/src/test/kotlin/.../PlaywrightSlackThreadsViewDomReaderTest.kt` | Tests offline root-identity rejection diagnostics and READ/UNREAD fixture behavior. |

---

## 7. Privacy Compliance

All changes adhere to Sphinx privacy requirements:

- ✅ No message contents logged or tested
- ✅ No authentication tokens in logs or tests
- ✅ No cookies or session data captured
- ✅ No user PII in diagnostics or test fixtures
- ✅ Crash diagnostics capture only stack traces and JVM metadata
- ✅ `visibleDomShape` exposes only structural DOM diagnostics (counts, rejection reasons)

---

## 8. Outstanding Items (Not in Scope)

| Item | Reason |
|------|--------|
| Real external Manul/Todo outage E2E | Requires live Manul integration; tracked separately |
| Live Slack DOM recovery | Requires an isolated Playwright BrowserContext and seeded scenarios; no successful global Threads root extraction is evidenced yet; tracked in #4/#12/#59/#60 |
| Global Threads navigation unread | Unknown — no live evidence; tracked in REQ-SLACK-002 |
| Per-message unread filtering | Unknown — no live evidence; tracked in REQ-SLACK-002 |
| Group-DM live route | Unknown — no live evidence; tracked in REQ-SLACK-002 |
| Edit/delete markers | Unknown — no live evidence; tracked in REQ-SLACK-002 |
| Complete pagination | Unknown — no live evidence; tracked in REQ-SLACK-002 |

---

## 9. Conclusion

PR #154 currently delivers one test-fixture correction and documentation/SDD evidence reconciliation. The earlier merged PRs #149–#152 provide useful diagnostic instrumentation, but this review found that the current report had overstated those capabilities.

**Confirmed**
1. Desktop reaches `RUNTIME_STARTED`; the later exit-code-1 cause remains unknown.
2. The current passive Slack Threads DOM snapshot has one visible view marker and list-like content, but zero validated root identities. The reason the global list is unavailable remains unknown.
3. The implementation agent reports 204 passing local tests. The PR Build workflow passed; several module test task outputs in CI were restored from cache.

**Not confirmed / still open**
- A JVM shutdown hook or automatic SIGTERM/SIGINT runtime cleanup.
- Crash-log rotation.
- The root cause of the Desktop process exit.
- Restoration of global Threads root extraction.
- Full live Slack DOM, navigation, unread, and virtualized-history acceptance.

The PR should be treated as an evidence-reconciliation and test-fixture change, not as the implementation that resolves either live failure. Keep the affected SDD requirements at their current conservative states until each specified acceptance gate has linked evidence.

**Prepared by:** SDD audit / evidence reconciliation  
**Approved Specification:** `c72d2d980ead342c2fb363aa97d81840a6307ea4`  
**Verification Environment (agent-reported):** Temurin JDK 21.0.13, Gradle 9.7.0, Linux (WSL2)  
**Open issues:** Desktop exit-code-1 diagnosis; live Slack global Threads extraction and remaining REQ-SLACK-002 scenarios.
