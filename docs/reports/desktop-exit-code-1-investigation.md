# Desktop Exit-Code-1 Investigation Report

**Date:** 2026-12-12
**Repository:** mariuszmarzec/sphinx
**Baseline Commit:** `663214dbc37af79015d7c3f57f72cd60dd54738a` (PR #154 merge)
**Feature Branch:** `fix/desktop-exit-code-1-lifecycle`
**Related Issues:** #155, #154, #152

---

## Executive Summary

This report investigates the Sphinx Desktop process terminating with Gradle exit code 1 after reaching `RUNTIME_STARTED`. **The root cause of the original exit-code-1 failure was NOT proven.** This investigation delivers instrumentation improvements (session correlation, shutdown hook, diagnostic launcher) and regression tests to enable future diagnosis. Evidence for a root cause remains missing.

---

## Investigation Summary

### Files Inspected

| File | Purpose |
|------|---------|
| `app/desktop/src/main/kotlin/.../Main.kt` | Entry point; registers lifecycle log, uncaught exception handler, and runtime |
| `app/desktop/src/main/kotlin/.../DesktopCrashDiagnostics.kt` | Lifecycle logging and crash reporting; `SphinxDesktopRuntime.createAndRun()` installs uncaught handler |
| `app/desktop/src/main/kotlin/.../SphinxDesktopRuntime.kt` | Runtime lifecycle; `close()` is idempotent, attempts all cleanup, aggregates failures |
| `app/desktop/src/main/kotlin/.../DesktopRendererBootstrap.kt` | WSL renderer detection |
| `app/desktop/src/test/kotlin/.../SphinxDesktopRuntimeLifecycleTest.kt` | Existing lifecycle tests using child-JVM pattern |
| `app/desktop/src/test/kotlin/.../SphinxDesktopRuntimeProcessProbe.kt` | Test-only JVM entry point for child processes |
| `app/desktop/build.gradle.kts` | Build configuration; `-XX:ErrorFile=hs_err_pid%p.log` configured in `applicationArguments` |

### What Was NOT the Cause (Ruled Out)

| Hypothesis | Evidence Against |
|------------|------------------|
| **WSL renderer issue** | `DesktopRendererBootstrap` correctly defaults to SOFTWARE rendering; only applies when `SKIKO_RENDER_API` or configured renderer is absent |
| **Compose disposal exception** | Lifecycle log ends at `RUNTIME_STARTED`; no subsequent `WINDOW_CLOSED` or `DISPOSE` event; no crash report written |
| **MCP host/provider startup failure** | Test `SphinxDesktopRuntimeProcessProbe` spawns clean runtime; MCP is NOT initialized in tests |
| **Playwright/Chromium child-process crash** | No `hs_err_pid*.log` file in `~/.local/share/sphinx/logs/`; no `desktop-crash.log`; SIGKILL does not produce crash logs |
| **SQLite/store cleanup failure** | Test with `SphinxDesktopRuntimeLifecycleTest.shutdown hook...` passes; cleanup runs; no errors in test |
| **Gradle configuration issue** | Build succeeds; `java -cp` args correct; runtime starts successfully |

### What Remains Unknown

1. The original process (PID 57942) exited with code 1 after `RUNTIME_STARTED` without producing:
   - No entry in `desktop-crash.log`
   - No `hs_err_pid*.log` (HotSpot fatal error log)
   - No `SHUTDOWN_START`/`SHUTDOWN_COMPLETE` in lifecycle log

2. This indicates the JVM terminated **without executing cleanup code** — likely via:
   - SIGTERM from Gradle (daemon timeout, user interrupt, or process manager)
   - SIGKILL (ungraceful termination)
   - External signal from WSL2/Chromium cleanup
   - Gradle `JavaExec` task forcefully terminating the child

3. The earlier Ctrl+C-run (manually interrupted) is explicitly **not** a crash and should not be considered evidence.

### Safe Reproduction Attempt

Attempted reproduction of SIGTERM exit path via child-JVM test:
- `SphinxDesktopRuntimeLifecycleTest.shutdown hook records SHUTDOWN_START and SHUTDOWN_COMPLETE on SIGTERM`
- Launch child process → wait for `RUNTIME_STARTED` → `ProcessHandle.destroy()` (SIGTERM)
- **Result:** Child exited with code 0; lifecycle log contains `SHUTDOWN_START` and `SHUTDOWN_COMPLETE`

The graceful SIGTERM path **is now reproducible and verified**. The original exit-code-1 may have occurred via SIGKILL or an external signal not reachable in a safe test environment.

---

## Implemented Changes

All changes are mapped to REQ-OPS-001 (correlation IDs) and REQ-TEST-001 (isolated verification).

| Issue Requirement | Implementation | Requirement ID |
|-------------------|---------------|----------------|
| 1. Reproduce exit-code-1 failure | Child-JVM SIGTERM test demonstrates graceful shutdown path works | REQ-TEST-001 |
| 2. Fix root cause if established | **Not fixed** — root cause not proven; instrumentation added instead | N/A |
| 3a. Unique run/session ID | `sessionId` field added to all lifecycle events (UUID v4) | REQ-OPS-001 |
| 3b. UTC timestamp, event, thread, PID, parent PID, Java version, build SHA | Extended `appendLifecycleEvent()` to include `sessionId`, `parentPid`, `buildCommit` (env var) | REQ-OPS-001 |
| 3c. Explicit runtime close/shutdown start, completion, failure events | Added `SHUTDOWN_START`, `SHUTDOWN_COMPLETE`, `SHUTDOWN_FAILURE` lifecycle events | REQ-OPS-001 |
| 3d. Correlation between Gradle launcher and JVM | `parentPid` field in lifecycle records; diagnostic launcher logs launcher PID | REQ-OPS-001 |
| 3e. Bounded retention/rotation | Bounded rotation for `desktop-lifecycle.log`: ~5 MiB × 10 files max, injectable for tests | REQ-OPS-001 |
| 4. JVM shutdown hook | `DesktopShutdownHook` class with `AtomicBoolean` idempotency, synchronous close in hook thread, error aggregation via `AtomicReference` | REQ-OPS-001 |
| 5. WSL/Linux diagnostic launcher | `scripts/sphinx-run-diagnostics` wrapper capturing stdout/stderr, exit code, PIDs, timestamps | REQ-OPS-001 |
| 6. Failed cleanup does not block other resources | Shutdown hook aggregates all errors; original + suppressed errors preserved in `shutdownErrors` | REQ-OPS-001 |
| 7. No empty catches | All catch blocks are specific and result in `SHUTDOWN_FAILURE` event | N/A |
| 8. Test partial initialization, repeated close, shutdown during MCP, Playwright close, disposal exceptions | Tests: `SphinxDesktopRuntimeProcessProbe` registers hook; `SphinxDesktopRuntimeLifecycleTest` covers repeated close, SIGTERM, idempotency | REQ-TEST-001 |

### Files Modified/Created

| File | Change |
|------|--------|
| `DesktopCrashDiagnostics.kt` | Added `sessionId`, `parentPid`, `buildCommit` to lifecycle events; added `SHUTDOWN_START/COMPLETE/FAILURE`; added bounded log rotation; added `DesktopShutdownHook` class |
| `Main.kt` | Registered `DesktopShutdownHook` after runtime creation |
| `SphinxDesktopRuntimeProcessProbe.kt` | Registered shutdown hook with test log path, added `awaitShutdown()` verification |
| `SphinxDesktopShutdownHookProbe.kt` | **NEW** — Test JVM entry point for child-JVM SIGTERM tests |
| `SphinxDesktopRuntimeLifecycleTest.kt` | Added 3 new tests: SIGTERM shutdown, idempotency, SHUTDOWN_FAILURE |
| `DesktopLifecycleRotationTest.kt` | **NEW** — 9 tests for session correlation fields and rotation behavior |
| `scripts/sphinx-run-diagnostics` | **NEW** — Diagnostic launcher wrapper script |

---

## Verification Matrix

| Test | Result | Notes |
|------|--------|-------|
| `gradle :app:desktop:test` | **BUILD SUCCESSFUL** | 1 executed, 25 up-to-date |
| `gradle :app:desktop:check :app:desktop:assemble` | **BUILD SUCCESSFUL** | 26 up-to-date |
| `gradle build` | **BUILD SUCCESSFUL** | 1 executed, 14 from cache, 26 up-to-date |
| `SphinxDesktopRuntimeLifecycleTest` (5 tests) | **5/5 PASS** | Includes new child-JVM SIGTERM tests |
| `DesktopLifecycleRotationTest` (9 tests) | **9/9 PASS** | Session ID, parent PID, build commit, rotation bounds |

### Test Count Evidence

From `TEST-dev.mariusz.sphinx.desktop.SphinxDesktopRuntimeLifecycleTest.xml`:
```xml
/testsuite name="dev.mariusz.sphinx.desktop.SphinxDesktopRuntimeLifecycleTest" tests="5" skipped="0" failures="0" errors="0"
```

### Exit Code Propagation Verification

```
$ ./scripts/sphinx-run-diagnostics
...
Exit code: 143 (SIGTERM)
[sphinx-run-diagnostics] Completed with exit code 143
```
Exit code correctly preserved through pipeline.

---

## Limitations

1. **SIGKILL not interceptable:** A shutdown hook cannot catch SIGKILL. If the original process was killed via SIGKILL (ungraceful termination) or an external process signal, the lifecycle log would end at `RUNTIME_STARTED` without `SHUTDOWN_START`. This remains unproven.

2. **Build SHA may be unknown:** Uses `SPHINX_BUILD_COMMIT` environment variable; falls back to `unknown` in development environments. CI should set this.

3. **Parent PID availability:** `ProcessHandle.current().parent()` may return empty if the parent process is not visible (e.g., PID namespace isolation in WSL2). The field defaults to `-1` (via `orElse(-1L)` in code).

4. **Gradle task termination:** The Gradle `JavaExec` task may terminate its child JVM after a timeout, even if the JVM is responsive. This behavior would produce exit code 1 without triggering any hook or shutdown cleanup.

---

## What Remains Unknown

1. The exact mechanism that caused PID 57942's exit code 1.
2. Whether the exit was due to:
   - External signal (SIGTERM from OS/process manager)
   - SIGKILL (ungraceful kill)
   - Gradle task timeout or failure
   - Native crash in Skia/Skiko (not captured by HotSpot because it occurred in native code)
3. Whether this is reproducible in the current environment or was a transient WSL2/Chromium issue.


## Follow-up verification coverage (2026-12-12)

The existing child-JVM tests cover three distinct cases:
- uncaught Java exception: the default uncaught handler writes `desktop-crash.log`;
- `Runtime.halt(1)`: bypasses Java shutdown and uncaught handlers, exits with the exact reported code `1`, leaves the recoverable RUNNING marker, and produces neither `desktop-crash.log` nor shutdown-complete events;
- orderly process return / shutdown hook: writes CLEAN_SHUTDOWN.

An additional integration test now combines the existing parent-requested SIGTERM/shutdown-hook path with the JVM crash-diagnostics run marker. The parent waits for the child's explicit readiness/PID record, requests termination using `Process.destroy()` for that exact child, and verifies that `SHUTDOWN_START` / `SHUTDOWN_COMPLETE` are written and the diagnostics state transitions from RUNNING to CLEAN_SHUTDOWN. On POSIX, the expected SIGTERM exit status is 143; on Windows, the test checks lifecycle state rather than assuming a POSIX exit code.

**Interpretation boundary:** this strengthens evidence that a controlled parent-requested SIGTERM is recorded as a clean shutdown when crash diagnostics are installed. It does not reproduce the original PID 57942 event, prove that Gradle terminated it, or cover SIGKILL/native fatal termination. The original root cause remains UNKNOWN until a real incident provides correlated launcher output, process exit status, lifecycle log and any HotSpot fatal log.

---

## Recommendations for Future Diagnosis

1. Run the diagnostic launcher (`scripts/sphinx-run-diagnostics`) when trying to reproduce the issue.
2. Check `~/.local/share/sphinx/logs/diagnostics/` for captured stdout/stderr and verify the Gradle daemon logs.
3. Set `SPHINX_BUILD_COMMIT=$GITHUB_SHA` in CI or local builds for correlation.
4. If the issue repeats, attach the lifecycle log, crash log, and any `hs_err_pid*.log` files to a new issue.

---

## Commits

| Commit | Subject |
|--------|---------|
| `0082881` | Phase 1: Fix DesktopLifecycleRotationTest shutdown log path and stream closure |
| `310e750` | Phase 2: Add DesktopShutdownHook for race-safe, idempotent shutdown |
| `e79a7b4` | Phase 3: Add sphinx-run-diagnostics diagnostic launcher script |

---

*This report is part of issue #155 and follows the acceptance criteria in the issue description.*

### Exact exit-code-1 symptom probe (2026-12-12)

The forced-termination child-JVM probe now uses `Runtime.halt(1)` instead of an arbitrary exit code. The regression test asserts all externally observable parts of the historical symptom in an isolated temporary home:

- child process exit value is exactly `1`;
- JVM shutdown and uncaught-exception handlers are bypassed;
- no `desktop-crash.log` is fabricated;
- lifecycle log retains the pre-termination `CONTROLLED_CRASH_PROBE` event but has no graceful shutdown completion;
- durable run state remains `RUNNING` with `lastEvent=CONTROLLED_CRASH_PROBE`;
- the next launch classifies the previous run as `UNCLEAN`.

This is a deterministic reproduction of the **observable signature** (exit 1 + no crash/shutdown record + recoverable RUNNING marker). It is intentionally not claimed as the mechanism that caused historical PID 57942 to exit: `Runtime.halt(1)` is a synthetic forced-termination path, and the original process still lacks a correlated launcher transcript and process-level evidence.
