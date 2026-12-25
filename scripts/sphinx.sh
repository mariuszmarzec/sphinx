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
  [[ -f "$CONFIG_FILE" ]] || fail "Missing Sphinx runtime configuration. Run the Sphinx installer first."
  command -v python3 >/dev/null 2>&1 || fail "python3 is required."
  local state
  state="$(python3 - "$CONFIG_FILE" <<'PY'
import json
import sys
try:
    with open(sys.argv[1], encoding="utf-8") as source:
        config = json.load(source)
except Exception:
    raise SystemExit("Unable to read or parse Sphinx runtime configuration.")
if not isinstance(config, dict):
    raise SystemExit("Sphinx runtime configuration must be a JSON object.")
mcp = config.get("mcp") or {}
if not isinstance(mcp, dict):
    raise SystemExit("Invalid Sphinx MCP configuration.")
port_value = mcp.get("port", 38700)
endpoint_value = mcp.get("endpointPath", "/mcp")
if type(port_value) is not int or not isinstance(endpoint_value, str):
    raise SystemExit("Invalid Sphinx MCP port or endpointPath.")
port = port_value
endpoint = endpoint_value
if not (1 <= port <= 65535) or not endpoint.startswith("/"):
    raise SystemExit("Invalid Sphinx MCP port or endpointPath.")

slack_value = config.get("slack")
slack = slack_value if isinstance(slack_value, dict) else None
selectors_value = slack.get("selectors") if isinstance(slack, dict) else None
selectors = selectors_value if isinstance(selectors_value, dict) else None

outbound_value = config.get("outbound")
outbound = outbound_value if isinstance(outbound_value, dict) else ({} if outbound_value is None else None)
automation_value = outbound.get("automation", {}) if isinstance(outbound, dict) else None
automation = automation_value if isinstance(automation_value, dict) else None

def bool_status(section, key, default=False):
    if not isinstance(section, dict):
        return "unknown"
    if key not in section:
        return "true" if default is True else "false"
    value = section[key]
    if value is True:
        return "true"
    if value is False:
        return "false"
    return "unknown"

def nested_enabled(section, key):
    if not isinstance(section, dict):
        return "unknown"
    if key not in section:
        return "false"
    value = section[key]
    if not isinstance(value, dict):
        return "unknown"
    return bool_status(value, "enabled")

def string_status(section, key):
    if not isinstance(section, dict):
        return "unknown"
    if key not in section or section[key] is None:
        return "false"
    value = section[key]
    if not isinstance(value, str):
        return "unknown"
    normalized = value.strip()
    if not normalized:
        return "unknown"
    if "__SET_AFTER_INSPECTING_REAL_SLACK_DOM__" in normalized:
        return "unknown"
    return "true"

def complete_fields_status(section, keys):
    states = [string_status(section, key) for key in keys]
    if "unknown" in states:
        return "unknown"
    return "true" if all(state == "true" for state in states) else "false"

def optional_string_status(section, key):
    if not isinstance(section, dict):
        return "unknown"
    if key not in section or section[key] is None:
        return "true"
    return string_status(section, key)

def combined_status(*states):
    if "false" in states:
        return "false"
    if "unknown" in states:
        return "unknown"
    return "true"

def reaction_selectors_status(section):
    if not isinstance(section, dict):
        return "unknown"
    if "reactions" not in section or section["reactions"] is None:
        return "false"
    reactions = section["reactions"]
    if not isinstance(reactions, dict):
        return "unknown"

    base = complete_fields_status(reactions, [
        "containerSelector",
        "reactionButtonSelector",
        "reactionEmojiAttribute",
        "addReactionButtonSelector",
        "pickerRootSelector",
        "pickerEmojiSelector",
        "pickerEmojiAttribute",
    ])
    base = combined_status(
        base,
        optional_string_status(reactions, "reactionEmojiElementSelector"),
    )
    legacy_state = string_status(reactions, "operatorReactedIndicatorSelector")
    explicit_state_keys = [
        "operatorReactedAttribute",
        "operatorReactedValue",
        "operatorNotReactedValue",
    ]
    explicit_state = complete_fields_status(reactions, explicit_state_keys)
    has_any_explicit_state_field = any(
        isinstance(reactions.get(key), str) and bool(reactions.get(key).strip())
        for key in explicit_state_keys
    )
    explicit_values_are_distinct = (
        reactions.get("operatorReactedValue") != reactions.get("operatorNotReactedValue")
    )
    if legacy_state == "true" and explicit_state == "false" and not has_any_explicit_state_field:
        operator_state = "true"
    elif legacy_state == "false" and explicit_state == "true" and explicit_values_are_distinct:
        operator_state = "true"
    elif "unknown" in (legacy_state, explicit_state):
        operator_state = "unknown"
    else:
        operator_state = "false"

    ownership_mode = reactions.get("pickerOwnershipMode", "EXPLICIT_TARGET_ATTRIBUTES")
    if not isinstance(ownership_mode, str):
        ownership = "unknown"
    elif ownership_mode == "EXPLICIT_TARGET_ATTRIBUTES":
        ownership = complete_fields_status(reactions, [
            "pickerMessageIdAttribute",
            "pickerConversationIdAttribute",
        ])
    elif ownership_mode == "CAUSAL_SINGLETON":
        owner_fields = [
            string_status(reactions, "pickerMessageIdAttribute"),
            string_status(reactions, "pickerConversationIdAttribute"),
        ]
        if "unknown" in owner_fields:
            ownership = "unknown"
        else:
            ownership = "true" if all(state == "false" for state in owner_fields) else "false"
    else:
        ownership = "unknown"

    return combined_status(base, operator_state, ownership)

read_state_configured = complete_fields_status(selectors, [
    "conversationReadStateAttribute",
    "conversationReadValue",
    "conversationUnreadValue",
])
if read_state_configured == "true":
    read_state_configured = (
        "true"
        if selectors.get("conversationReadValue") != selectors.get("conversationUnreadValue")
        else "false"
    )
message_conversation_id_configured = string_status(selectors, "messageConversationIdAttribute")
reaction_selectors_configured = reaction_selectors_status(selectors)
reaction_capability_configured = combined_status(
    read_state_configured,
    message_conversation_id_configured,
    reaction_selectors_configured,
)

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
combined_allowlist_empty = combined_status(regex_empty, name_allowlist_empty)

print("true" if mcp.get("enabled") is True else "false")
print(f"http://127.0.0.1:{port}{endpoint}")
print(f"slack.sendMessagesEnabled={bool_status(slack, 'sendMessagesEnabled')}")
print(f"slack.threadRepliesEnabled={bool_status(slack, 'threadRepliesEnabled')}")
print(f"slack.includeGroupDirectMessages={bool_status(slack, 'includeGroupDirectMessages', default=True)}")
print(f"slack.conversationReadStateConfigured={read_state_configured}")
print(f"slack.messageConversationIdConfigured={message_conversation_id_configured}")
print(f"slack.reactionsDomSelectorsConfigured={reaction_selectors_configured}")
print(f"slack.emojiReactionsCapabilityConfigured={reaction_capability_configured}")
print(f"outbound.automaticMessagesEnabled={nested_enabled(automation, 'automaticMessages')}")
print(f"outbound.automaticRepliesEnabled={nested_enabled(automation, 'automaticReplies')}")
print(f"outbound.emergencyDisable={bool_status(automation, 'emergencyDisable')}")
print(f"outbound.allowlistRegex.empty={regex_empty}")
print(f"outbound.slackNameAllowlist.empty={name_allowlist_empty}")
print(f"outbound.allowlist.empty={combined_allowlist_empty}")
PY
)" || fail "Unable to read or validate the Sphinx runtime configuration."
  MCP_ENABLED="$(sed -n '1p' <<<"$state")"
  MCP_URL="$(sed -n '2p' <<<"$state")"
  SAFETY_STATUS="$(sed -n '3,15p' <<<"$state")"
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
