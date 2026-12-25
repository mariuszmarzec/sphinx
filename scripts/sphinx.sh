#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "$0")" && pwd -P)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd -P)"
GRADLEW="${SPHINX_GRADLEW:-$REPO_ROOT/gradlew}"

say() { printf '[sphinx] %s\n' "$1"; }
fail() { printf '[sphinx] ERROR: %s\n' "$1" >&2; exit 1; }

usage() {
  cat <<'USAGE'
Usage:
  sphinx             Start Sphinx Desktop (and MCP when enabled in config).
  sphinx run         Same as above.
  sphinx doctor      Check local prerequisites and configuration.
  sphinx update      Fast-forward this clean checkout to the latest origin/main.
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
MCP_ENABLED=false
MCP_URL="http://127.0.0.1:38700/mcp"

check_config() {
  [[ -f "$CONFIG_FILE" ]] || fail "Missing $CONFIG_FILE. Run '$REPO_ROOT/install.sh' first."
  command -v python3 >/dev/null 2>&1 || fail "python3 is required."
  local state
  state="$(python3 - "$CONFIG_FILE" <<'PY'
import json
import sys
try:
    with open(sys.argv[1], encoding="utf-8") as source:
        config = json.load(source)
except Exception as error:
    raise SystemExit(f"Invalid Sphinx config: {error}")
mcp = config.get("mcp") or {}
if not isinstance(mcp, dict):
    raise SystemExit("Invalid Sphinx config: 'mcp' must be a JSON object.")
port = int(mcp.get("port", 38700))
endpoint = str(mcp.get("endpointPath", "/mcp"))
if not (1 <= port <= 65535) or not endpoint.startswith("/"):
    raise SystemExit("Invalid Sphinx MCP port or endpointPath.")

slack_value = config.get("slack")
slack = slack_value if isinstance(slack_value, dict) else None
outbound_value = config.get("outbound")
outbound = outbound_value if isinstance(outbound_value, dict) else ({} if outbound_value is None else None)
automation_value = outbound.get("automation", {}) if isinstance(outbound, dict) else {}
automation = automation_value if isinstance(automation_value, dict) else {}

def bool_status(section, key):
    if not isinstance(section, dict):
        return "unknown"
    value = section.get(key, False)
    if value is True:
        return "true"
    if value is False or key not in section:
        return "false"
    return "unknown"

def nested_enabled(section, key):
    value = section.get(key, {}) if isinstance(section, dict) else {}
    if not isinstance(value, dict):
        return "false"
    return "true" if value.get("enabled") is True else "false"

def empty_array_status(section, key):
    if not isinstance(section, dict):
        return "unknown"
    if key not in section:
        return "true"
    value = section[key]
    if not isinstance(value, list):
        return "unknown"
    return "true" if len(value) == 0 else "false"

regex_empty = empty_array_status(outbound, "allowlistRegex")
name_allowlist_empty = empty_array_status(outbound, "slackNameAllowlist")
if "unknown" in (regex_empty, name_allowlist_empty):
    combined_allowlist_empty = "unknown"
else:
    combined_allowlist_empty = "true" if regex_empty == "true" and name_allowlist_empty == "true" else "false"

print("true" if mcp.get("enabled") is True else "false")
print(f"http://127.0.0.1:{port}{endpoint}")
print(f"slack.sendMessagesEnabled={bool_status(slack, 'sendMessagesEnabled')}")
print(f"slack.threadRepliesEnabled={bool_status(slack, 'threadRepliesEnabled')}")
print(f"outbound.automaticMessagesEnabled={nested_enabled(automation, 'automaticMessages')}")
print(f"outbound.automaticRepliesEnabled={nested_enabled(automation, 'automaticReplies')}")
print(f"outbound.emergencyDisable={'true' if automation.get('emergencyDisable') is True else 'false'}")
print(f"outbound.allowlistRegex.empty={regex_empty}")
print(f"outbound.slackNameAllowlist.empty={name_allowlist_empty}")
print(f"outbound.allowlist.empty={combined_allowlist_empty}")
PY
)" || fail "Could not read the MCP settings from $CONFIG_FILE."
  MCP_ENABLED="$(sed -n '1p' <<<"$state")"
  MCP_URL="$(sed -n '2p' <<<"$state")"
  SAFETY_STATUS="$(sed -n '3,10p' <<<"$state")"
}

check_runtime() {
  command -v java >/dev/null 2>&1 || fail "Java 21+ was not found on PATH."
  [[ -x "$GRADLEW" ]] || fail "Gradle Wrapper is missing or not executable: $GRADLEW. Restore the repo gradlew file and its executable bit."
  [[ -f "$REPO_ROOT/gradle/wrapper/gradle-wrapper.jar" && -f "$REPO_ROOT/gradle/wrapper/gradle-wrapper.properties" ]] || fail "Gradle Wrapper files are incomplete in $REPO_ROOT/gradle/wrapper."
  local version_output major
  version_output="$(java -version 2>&1 || true)"
  major="$(sed -nE 's/.*version "([0-9]+).*/\1/p' <<<"$version_output" | head -n 1)"
  [[ -n "$major" ]] || fail "Could not read the Java version. Install JDK 21+."
  (( major >= 21 )) || fail "Java $major detected. Sphinx requires JDK 21 or newer."
}


update_checkout() {
  command -v git >/dev/null 2>&1 || fail "git is required to update Sphinx."
  git -C "$REPO_ROOT" rev-parse --is-inside-work-tree >/dev/null 2>&1 || fail "This Sphinx installation is not a Git checkout."
  local current_branch
  current_branch="$(git -C "$REPO_ROOT" branch --show-current)"
  [[ "$current_branch" == "main" ]] || fail "Run 'sphinx update' from the main branch (current branch: ${current_branch:-detached HEAD})."
  if [[ -n "$(git -C "$REPO_ROOT" status --porcelain --untracked-files=normal)" ]]; then
    fail "Sphinx checkout has local changes. Commit or stash them before updating; nothing was overwritten."
  fi
  git -C "$REPO_ROOT" remote get-url origin >/dev/null 2>&1 || fail "Git remote 'origin' is not configured."
  say "Checking origin/main..."
  git -C "$REPO_ROOT" fetch --prune origin main
  if git -C "$REPO_ROOT" merge-base --is-ancestor HEAD origin/main; then
    if [[ "$(git -C "$REPO_ROOT" rev-parse HEAD)" == "$(git -C "$REPO_ROOT" rev-parse origin/main)" ]]; then
      say "Already up to date ($(git -C "$REPO_ROOT" rev-parse --short HEAD))."
      return 0
    fi
    git -C "$REPO_ROOT" merge --ff-only origin/main
    say "Updated to $(git -C "$REPO_ROOT" rev-parse --short HEAD)."
    say "Restart Sphinx to run the updated version."
    return 0
  fi
  if git -C "$REPO_ROOT" merge-base --is-ancestor origin/main HEAD; then
    fail "Local main is ahead of origin/main. Push or back up your local commits before updating."
  fi
  fail "Local main has diverged from origin/main. Resolve the Git history manually; no reset was performed."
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
  update)
    shift || true
    (($# == 0)) || fail "The update command takes no options."
    update_checkout
    ;;
  doctor)
    check_config
    check_runtime
    if [[ "$MCP_ENABLED" == true ]]; then
      say "MCP: enabled at $MCP_URL"
    else
      say "MCP: disabled"
    fi
    say "Security settings (values only; no config contents or secrets):"
    while IFS= read -r setting; do
      [[ -n "$setting" ]] && say "  $setting"
    done <<< "$SAFETY_STATUS"
    say "Config: OK"
    say "Java: $(java -version 2>&1 | head -n 1)"
    say "Gradle: $("$GRADLEW" --version | awk '$1 == "Gradle" { print $2; exit }')"
    say "Runtime checks passed."
    ;;
  run)
    shift || true
    check_config
    check_runtime
    if [[ "$MCP_ENABLED" == true ]]; then
      say "Starting Sphinx Desktop + MCP..."
      say "MCP endpoint: $MCP_URL"
    else
      say "Starting Sphinx Desktop (MCP disabled in config)..."
    fi
    cd "$REPO_ROOT"
    exec "$GRADLEW" :app:desktop:run --no-daemon --console=plain "$@"
    ;;
  *)
    usage >&2
    fail "Unknown command: $ACTION"
    ;;
esac
