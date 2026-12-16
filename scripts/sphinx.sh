#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "$0")" && pwd -P)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd -P)"

say() { printf '[sphinx] %s\n' "$1"; }
fail() { printf '[sphinx] ERROR: %s\n' "$1" >&2; exit 1; }

usage() {
  cat <<'USAGE'
Usage:
  sphinx             Start Sphinx Desktop and its local MCP host.
  sphinx run         Same as above.
  sphinx doctor      Check local prerequisites and configuration.
  sphinx install     Re-run the installer from this checkout.
  sphinx --help      Show this help.

The MCP HTTP host is part of the Desktop process; it is not a separate command.
USAGE
}

OS_NAME="$(uname -s 2>/dev/null || printf unknown)"
case "$OS_NAME" in
  MINGW*|MSYS*|CYGWIN*)
    [[ -n "${LOCALAPPDATA:-}" ]] || fail "LOCALAPPDATA is not set. Use Windows Git Bash."
    command -v cygpath >/dev/null 2>&1 || fail "cygpath is required in Windows Git Bash."
    CONFIG_DIR="$(cygpath -u "$LOCALAPPDATA")/Sphinx"
    ;;
  *)
    CONFIG_DIR="$HOME/.config/sphinx"
    ;;
esac

CONFIG_FILE="$CONFIG_DIR/sphinx.json"
TOKEN_FILE="$CONFIG_DIR/mcp-token"

check_config() {
  [[ -f "$CONFIG_FILE" ]] || fail "Missing $CONFIG_FILE. Run '$REPO_ROOT/install.sh' first."
  command -v python3 >/dev/null 2>&1 || fail "python3 is required."
  python3 - "$CONFIG_FILE" <<'PY'
import json
import sys
try:
    with open(sys.argv[1], encoding="utf-8") as source:
        config = json.load(source)
except Exception as error:
    raise SystemExit(f"Invalid Sphinx config: {error}")
if config.get("mcp", {}).get("enabled") is not True:
    raise SystemExit("MCP is disabled. Run './install.sh' in the Sphinx checkout to enable Desktop + MCP together.")
PY
}

check_runtime() {
  command -v java >/dev/null 2>&1 || fail "Java 21+ was not found on PATH."
  command -v gradle >/dev/null 2>&1 || fail "Gradle 9.7+ was not found on PATH."
  local version_output major
  version_output="$(java -version 2>&1 || true)"
  major="$(sed -nE 's/.*version "([0-9]+).*/\1/p' <<<"$version_output" | head -n 1)"
  [[ -n "$major" ]] || fail "Could not read the Java version. Install JDK 21+."
  (( major >= 21 )) || fail "Java $major detected. Sphinx requires JDK 21 or newer."
}

load_mcp_token() {
  if [[ -z "${SPHINX_MCP_AUTH_TOKEN:-}" && -s "$TOKEN_FILE" ]]; then
    IFS= read -r SPHINX_MCP_AUTH_TOKEN < "$TOKEN_FILE" || true
    export SPHINX_MCP_AUTH_TOKEN
  fi
  [[ -n "${SPHINX_MCP_AUTH_TOKEN:-}" ]] || fail "MCP token is missing. Run '$REPO_ROOT/install.sh'."
  if ! LC_ALL=C awk 'BEGIN { valid = 0 } { valid = (NR == 1 && length($0) >= 32 && $0 !~ /[^ -~]/) } END { exit !(NR == 1 && valid) }' <<<"$SPHINX_MCP_AUTH_TOKEN"; then
    fail "SPHINX_MCP_AUTH_TOKEN must contain at least 32 printable ASCII characters."
  fi
}

ACTION="${1:-run}"
case "$ACTION" in
  -h|--help|help)
    usage
    exit 0
    ;;
  install)
    shift || true
    exec bash "$REPO_ROOT/install.sh" "$@"
    ;;
  doctor)
    check_config
    [[ -s "$TOKEN_FILE" ]] || fail "Missing persistent MCP token: $TOKEN_FILE"
    check_runtime
    say "Config: OK"
    say "MCP: enabled on http://127.0.0.1:38700/mcp"
    say "Token: present (value hidden)"
    say "Java: $(java -version 2>&1 | head -n 1)"
    say "Gradle: $(gradle --version | sed -n 's/^Gradle \([0-9.]*\)$/\1/p' | head -n 1)"
    say "Runtime checks passed."
    ;;
  run)
    shift || true
    check_config
    check_runtime
    load_mcp_token
    say "Starting Sphinx Desktop + MCP..."
    say "MCP endpoint: http://127.0.0.1:38700/mcp"
    cd "$REPO_ROOT"
    exec gradle :app:desktop:run --no-daemon --console=plain "$@"
    ;;
  *)
    usage >&2
    fail "Unknown command: $ACTION"
    ;;
esac
