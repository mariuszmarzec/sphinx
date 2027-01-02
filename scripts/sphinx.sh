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
  sphinx             Start Sphinx Desktop + MCP with the Playwright Slack backend.
  sphinx run         Same as above.
  sphinx api         Start the same MCP interface with the Kotlin Slack API backend.
  sphinx api login   Connect a Slack user account through OAuth + PKCE.
  sphinx api accounts  List connected Slack API accounts (never prints tokens).
  sphinx api logout <workspace:user>  Revoke and remove one Slack account.
  sphinx doctor      Check local prerequisites and configuration.
  sphinx update      Fast-forward this clean checkout to the latest origin/main.
  sphinx install     Re-run the installer from this checkout.
  sphinx --help      Show this help.

The MCP HTTP host is part of the Sphinx process; both backends expose the same Slack MCP tools.
The default launch uses Playwright. "sphinx api" selects the Kotlin Web API backend and
does not start the Playwright browser.
USAGE
}

OS_NAME="$(uname -s 2>/dev/null || printf unknown)"
case "$OS_NAME" in
  MINGW*|MSYS*|CYGWIN*)
    [[ -n "${LOCALAPPDATA:-}" ]] || fail "LOCALAPPDATA is not set. Use Windows Git Bash."
    command -v cygpath >/dev/null 2>&1 || fail "cygpath is required in Windows Git Bash."
    DEFAULT_SPHINX_DIR="$(cygpath -u "$LOCALAPPDATA")/Sphinx"
    CONFIG_DIR="$(cygpath -u "${SPHINX_CONFIG_DIR:-$DEFAULT_SPHINX_DIR}")"
    DATA_DIR="$(cygpath -u "${SPHINX_DATA_DIR:-$CONFIG_DIR}")"
    CONFIG_DIR="$(mkdir -p "$CONFIG_DIR" && cd -- "$CONFIG_DIR" && pwd -P)"
    DATA_DIR="$(mkdir -p "$DATA_DIR" && cd -- "$DATA_DIR" && pwd -P)"
    export SPHINX_CONFIG_DIR="$(cygpath -w "$CONFIG_DIR")"
    export SPHINX_DATA_DIR="$(cygpath -w "$DATA_DIR")"
    ;;
  *)
    CONFIG_DIR="${SPHINX_CONFIG_DIR:-$HOME/.config/sphinx}"
    DATA_DIR="${SPHINX_DATA_DIR:-$HOME/.local/share/sphinx}"
    mkdir -p "$CONFIG_DIR" "$DATA_DIR"
    CONFIG_DIR="$(cd -- "$CONFIG_DIR" && pwd -P)"
    DATA_DIR="$(cd -- "$DATA_DIR" && pwd -P)"
    export SPHINX_CONFIG_DIR="$CONFIG_DIR"
    export SPHINX_DATA_DIR="$DATA_DIR"
    ;;
esac

APP_CONFIG="$CONFIG_DIR/sphinx.json"
WORKSPACE_CONFIG="$CONFIG_DIR/workspace.json"
MCP_ENABLED=false
MCP_URL="http://127.0.0.1:38700/mcp"

check_config() {
  [[ -f "$APP_CONFIG" ]] || fail "Missing app configuration: $APP_CONFIG. Run the Sphinx installer first."
  [[ -f "$WORKSPACE_CONFIG" ]] || fail "Missing workspace configuration: $WORKSPACE_CONFIG. Run the Sphinx installer first."
  [[ -f "$REPO_ROOT/connectors/slack/src/main/resources/slack/slack-implementation.json" ]] || fail "Repository-owned Slack implementation resource is missing."
  [[ -f "$REPO_ROOT/connectors/slack/src/main/resources/slack/mock-implementation.json" ]] || fail "Repository-owned mock implementation resource is missing."
  command -v python3 >/dev/null 2>&1 || fail "python3 is required."
  local state
  state="$(python3 - "$APP_CONFIG" "$WORKSPACE_CONFIG" <<'PY'
import json, sys
def load(path):
    try:
        with open(path, encoding="utf-8") as source:
            return json.load(source)
    except Exception as error:
        raise SystemExit(f"Unable to read or parse {path}: {error}")
app = load(sys.argv[1])
workspace_root = load(sys.argv[2])
if not isinstance(app, dict):
    raise SystemExit("sphinx.json must be a JSON object")
if "slack" in app:
    raise SystemExit("Legacy Slack implementation settings remain in sphinx.json; run the installer/migrator.")
if not isinstance(workspace_root, dict) or workspace_root.get("schemaVersion") != 1:
    raise SystemExit("workspace.json must be a schemaVersion 1 object")
workspace = workspace_root.get("workspace")
intake = workspace_root.get("intake", {})
security = workspace_root.get("security")
if not isinstance(workspace, dict) or not isinstance(security, dict):
    raise SystemExit("workspace.json must contain workspace and security objects")
for key in ("provider", "name", "url", "currentUserId"):
    if not isinstance(workspace.get(key), str) or not workspace[key].strip():
        raise SystemExit(f"workspace.{key} must be a non-empty string")
if workspace["provider"] == "slack":
    if not isinstance(workspace.get("id"), str) or not __import__("re").fullmatch(r"T[A-Z0-9]{6,30}", workspace["id"]):
        raise SystemExit("workspace.id must be a Slack workspace/team ID such as T0123456789")
elif workspace["provider"] != "mock":
    raise SystemExit("workspace.provider must be slack or mock")
if not isinstance(intake, dict):
    raise SystemExit("workspace intake settings must be an object")
for key in ("includeDirectMessages", "includeGroupDirectMessages", "includeHereMentions"):
    if key in intake and type(intake[key]) is not bool:
        raise SystemExit(f"intake.{key} must be a boolean")
regex = security.get("outboundAllowlistRegex", [])
names = security.get("slackNameAllowlist", [])
if not isinstance(regex, list) or not all(isinstance(item, str) for item in regex):
    raise SystemExit("security.outboundAllowlistRegex must be an array of strings")
if not isinstance(names, list) or not all(isinstance(item, dict) for item in names):
    raise SystemExit("security.slackNameAllowlist must be an array of objects")
mcp = app.get("mcp", {})
if not isinstance(mcp, dict):
    raise SystemExit("sphinx.json mcp must be an object")
port = mcp.get("port", 38700)
endpoint = mcp.get("endpointPath", "/mcp")
if type(port) is not int or not (1 <= port <= 65535) or not isinstance(endpoint, str) or not endpoint.startswith("/"):
    raise SystemExit("Invalid Sphinx MCP port or endpointPath")
outbound = app.get("outbound", {})
if not isinstance(outbound, dict):
    raise SystemExit("sphinx.json outbound must be an object")
automation = outbound.get("automation", {})
if not isinstance(automation, dict):
    raise SystemExit("sphinx.json outbound.automation must be an object")
def boolean(section, key, default=False):
    value = section.get(key, default) if isinstance(section, dict) else default
    if type(value) is not bool:
        return "unknown"
    return "true" if value else "false"
def enabled(section, key):
    value = section.get(key, {}) if isinstance(section, dict) else {}
    if not isinstance(value, dict):
        return "unknown"
    return boolean(value, "enabled", False)
print("true" if mcp.get("enabled") is True else "false")
print(f"http://127.0.0.1:{port}{endpoint}")
print(f"workspace.provider={workspace['provider']}")
print(f"workspace.identityConfigured={'true' if all(str(workspace.get(k, '')).strip() for k in ('name','url','currentUserId')) else 'false'}")
print(f"security.outboundAllowlistRegex.empty={'true' if not regex else 'false'}")
print(f"security.slackNameAllowlist.empty={'true' if not names else 'false'}")
print(f"outbound.automaticMessagesEnabled={enabled(automation, 'automaticMessages')}")
print(f"outbound.automaticRepliesEnabled={enabled(automation, 'automaticReplies')}")
print(f"outbound.emergencyDisable={boolean(automation, 'emergencyDisable', False)}")
PY
)" || fail "Unable to validate the Sphinx app/workspace configuration."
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
      say "MCP: enabled"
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
  api)
    shift || true
    subcommand="${1:-run}"
    case "$subcommand" in
      login|accounts)
        shift
        (($# == 0)) || fail "Usage: sphinx api $subcommand"
        [[ -f "$APP_CONFIG" ]] || fail "Missing app configuration: $APP_CONFIG. Run the Sphinx installer first."
        check_runtime
        say "Running Slack OAuth $subcommand (user token, PKCE; no client secret)..."
        cd "$REPO_ROOT"
        exec "$GRADLEW" :app:desktop:run --no-daemon --console=plain --args="api $subcommand"
        ;;
      logout)
        shift
        (($# == 1)) || fail "Usage: sphinx api logout <workspace-id:user-id> (see 'sphinx api accounts')."
        [[ "$1" =~ ^T[A-Z0-9]{6,30}:U[A-Z0-9]{6,30}$ ]] || fail "Account key must have the form WORKSPACE_ID:USER_ID."
        [[ -f "$APP_CONFIG" ]] || fail "Missing app configuration: $APP_CONFIG. Run the Sphinx installer first."
        check_runtime
        say "Revoking and removing Slack account $1..."
        cd "$REPO_ROOT"
        exec "$GRADLEW" :app:desktop:run --no-daemon --console=plain --args="api logout $1"
        ;;
      run)
        shift || true
        (($# == 0)) || fail "The api command takes no options."
        check_config
        check_runtime
        say "Starting Sphinx with the Kotlin Slack API backend + shared MCP..."
        cd "$REPO_ROOT"
        exec "$GRADLEW" :app:desktop:run --no-daemon --console=plain --args=api
        ;;
      *)
        fail "Unknown API command: $subcommand. Use login, accounts, logout, or run."
        ;;
    esac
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
