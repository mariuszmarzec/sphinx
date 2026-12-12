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
{
  "mcp": {
    "enabled": true,
    "port": 38761,
    "endpointPath": "/mcp",
    "maxSessions": 8,
    "providers": ["slack"]
  }
}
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
MCP_TOKEN="$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')"
HOME="$SMOKE_ROOT/home" XDG_CONFIG_HOME="$SMOKE_ROOT/home/.config" XDG_DATA_HOME="$SMOKE_ROOT/home/.local/share" SPHINX_BUILD_COMMIT="${GITHUB_SHA:-unknown}" SPHINX_MCP_AUTH_TOKEN="$MCP_TOKEN" JAVA_TOOL_OPTIONS="-Duser.home=$SMOKE_ROOT/home -Dskiko.render.api=SOFTWARE" "$LAUNCHER" >"$SMOKE_ROOT/desktop.log" 2>&1 &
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
RUN_STATE_FILE="$LOG_DIR/desktop-run-state.properties"
[[ -s "$RUN_STATE_FILE" ]] || { echo "Desktop run-state marker was not created" >&2; exit 1; }
grep -q '^status=RUNNING

MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
# Verify the scheduled heartbeat advances while the first packaged process is alive.
for _ in $(seq 1 220); do
  CURRENT_HEARTBEAT="$(awk -F= '$1 == "heartbeatAt" {print $2; exit}' "$RUN_STATE_FILE")"
  [[ -n "$CURRENT_HEARTBEAT" ]] || { echo "Run-state heartbeat disappeared" >&2; exit 1; }
  [[ "$CURRENT_HEARTBEAT" != "$INITIAL_HEARTBEAT" ]] && break
  kill -0 "$APP_PID" 2>/dev/null || { echo "Packaged process exited before heartbeat advanced" >&2; cat "$SMOKE_ROOT/desktop.log" >&2; exit 1; }
  sleep 0.2
done
[[ "$CURRENT_HEARTBEAT" != "$INITIAL_HEARTBEAT" ]] || { echo "Scheduled run-state heartbeat did not advance while process was alive" >&2; exit 1; }

kill -TERM "$APP_PID"
set +e
wait "$APP_PID"
EXIT_CODE=$?
set -e
FIRST_PID="$(cat "$SMOKE_ROOT/launcher.pid")"
APP_PID=""
[[ "$EXIT_CODE" -eq 143 || "$EXIT_CODE" -eq 0 ]] || { echo "Unexpected launcher exit code: $EXIT_CODE" >&2; cat "$SMOKE_ROOT/desktop.log" >&2; cat "$LIFECYCLE_LOG" >&2; exit 1; }
grep -q 'event=SHUTDOWN_START' "$LIFECYCLE_LOG"
grep -q 'event=SHUTDOWN_COMPLETE' "$LIFECYCLE_LOG"
! grep -q 'event=UNCAUGHT_EXCEPTION' "$LIFECYCLE_LOG"
grep -q '^status=CLEAN_SHUTDOWN "$RUN_STATE_FILE" || { echo "New process did not persist RUNNING state" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
FIRST_RUN_ID="$(awk -F= '$1 == "runId" {print $2; exit}' "$RUN_STATE_FILE")"
INITIAL_HEARTBEAT="$(awk -F= '$1 == "heartbeatAt" {print $2; exit}' "$RUN_STATE_FILE")"
[[ -n "$FIRST_RUN_ID" && -n "$INITIAL_HEARTBEAT" ]] || { echo "Run ID or initial heartbeat is missing" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
grep -q '^processId=[1-9][0-9]*

MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS" "$RUN_STATE_FILE" || { echo "Run-state process ID is missing" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }


MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS" "$RUN_STATE_FILE" || { echo "First process did not persist CLEAN_SHUTDOWN" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
grep -q '^lastEvent=SHUTDOWN_COMPLETE "$RUN_STATE_FILE" || { echo "New process did not persist RUNNING state" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
FIRST_RUN_ID="$(awk -F= '$1 == "runId" {print $2; exit}' "$RUN_STATE_FILE")"
INITIAL_HEARTBEAT="$(awk -F= '$1 == "heartbeatAt" {print $2; exit}' "$RUN_STATE_FILE")"
[[ -n "$FIRST_RUN_ID" && -n "$INITIAL_HEARTBEAT" ]] || { echo "Run ID or initial heartbeat is missing" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
grep -q '^processId=[1-9][0-9]*

MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS" "$RUN_STATE_FILE" || { echo "Run-state process ID is missing" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }


MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS" "$RUN_STATE_FILE" || { echo "First process clean marker is missing the shutdown-complete event" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
FIRST_CLEAN_HEARTBEAT="$(awk -F= '$1 == "heartbeatAt" {print $2; exit}' "$RUN_STATE_FILE")"
[[ -n "$FIRST_CLEAN_HEARTBEAT" ]] || { echo "Clean-shutdown heartbeat was not persisted" >&2; exit 1; }

# Seed only this isolated test log above the production rotation threshold. The next
# packaged launch must rotate the oversized lifecycle file while recording prior-run state.
printf 'rotation-smoke-fill\n' > "$LIFECYCLE_LOG"
dd if=/dev/zero bs=1M count=6 2>/dev/null >> "$LIFECYCLE_LOG"
SECOND_TOKEN="$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')"
HOME="$SMOKE_ROOT/home" XDG_CONFIG_HOME="$SMOKE_ROOT/home/.config" XDG_DATA_HOME="$SMOKE_ROOT/home/.local/share" SPHINX_BUILD_COMMIT="${GITHUB_SHA:-unknown}" SPHINX_MCP_AUTH_TOKEN="$SECOND_TOKEN" JAVA_TOOL_OPTIONS="-Duser.home=$SMOKE_ROOT/home -Dskiko.render.api=SOFTWARE" "$LAUNCHER" >"$SMOKE_ROOT/desktop-restart.log" 2>&1 &
APP_PID=$!
SECOND_PID="$APP_PID"
restart_ready=false
for _ in $(seq 1 300); do
  if [[ -f "$LIFECYCLE_LOG" ]] && grep -q 'event=PREVIOUS_RUN_CLEAN_SHUTDOWN' "$LIFECYCLE_LOG" && grep -q 'event=RUNTIME_STARTED' "$LIFECYCLE_LOG"; then
    restart_ready=true
    break
  fi
  if ! kill -0 "$APP_PID" 2>/dev/null; then
    echo "Packaged launcher exited during restart recovery" >&2
    cat "$SMOKE_ROOT/desktop-restart.log" >&2
    cat "$LIFECYCLE_LOG" >&2 || true
    exit 1
  fi
  sleep 0.2
done
[[ "$restart_ready" == true ]] || { echo "Second launch did not record previous clean run and runtime readiness" >&2; cat "$SMOKE_ROOT/desktop-restart.log" >&2; cat "$LIFECYCLE_LOG" >&2 || true; exit 1; }
[[ -f "$LIFECYCLE_LOG.1" ]] || { echo "Oversized lifecycle log was not rotated" >&2; ls -la "$LOG_DIR" >&2; exit 1; }
grep -a -q 'rotation-smoke-fill' "$LIFECYCLE_LOG.1" || { echo "Rotated lifecycle log did not retain the pre-rotation marker" >&2; exit 1; }
SECOND_RUN_ID="$(awk -F= '$1 == "runId" {print $2; exit}' "$RUN_STATE_FILE")"
SECOND_HEARTBEAT="$(awk -F= '$1 == "heartbeatAt" {print $2; exit}' "$RUN_STATE_FILE")"
[[ -n "$SECOND_RUN_ID" && "$SECOND_RUN_ID" != "$FIRST_RUN_ID" ]] || { echo "Restart did not create a distinct run ID" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
[[ -n "$SECOND_HEARTBEAT" ]] || { echo "Restart did not persist a heartbeat" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
grep -q '^status=RUNNING "$RUN_STATE_FILE" || { echo "New process did not persist RUNNING state" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
FIRST_RUN_ID="$(awk -F= '$1 == "runId" {print $2; exit}' "$RUN_STATE_FILE")"
INITIAL_HEARTBEAT="$(awk -F= '$1 == "heartbeatAt" {print $2; exit}' "$RUN_STATE_FILE")"
[[ -n "$FIRST_RUN_ID" && -n "$INITIAL_HEARTBEAT" ]] || { echo "Run ID or initial heartbeat is missing" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
grep -q '^processId=[1-9][0-9]*

MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS" "$RUN_STATE_FILE" || { echo "Run-state process ID is missing" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }


MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS" "$RUN_STATE_FILE" || { echo "Restart did not persist RUNNING state" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
! grep -q "$SECOND_TOKEN" "$SMOKE_ROOT/desktop-restart.log" "$LIFECYCLE_LOG" "$LIFECYCLE_LOG.1" || { echo "Restart MCP token leaked into diagnostics" >&2; exit 1; }

kill -TERM "$APP_PID"
set +e
wait "$APP_PID"
SECOND_EXIT_CODE=$?
set -e
APP_PID=""
[[ "$SECOND_EXIT_CODE" -eq 143 || "$SECOND_EXIT_CODE" -eq 0 ]] || { echo "Unexpected restart launcher exit code: $SECOND_EXIT_CODE" >&2; cat "$SMOKE_ROOT/desktop-restart.log" >&2; cat "$LIFECYCLE_LOG" >&2; exit 1; }
grep -q 'event=SHUTDOWN_START' "$LIFECYCLE_LOG"
grep -q 'event=SHUTDOWN_COMPLETE' "$LIFECYCLE_LOG"
grep -q '^status=CLEAN_SHUTDOWN "$RUN_STATE_FILE" || { echo "New process did not persist RUNNING state" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
FIRST_RUN_ID="$(awk -F= '$1 == "runId" {print $2; exit}' "$RUN_STATE_FILE")"
INITIAL_HEARTBEAT="$(awk -F= '$1 == "heartbeatAt" {print $2; exit}' "$RUN_STATE_FILE")"
[[ -n "$FIRST_RUN_ID" && -n "$INITIAL_HEARTBEAT" ]] || { echo "Run ID or initial heartbeat is missing" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
grep -q '^processId=[1-9][0-9]*

MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS" "$RUN_STATE_FILE" || { echo "Run-state process ID is missing" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }


MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS" "$RUN_STATE_FILE" || { echo "Restart process did not persist CLEAN_SHUTDOWN" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
grep -q '^lastEvent=SHUTDOWN_COMPLETE "$RUN_STATE_FILE" || { echo "New process did not persist RUNNING state" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
FIRST_RUN_ID="$(awk -F= '$1 == "runId" {print $2; exit}' "$RUN_STATE_FILE")"
INITIAL_HEARTBEAT="$(awk -F= '$1 == "heartbeatAt" {print $2; exit}' "$RUN_STATE_FILE")"
[[ -n "$FIRST_RUN_ID" && -n "$INITIAL_HEARTBEAT" ]] || { echo "Run ID or initial heartbeat is missing" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
grep -q '^processId=[1-9][0-9]*

MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS" "$RUN_STATE_FILE" || { echo "Run-state process ID is missing" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }


MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS" "$RUN_STATE_FILE" || { echo "Restart process clean marker is incomplete" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }

echo "PACKAGED_DESKTOP_SMOKE=PASS"
echo "PACKAGED_PID=$FIRST_PID"
echo "PACKAGED_EXIT_CODE=$EXIT_CODE"
echo "RUNTIME_STARTED=PASS"
echo "SQLITE_INBOX_DB=PASS"
echo "SHUTDOWN_START=PASS"
echo "SHUTDOWN_COMPLETE=PASS"
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS"
echo "RUN_STATE_RUNNING=PASS"
echo "RUN_STATE_PERIODIC_HEARTBEAT=PASS"
echo "RUN_STATE_CLEAN_SHUTDOWN=PASS"
echo "PREVIOUS_RUN_MARKER=PASS"
echo "NEW_RUN_ID=PASS"
echo "LIFECYCLE_LOG_ROTATION=PASS"
echo "RESTART_SHUTDOWN=PASS"
echo "RESTART_PID=$SECOND_PID"
echo "RESTART_EXIT_CODE=$SECOND_EXIT_CODE" "$RUN_STATE_FILE" || { echo "New process did not persist RUNNING state" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
FIRST_RUN_ID="$(awk -F= '$1 == "runId" {print $2; exit}' "$RUN_STATE_FILE")"
INITIAL_HEARTBEAT="$(awk -F= '$1 == "heartbeatAt" {print $2; exit}' "$RUN_STATE_FILE")"
[[ -n "$FIRST_RUN_ID" && -n "$INITIAL_HEARTBEAT" ]] || { echo "Run ID or initial heartbeat is missing" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }
grep -q '^processId=[1-9][0-9]*

MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS" "$RUN_STATE_FILE" || { echo "Run-state process ID is missing" >&2; cat "$RUN_STATE_FILE" >&2; exit 1; }


MCP_URL="http://127.0.0.1:38761/mcp"
MCP_AUTH_CONFIG="$SMOKE_ROOT/curl-auth.conf"
printf 'header = "Authorization: Bearer %s"\\n' "$MCP_TOKEN" > "$MCP_AUTH_CONFIG"
chmod 600 "$MCP_AUTH_CONFIG"
UNAUTH_STATUS=""
AUTH_STATUS=""
for _ in $(seq 1 100); do
  UNAUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-unauth.json" -w '%{http_code}' \
    -X POST "$MCP_URL" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-03-26' \
    --data '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}' || true)"
  if [[ "$UNAUTH_STATUS" == "401" ]]; then break; fi
  sleep 0.1
done
[[ "$UNAUTH_STATUS" == "401" ]] || { echo "MCP request without bearer token was not rejected with 401 (HTTP $UNAUTH_STATUS)" >&2; exit 1; }

AUTH_STATUS="$(curl -sS -o "$SMOKE_ROOT/mcp-initialize.txt" -D "$SMOKE_ROOT/mcp-headers.txt" -w '%{http_code}' \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  --data '{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"sphinx-ci-smoke","version":"1.0"}}}')"
[[ "$AUTH_STATUS" == "200" ]] || { echo "Authenticated MCP initialize failed (HTTP $AUTH_STATUS)" >&2; cat "$SMOKE_ROOT/mcp-initialize.txt" >&2; exit 1; }
MCP_SESSION_ID="$(tr -d '\r' < "$SMOKE_ROOT/mcp-headers.txt" | awk 'tolower($1) == "mcp-session-id:" {print $2; exit}')"
[[ -n "$MCP_SESSION_ID" ]] || { echo "MCP initialize did not return a session id" >&2; exit 1; }

curl -sS -o "$SMOKE_ROOT/mcp-initialized.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","method":"notifications/initialized"}'

curl -sS -o "$SMOKE_ROOT/mcp-tools-list.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}'
grep -q 'sphinx_providers_health' "$SMOKE_ROOT/mcp-tools-list.txt" || { echo "MCP tools/list omitted sphinx_providers_health" >&2; cat "$SMOKE_ROOT/mcp-tools-list.txt" >&2; exit 1; }
if grep -q '"name":"sphinx_recent_messages"' "$SMOKE_ROOT/mcp-tools-list.txt"; then
  echo "Slack provider tools were exposed despite degraded initialization" >&2
  exit 1
fi

curl -sS -o "$SMOKE_ROOT/mcp-health.txt" \
  --config "$MCP_AUTH_CONFIG" \
  -X POST "$MCP_URL" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2025-03-26' \
  -H "Mcp-Session-Id: $MCP_SESSION_ID" \
  --data '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sphinx_providers_health","arguments":{}}}'
grep -q 'slack' "$SMOKE_ROOT/mcp-health.txt" || { echo "Provider health omitted the Slack provider" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }
grep -q 'FAILED' "$SMOKE_ROOT/mcp-health.txt" || { echo "Slack provider was not reported FAILED in the isolated degraded runtime" >&2; cat "$SMOKE_ROOT/mcp-health.txt" >&2; exit 1; }

! grep -q "$MCP_TOKEN" "$SMOKE_ROOT/desktop.log" "$LIFECYCLE_LOG" "$SMOKE_ROOT/mcp-health.txt" || { echo "MCP token leaked into smoke diagnostics" >&2; exit 1; }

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
echo "MCP_UNAUTHENTICATED_401=PASS"
echo "MCP_AUTHENTICATED_INITIALIZE=PASS"
echo "MCP_TOOLS_LIST_HEALTH=PASS"
echo "MCP_PROVIDER_FAILED_CLOSED=PASS"
echo "MCP_TOKEN_REDACTION=PASS"