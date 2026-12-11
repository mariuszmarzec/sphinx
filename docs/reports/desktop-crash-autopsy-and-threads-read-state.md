# Desktop crash autopsy and Slack Threads read-state correction

**Status:** implementation prepared on `fix/threads-read-state-and-crash-autopsy`; local verification is pending CI/Manul.
**Related issue:** #165
**Base:** `a1bcd36dc7f57a8312e1ac952289e55441115397`

## Slack global Threads read state

The reader now follows the operator-confirmed Slack semantics:

- Entries above the global `Unread` divider are `READ`.
- Entries at or below the divider are `UNREAD` (the divider starts the unread section).
- With no divider, confirmed thread groups are `READ` only when the rendered list does not advertise omitted rows and any supplied virtual-list positions are contiguous from the beginning.
- Groups without a matching root/composer boundary remain `UNKNOWN`.
- When Slack exposes `aria-setsize`, `data-total-count`, or `data-item-count` larger than the rendered row count, or non-contiguous `aria-posinset` values, absence of the divider is not treated as proof of READ.

The reader remains passive. It does not click, scroll, navigate, open threads or mutate Slack state.

The completeness check is intentionally conservative where Slack exposes list metadata. If Slack virtualizes a list without exposing any total/position metadata, the DOM cannot prove absolute completeness; Manul must inspect the current sanitized live DOM evidence and decide whether an additional completeness signal is available. Do not remove the UNKNOWN fallback without such evidence.

## Crash diagnostics files

The desktop writes diagnostics beneath the existing Sphinx app-data directory:

| Platform | Directory |
|---|---|
| Windows | `%LOCALAPPDATA%\\Sphinx\\logs` |
| Linux / WSL | `~/.local/share/sphinx/logs` |
| macOS | `~/.local/share/sphinx/logs` |

Files:

- `desktop-lifecycle.log` — ordered startup, runtime, background-failure and shutdown events; bounded rotation at approximately 5 MiB per file, up to 10 rotated files plus the active file.
- `desktop-crash.log` — uncaught JVM/EDT and explicitly reported background/shutdown failures, including the exception cause and suppressed-exception stack trace; same bounded rotation policy.
- `desktop-run-state.properties` — atomically replaced, fsynced previous-run marker containing run ID, PID, version/build, process start, heartbeat, and last lifecycle event. Heartbeat is refreshed every 30 seconds.
- `hs_err_pid<process>.log` — HotSpot fatal error report, when HotSpot can generate one.
- `heap-dumps/java_pid<process>.hprof` — heap dump on JVM OutOfMemoryError. The Gradle launcher removes dumps older than the two most recent ones before starting a new process; a new OOM can therefore leave up to three files (two prior plus the new dump).

For Gradle `JavaExec` (including `run`), HotSpot `ErrorFile`, `HeapDumpOnOutOfMemoryError`, and `HeapDumpPath` use the current machine's Sphinx log directory.

For Compose Multiplatform packaged launchers (`runDistributable` and installed native distributions), do not embed an absolute home path from the build machine into the launcher. The launcher sets `-XX:ErrorFile=hs_err_pid%p.log` (relative to its working directory) and `-XX:+HeapDumpOnOutOfMemoryError`. HotSpot falls back to the OS temporary directory when the working directory is not writable. On the next Sphinx launch, the app looks for the exact previous PID's `hs_err_pid<previousPid>.log` in the working directory and OS temp directory, then copies it into the Sphinx logs folder as `PREVIOUS_JVM_FATAL_LOG_RECOVERED`. Heap dumps are different: `HeapDumpPath` is a manageable HotSpot option, so Sphinx configures it at runtime through `HotSpotDiagnosticMXBean` after resolving the actual user's app-data directory. It prunes older heap dumps at startup, retaining the two newest prior dumps before a potential new OOM dump.

This means an `hs_err_pid` file may temporarily live outside the Sphinx logs folder until the next successful app launch recovers it. A native crash may also prevent that next launch, in which case check the working directory and OS temp folder manually.

## What happens on the next launch

At process start the app reads the previous marker before recording its own RUNNING state. It records one of:

- `PREVIOUS_RUN_CLEAN_SHUTDOWN`
- `PREVIOUS_RUN_STILL_ACTIVE` (the old PID still exists; do not call this a crash)
- `PREVIOUS_RUN_DID_NOT_SHUT_DOWN_CLEANLY`
- `NO_PREVIOUS_RUN_MARKER`

The lifecycle record includes the old PID, last event and event/heartbeat timestamps. The marker is replaced with the new run atomically so a crash during marker writing does not leave a half-written properties file.

A clean shutdown is recorded only after the runtime shutdown hook finishes successfully. If runtime cleanup fails, the failure and stack trace are recorded and the state remains unclean.

## Collecting a diagnostic bundle

For Windows, copy the contents of:

`%LOCALAPPDATA%\\Sphinx\\logs`

For Linux, WSL and macOS, copy:

`~/.local/share/sphinx/logs`

Linux / WSL example:

```bash
logs="$HOME/.local/share/sphinx/logs"
zip -r "$HOME/sphinx-crash-logs-$(date -u +%Y%m%dT%H%M%SZ).zip" "$logs"
```

PowerShell example:

```powershell
$logs = Join-Path $env:LOCALAPPDATA "Sphinx\\logs"
$bundle = Join-Path $env:USERPROFILE ("Desktop\\sphinx-crash-logs-" + (Get-Date -Format "yyyyMMdd-HHmmss") + ".zip")
Compress-Archive -Path (Join-Path $logs "*") -DestinationPath $bundle -Force
```

The existing `--export-diagnostics` support bundle is intended for privacy-filtered Slack diagnostics and does not yet include these raw desktop crash logs. Do not attach the browser profile, SQLite database, configuration file, cookies or credentials.

The exception writer redacts common credential forms (authorization/cookie/token/password/secret fields and URL user-info/query secrets) before persistence. It is not a formal guarantee that arbitrary third-party exception messages can never contain sensitive data; inspect the bundle before sharing it externally.

## Failure coverage and limits

| Failure mode | Evidence collected | Limitation |
|---|---|---|
| Uncaught JVM / EDT exception | Default uncaught handler, full stack trace, lifecycle event, previous-run marker | A handler cannot protect against failure inside the logging backend itself; stderr fallback remains. |
| Unhandled coroutine child failure | `CoroutineExceptionHandler` for the desktop runtime scope plus crash/lifecycle records | Exceptions deliberately caught and swallowed by a component still require that component to report them. |
| Runtime/MCP startup failure | Explicit component/operation marker and stack trace for the main startup/MCP paths | A failure before `Main.main` is entered is outside application-level logging. |
| JVM OutOfMemoryError | HotSpot heap dump flag, if the JVM can allocate/write the dump; prior-run marker | The heap dump can be large and may fail if disk space is exhausted. |
| HotSpot fatal/native JVM crash | `hs_err_pid*.log`, if HotSpot is able to produce it | Not every native crash or external termination creates an hs_err file. |
| `Runtime.halt`, SIGKILL or force-kill | Last fsynced lifecycle event and RUNNING marker; next launch classifies the previous run as unclean | No shutdown hook or final exception stack can be captured after a hard kill. |
| Power loss / kernel crash | Last state/log data that reached stable storage | No software can guarantee the last operation or buffered bytes survive sudden power/storage failure. |

The run-state marker and lifecycle records are fsynced on write; this improves recovery odds but does not make storage hardware infallible. A heartbeat gives an approximate last-alive time, not an exact crash time.

## Verification still required

The branch adds deterministic tests for list semantics, run-state recovery, uncaught child-JVM failure and abrupt child-JVM termination. The implementation is not marked verified until CI/Manul confirms:

- Slack connector tests and desktop tests/build pass on the exact branch HEAD.
- The controlled child JVM preserves the crash stack after process exit.
- The child JVM terminated with `Runtime.halt` leaves a RUNNING marker which the next launch classifies as unclean.
- The packaged launcher includes the HotSpot flags (not merely Gradle's local JavaExec task).
- No test opens/navigates Slack or changes message read state.
