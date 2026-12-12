#!/usr/bin/env bash
set -Eeuo pipefail

DIST_DIR="${1:?usage: scripts/test-desktop-distribution.sh <distribution-dir>}"
DIST_DIR="$(cd -- "$DIST_DIR" && pwd -P)"
LAUNCHER="$DIST_DIR/bin/desktop"
SMOKE_ROOT="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/sphinx-packaged-smoke"
APP_PID=""
XVFB_PID=""
finish() {
  local rc=$?
  if [[ -n "$APP_PID" ]] && kill -0 "$APP_PID" 2>/dev/null; then
    kill -KILL "$APP_PID" 2>/dev/null || true
    wait "$APP_PID" 2>/dev/null || true
  fi
  if [[ -n "$XVFB_PID" ]] && kill -0 "$XVFB_PID" 2>/dev/null; then
    kill "$XVFB_PID" 2>/dev/null || true
    wait "$XVFB_PID" 2>/dev/null || true
  fi
  if [[ "$rc" -eq 0 ]]; then rm -rf "$SMOKE_ROOT"; else echo "Smoke diagnostics retained: $SMOKE_ROOT" >&2; fi
  exit "$rc"
}
trap finish EXIT INT TERM
[[ -x "$LAUNCHER" ]] || { echo "Missing native launcher: $LAUNCHER" >&2; exit 1; }
rm -rf "$SMOKE_ROOT"
mkdir -p "$SMOKE_ROOT/home/.config/sphinx" "$SMOKE_ROOT/home/.local/share/sphinx"
cat > "$SMOKE_ROOT/home/.config/sphinx/sphinx.json" <<'JSON'
{ "mcp": { "enabled": false } }
JSON
command -v Xvfb >/dev/null 2>&1 || { echo "Xvfb is required" >&2; exit 1; }
DISPLAY_NUMBER=97
while [[ -e "/tmp/.X11-unix/X$DISPLAY_NUMBER" ]]; do DISPLAY_NUMBER=$((DISPLAY_NUMBER + 1)); done
Xvfb ":$DISPLAY_NUMBER" -screen 0 1280x800x24 -nolisten tcp >"$SMOKE_ROOT/xvfb.log" 2>&1 &
XVFB_PID=$!
export DISPLAY=":$DISPLAY_NUMBER"
for _ in $(seq 1 100); do
  [[ -e "/tmp/.X11-unix/X$DISPLAY_NUMBER" ]] && break
  kill -0 "$XVFB_PID" 2>/dev/null || { cat "$SMOKE_ROOT/xvfb.log" >&2; exit 1; }
  sleep 0.1
done
[[ -e "/tmp/.X11-unix/X$DISPLAY_NUMBER" ]] || { cat "$SMOKE_ROOT/xvfb.log" >&2; exit 1; }
HOME="$SMOKE_ROOT/home" XDG_CONFIG_HOME="$SMOKE_ROOT/home/.config" XDG_DATA_HOME="$SMOKE_ROOT/home/.local/share" SPHINX_BUILD_COMMIT="${GITHUB_SHA:-unknown}" JAVA_TOOL_OPTIONS="-Duser.home=$SMOKE_ROOT/home -Dskiko.render.api=SOFTWARE" "$LAUNCHER" >"$SMOKE_ROOT/desktop.log" 2>&1 &
APP_PID=$!
printf '%s\n' "$APP_PID" > "$SMOKE_ROOT/launcher.pid"
LOG_DIR="$SMOKE_ROOT/home/.local/share/sphinx/logs"
LIFECYCLE_LOG="$LOG_DIR/desktop-lifecycle.log"
INBOX_DB="$SMOKE_ROOT/home/.local/share/sphinx/inbox.db"
ready=false
for _ in $(seq 1 300); do
  if [[ -f "$LIFECYCLE_LOG" ]] && grep -q 'event=RUNTIME_STARTED' "$LIFECYCLE_LOG"; then ready=true; break; fi
  if ! kill -0 "$APP_PID" 2>/dev/null; then echo "Launcher exited before RUNTIME_STARTED" >&2; cat "$SMOKE_ROOT/desktop.log" >&2; [[ -f "$LIFECYCLE_LOG" ]] && cat "$LIFECYCLE_LOG" >&2 || true; exit 1; fi
  sleep 0.2
done
[[ "$ready" == true ]] || { echo "RUNTIME_STARTED timeout" >&2; cat "$SMOKE_ROOT/desktop.log" >&2; [[ -f "$LIFECYCLE_LOG" ]] && cat "$LIFECYCLE_LOG" >&2 || true; exit 1; }
[[ -f "$INBOX_DB" ]] || { echo "Isolated SQLite Inbox database was not created" >&2; exit 1; }
kill -TERM "$APP_PID"
set +e
wait "$APP_PID"
EXIT_CODE=$?
set -e
APP_PID=""
[[ "$EXIT_CODE" -eq 143 || "$EXIT_CODE" -eq 0 ]] || { echo "Unexpected launcher exit code: $EXIT_CODE" >&2; cat "$SMOKE_ROOT/desktop.log" >&2; cat "$LIFECYCLE_LOG" >&2; exit 1; }
grep -q 'event=SHUTDOWN_START' "$LIFECYCLE_LOG"
grep -q 'event=SHUTDOWN_COMPLETE' "$LIFECYCLE_LOG"
! grep -q 'event=UNCAUGHT_EXCEPTION' "$LIFECYCLE_LOG"
echo "PACKAGED_DESKTOP_SMOKE=PASS"
echo "PACKAGED_PID=$(cat "$SMOKE_ROOT/launcher.pid")"
echo "PACKAGED_EXIT_CODE=$EXIT_CODE"
echo "RUNTIME_STARTED=PASS"
echo "SQLITE_INBOX_DB=PASS"
echo "SHUTDOWN_START=PASS"
echo "SHUTDOWN_COMPLETE=PASS"