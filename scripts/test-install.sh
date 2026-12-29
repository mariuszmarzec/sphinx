#!/usr/bin/env bash
set -Eeuo pipefail

REPO_ROOT="$(cd -- "$(dirname -- "$0")/.." && pwd -P)"
INSTALLER="$REPO_ROOT/install.sh"
TEST_ROOT="$(mktemp -d)"
trap 'rm -rf "$TEST_ROOT"' EXIT

fail() {
  printf '[sphinx-install-test] FAIL: %s\n' "$1" >&2
  exit 1
}

MIGRATION_HOME="$TEST_ROOT/migration-home"
mkdir -p "$MIGRATION_HOME/.local/share/sphinx"
printf '{"legacy":true}\n' > "$MIGRATION_HOME/.local/share/sphinx/sphinx.json"
HOME="$MIGRATION_HOME" SHELL=/bin/bash "$INSTALLER" --skip-browser >/dev/null
[[ -f "$MIGRATION_HOME/.config/sphinx/sphinx.json" ]] || fail "Legacy config was not migrated."
grep -Fq '"legacy": true' "$MIGRATION_HOME/.config/sphinx/sphinx.json" || fail "Migrated config content changed."
[[ ! -e "$MIGRATION_HOME/.local/share/sphinx/sphinx.json" ]] || fail "Legacy config was not moved."
grep -Fq '"enabled": true' "$MIGRATION_HOME/.config/sphinx/sphinx.json" || fail "MCP was not enabled on install."

FRESH_HOME="$TEST_ROOT/fresh-home"
mkdir -p "$FRESH_HOME"
HOME="$FRESH_HOME" SHELL=/usr/bin/zsh "$INSTALLER" --skip-browser --mock >/dev/null
cmp "$REPO_ROOT/config/sphinx.mock.json" "$FRESH_HOME/.config/sphinx/sphinx.json" >/dev/null && fail "Installer did not merge MCP defaults into the mock config."
grep -Fq '"enabled": true' "$FRESH_HOME/.config/sphinx/sphinx.json" || fail "MCP was not enabled in the fresh config."
grep -Fq '"port": 38700' "$FRESH_HOME/.config/sphinx/sphinx.json" || fail "MCP port default is missing."
[[ -d "$FRESH_HOME/.local/share/sphinx" ]] || fail "Runtime data directory was not created."
[[ -f "$FRESH_HOME/.zshrc" ]] || fail "Zsh startup file was not configured."
[[ "$(grep -Fc '# >>> Sphinx CLI PATH >>>' "$FRESH_HOME/.zshrc")" == "1" ]] || fail "Sphinx CLI PATH block was not added exactly once."
[[ -f "$FRESH_HOME/.local/bin/sphinx" ]] || fail "Global sphinx command was not installed."
grep -Fq '# Installed by Sphinx install.sh' "$FRESH_HOME/.local/bin/sphinx" || fail "Installed command marker is missing."
printf '{"custom":true,"mcp":{"enabled":false}}\n' > "$FRESH_HOME/.config/sphinx/sphinx.json"
HOME="$FRESH_HOME" SHELL=/usr/bin/zsh "$INSTALLER" --skip-browser --mock >/dev/null
grep -Fq '"custom": true' "$FRESH_HOME/.config/sphinx/sphinx.json" || fail "Existing config values were overwritten on rerun."
grep -Fq '"enabled": true' "$FRESH_HOME/.config/sphinx/sphinx.json" || fail "Existing config MCP setting was not enabled on rerun."
[[ "$(grep -Fc '# >>> Sphinx CLI PATH >>>' "$FRESH_HOME/.zshrc")" == "1" ]] || fail "Sphinx CLI PATH block was duplicated."

NO_MCP_HOME="$TEST_ROOT/no-mcp-home"
mkdir -p "$NO_MCP_HOME"
HOME="$NO_MCP_HOME" SHELL=/bin/bash "$INSTALLER" --skip-browser --no-mcp >/dev/null
grep -Fq '"enabled": false' "$NO_MCP_HOME/.config/sphinx/sphinx.json" || fail "--no-mcp did not leave MCP disabled."

CONFLICT_HOME="$TEST_ROOT/conflict-home"
mkdir -p "$CONFLICT_HOME/.config/sphinx" "$CONFLICT_HOME/.local/share/sphinx"
printf '{"new":true}\n' > "$CONFLICT_HOME/.config/sphinx/sphinx.json"
printf '{"old":true}\n' > "$CONFLICT_HOME/.local/share/sphinx/sphinx.json"
HOME="$CONFLICT_HOME" SHELL=/bin/bash "$INSTALLER" --skip-browser >/dev/null
grep -Fq '"new": true' "$CONFLICT_HOME/.config/sphinx/sphinx.json" || fail "Existing new config was overwritten."
grep -Fq '"old":true' "$CONFLICT_HOME/.local/share/sphinx/sphinx.json" || fail "Legacy config was removed when both versions existed."

OTHER_SHELL_HOME="$TEST_ROOT/other-shell-home"
mkdir -p "$OTHER_SHELL_HOME"
OTHER_SHELL_OUTPUT="$(HOME="$OTHER_SHELL_HOME" SHELL=/bin/fish "$INSTALLER" --skip-browser)"
grep -Fq 'Add this to your shell startup file' <<< "$OTHER_SHELL_OUTPUT" || fail "Non-Bash/Zsh shell setup hint is missing."

BROWSER_HOME="$TEST_ROOT/browser-home"
FAKE_BIN="$TEST_ROOT/fake-bin"
mkdir -p "$BROWSER_HOME" "$FAKE_BIN"
cat > "$FAKE_BIN/gradle" <<'NO_GLOBAL_GRADLE'
#!/usr/bin/env bash
printf '[sphinx-install-test] ERROR: unexpected global gradle invocation\n' >&2
exit 97
NO_GLOBAL_GRADLE
cat > "$FAKE_BIN/gradlew" <<'FAKE_GRADLEW'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$SPHINX_GRADLE_LOG"
if [[ "${1:-}" == "--version" ]]; then
  printf 'Gradle 9.7.0\n'
  exit 0
fi
FAKE_GRADLEW
chmod +x "$FAKE_BIN/gradle" "$FAKE_BIN/gradlew"
BROWSER_LOG="$TEST_ROOT/gradle-wrapper.log"
HOME="$BROWSER_HOME" SHELL=/bin/bash PATH="$FAKE_BIN:$PATH" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$BROWSER_LOG" "$INSTALLER" >/dev/null
grep -Fq ':connectors:slack:installSlackBrowser' "$BROWSER_LOG" || fail "Default install did not install Playwright Chromium through the wrapper."
[[ -f "$BROWSER_HOME/.local/bin/sphinx" ]] || fail "Default install did not register the global command."

# Exercise the installed command without opening a desktop window.
RUN_LOG="$TEST_ROOT/launcher-gradle.log"
cat > "$FAKE_BIN/java" <<'FAKE_JAVA'
#!/usr/bin/env bash
echo 'openjdk version "21.0.1" 2023-10-17' >&2
FAKE_JAVA
chmod +x "$FAKE_BIN/java"
PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$RUN_LOG" "$BROWSER_HOME/.local/bin/sphinx"
grep -Fq ':app:desktop:run' "$RUN_LOG" || fail "The sphinx command did not start Desktop through the Gradle Wrapper."
grep -Fq -- '--no-daemon' "$RUN_LOG" || fail "The sphinx command did not use --no-daemon."

# Group DM intake defaults to true in SlackBrowserConfigLoader when omitted.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_GROUP_DM_DEFAULT'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
config["slack"].pop("includeGroupDirectMessages", None)
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_GROUP_DM_DEFAULT

DOCTOR_LOG="$TEST_ROOT/doctor-gradle-wrapper.log"
DOCTOR_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor)"
grep -Fq -- '--version' "$DOCTOR_LOG" || fail "sphinx doctor did not inspect the Gradle Wrapper."
grep -Fq 'Gradle: 9.7.0' <<<"$DOCTOR_OUTPUT" || fail "sphinx doctor did not report the wrapper Gradle version."
printf '%s\n' "$DOCTOR_OUTPUT" > "$TEST_ROOT/doctor-default.out"
grep -Fq 'slack.sendMessagesEnabled=false' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report the disabled default send flag."
grep -Fq 'slack.threadRepliesEnabled=false' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report the disabled default thread-reply flag."
grep -Fq 'slack.includeGroupDirectMessages=true' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report the effective default Group DM intake setting."
grep -Fq 'slack.conversationReadStateConfigured=false' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report the missing READ/UNREAD tuple."
grep -Fq 'slack.messageConversationIdConfigured=true' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report message conversation-ID binding."
grep -Fq 'slack.reactionsDomSelectorsConfigured=true' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report the captured reaction selector profile."
grep -Fq 'slack.emojiReactionsCapabilityConfigured=false' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report the disabled reaction capability."
grep -Fq 'outbound.automaticMessagesEnabled=false' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report disabled automatic messages."
grep -Fq 'outbound.automaticRepliesEnabled=false' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report disabled automatic replies."
grep -Fq 'outbound.emergencyDisable=false' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report emergency-disable state."
grep -Fq 'outbound.allowlistRegex.empty=true' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report the empty regex allowlist."
grep -Fq 'outbound.slackNameAllowlist.empty=true' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report the empty Slack-name allowlist."
grep -Fq 'outbound.allowlist.empty=true' "$TEST_ROOT/doctor-default.out" || fail "Doctor did not report the effective empty allowlist."
grep -Fq 'MCP: enabled' "$TEST_ROOT/doctor-default.out" || fail "Doctor lost the MCP status."

# Positive diagnostic fixture proves doctor reports only booleans, not allowlist rules.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_POSITIVE_CONFIG'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
config["slack"]["sendMessagesEnabled"] = True
config["slack"]["threadRepliesEnabled"] = True
config["slack"]["includeGroupDirectMessages"] = False
outbound = config.setdefault("outbound", {})
outbound["allowlistRegex"] = ["channel-rule-sentinel"]
outbound["slackNameAllowlist"] = [
    {"workspaceId": "T0123456789", "destinationKind": "USER", "regex": "tester"}
]
automation = outbound.setdefault("automation", {})
automation.setdefault("automaticMessages", {})["enabled"] = True
automation.setdefault("automaticReplies", {})["enabled"] = True
automation["emergencyDisable"] = True
selectors = config["slack"].setdefault("selectors", {})
selectors["messageConversationIdAttribute"] = "data-msg-channel-id"
selectors["conversationReadStateAttribute"] = "data-conversation-read-state"
selectors["conversationReadValue"] = "read"
selectors["conversationUnreadValue"] = "unread"
selectors["reactions"] = {
    "containerSelector": "[data-qa='reactions']",
    "reactionButtonSelector": "button[data-qa='reaction']",
    "reactionEmojiAttribute": "data-stringify-emoji",
    "operatorReactedAttribute": "aria-pressed",
    "operatorReactedValue": "true",
    "operatorNotReactedValue": "false",
    "addReactionButtonSelector": "button[data-qa='add-reaction']",
    "pickerRootSelector": "[role='dialog']",
    "pickerEmojiSelector": "[data-qa='emoji_list_item']",
    "pickerEmojiAttribute": "data-name",
    "pickerOwnershipMode": "EXPLICIT_TARGET_ATTRIBUTES",
    "pickerMessageIdAttribute": "data-message-id",
    "pickerConversationIdAttribute": "data-channel-id"
}
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_POSITIVE_CONFIG
DOCTOR_ENABLED_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor)"
printf '%s\n' "$DOCTOR_ENABLED_OUTPUT" > "$TEST_ROOT/doctor-enabled.out"
grep -Fq 'slack.sendMessagesEnabled=true' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report an enabled send flag in the isolated positive fixture."
grep -Fq 'slack.threadRepliesEnabled=true' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report an enabled thread-reply flag in the isolated positive fixture."
grep -Fq 'slack.includeGroupDirectMessages=false' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report an explicit disabled Group DM intake setting."
grep -Fq 'slack.conversationReadStateConfigured=true' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report a configured READ/UNREAD tuple."
grep -Fq 'slack.messageConversationIdConfigured=true' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report message conversation-ID binding."
grep -Fq 'slack.reactionsDomSelectorsConfigured=true' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report complete reaction selectors."
grep -Fq 'slack.emojiReactionsCapabilityConfigured=true' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report the fully configured reaction capability."
grep -Fq 'outbound.automaticMessagesEnabled=true' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report enabled automatic messages in the isolated fixture."
grep -Fq 'outbound.automaticRepliesEnabled=true' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report enabled automatic replies in the isolated fixture."
grep -Fq 'outbound.emergencyDisable=true' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report emergency-disable in the isolated fixture."
grep -Fq 'outbound.allowlistRegex.empty=false' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report a non-empty regex allowlist."
grep -Fq 'outbound.slackNameAllowlist.empty=false' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report a non-empty Slack-name allowlist."
grep -Fq 'outbound.allowlist.empty=false' "$TEST_ROOT/doctor-enabled.out" || fail "Doctor did not report a non-empty effective allowlist."
grep -Fq "T0123456789" "$TEST_ROOT/doctor-enabled.out" && fail "Doctor leaked an allowlist rule value."
grep -Fq "channel-rule-sentinel" "$TEST_ROOT/doctor-enabled.out" && fail "Doctor leaked an allowlist rule."

# CAUSAL_SINGLETON is valid only when both explicit picker-owner fields are absent.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_CAUSAL_SINGLETON'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
reactions = config["slack"]["selectors"]["reactions"]
reactions["pickerOwnershipMode"] = "CAUSAL_SINGLETON"
reactions.pop("pickerMessageIdAttribute", None)
reactions.pop("pickerConversationIdAttribute", None)
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_CAUSAL_SINGLETON
DOCTOR_CAUSAL_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor)"
printf '%s\n' "$DOCTOR_CAUSAL_OUTPUT" > "$TEST_ROOT/doctor-causal-singleton.out"
grep -Fq 'slack.reactionsDomSelectorsConfigured=true' "$TEST_ROOT/doctor-causal-singleton.out" || fail "Doctor rejected valid CAUSAL_SINGLETON ownership mode."
grep -Fq 'slack.emojiReactionsCapabilityConfigured=true' "$TEST_ROOT/doctor-causal-singleton.out" || fail "Doctor rejected fully configured CAUSAL_SINGLETON reaction capability."

# Restore explicit picker ownership before testing the explicit-state XOR contract.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_RESTORE_EXPLICIT_OWNERSHIP'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
reactions = config["slack"]["selectors"]["reactions"]
reactions["pickerOwnershipMode"] = "EXPLICIT_TARGET_ATTRIBUTES"
reactions["pickerMessageIdAttribute"] = "data-message-id"
reactions["pickerConversationIdAttribute"] = "data-channel-id"
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_RESTORE_EXPLICIT_OWNERSHIP

# Distinct operator ownership values are required by the reaction selector contract.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_DUPLICATE_REACTION_STATE'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
config["slack"]["selectors"]["reactions"]["operatorNotReactedValue"] = "true"
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_DUPLICATE_REACTION_STATE
DOCTOR_DUPLICATE_STATE_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor)"
printf '%s\n' "$DOCTOR_DUPLICATE_STATE_OUTPUT" > "$TEST_ROOT/doctor-duplicate-state.out"
grep -Fq 'slack.reactionsDomSelectorsConfigured=false' "$TEST_ROOT/doctor-duplicate-state.out" || fail "Doctor accepted identical operator-reacted and not-reacted values."
grep -Fq 'slack.emojiReactionsCapabilityConfigured=false' "$TEST_ROOT/doctor-duplicate-state.out" || fail "Doctor enabled emoji reactions with identical operator-state values."

# DOM selector placeholders are unavailable evidence, never configured selectors.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_PLACEHOLDER_SELECTOR'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
reactions = config["slack"]["selectors"]["reactions"]
reactions["operatorNotReactedValue"] = "false"
reactions["containerSelector"] = "__SET_AFTER_INSPECTING_REAL_SLACK_DOM__"
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_PLACEHOLDER_SELECTOR
DOCTOR_PLACEHOLDER_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor)"
printf '%s\n' "$DOCTOR_PLACEHOLDER_OUTPUT" > "$TEST_ROOT/doctor-placeholder.out"
grep -Fq 'slack.reactionsDomSelectorsConfigured=unknown' "$TEST_ROOT/doctor-placeholder.out" || fail "Doctor treated a DOM selector placeholder as configured."
grep -Fq 'slack.emojiReactionsCapabilityConfigured=unknown' "$TEST_ROOT/doctor-placeholder.out" || fail "Doctor enabled emoji reactions with placeholder DOM evidence."

# The legacy and explicit operator-owned-state strategies are mutually exclusive.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_BOTH_OPERATOR_STATE_STRATEGIES'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
reactions = config["slack"]["selectors"]["reactions"]
reactions["containerSelector"] = "[data-qa='reactions']"
reactions["operatorNotReactedValue"] = "false"
reactions["operatorReactedIndicatorSelector"] = "[data-qa='operator-reacted']"
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_BOTH_OPERATOR_STATE_STRATEGIES
DOCTOR_BOTH_STATE_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor)"
printf '%s\n' "$DOCTOR_BOTH_STATE_OUTPUT" > "$TEST_ROOT/doctor-both-state-strategies.out"
grep -Fq 'slack.reactionsDomSelectorsConfigured=false' "$TEST_ROOT/doctor-both-state-strategies.out" || fail "Doctor accepted both legacy and explicit operator-state strategies."
grep -Fq 'slack.emojiReactionsCapabilityConfigured=false' "$TEST_ROOT/doctor-both-state-strategies.out" || fail "Doctor enabled reactions with both operator-state strategies."

# Remove the legacy strategy so subsequent tests exercise their own single failure.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_REMOVE_LEGACY_STATE'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
config["slack"]["selectors"]["reactions"].pop("operatorReactedIndicatorSelector", None)
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_REMOVE_LEGACY_STATE

# Legacy strategy cannot hide a partially configured explicit operator-state tuple.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_PARTIAL_OPERATOR_STATE'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
reactions = config["slack"]["selectors"]["reactions"]
reactions["operatorReactedIndicatorSelector"] = "[data-qa='operator-reacted']"
reactions.pop("operatorNotReactedValue", None)
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_PARTIAL_OPERATOR_STATE
DOCTOR_PARTIAL_STATE_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor)"
printf '%s\n' "$DOCTOR_PARTIAL_STATE_OUTPUT" > "$TEST_ROOT/doctor-partial-state.out"
grep -Fq 'slack.reactionsDomSelectorsConfigured=false' "$TEST_ROOT/doctor-partial-state.out" || fail "Doctor accepted a partial explicit operator-state tuple alongside the legacy selector."
grep -Fq 'slack.emojiReactionsCapabilityConfigured=false' "$TEST_ROOT/doctor-partial-state.out" || fail "Doctor enabled reactions with partial conflicting operator-state configuration."

# Restore a single valid explicit strategy for subsequent independent checks.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_RESTORE_OPERATOR_STATE'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
reactions = config["slack"]["selectors"]["reactions"]
reactions.pop("operatorReactedIndicatorSelector", None)
reactions["operatorNotReactedValue"] = "false"
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_RESTORE_OPERATOR_STATE

# Conversation READ and UNREAD values must be distinct.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_DUPLICATE_READ_STATE'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
config["slack"]["selectors"]["conversationUnreadValue"] = "read"
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_DUPLICATE_READ_STATE
DOCTOR_DUPLICATE_READ_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor)"
printf '%s\n' "$DOCTOR_DUPLICATE_READ_OUTPUT" > "$TEST_ROOT/doctor-duplicate-read.out"
grep -Fq 'slack.conversationReadStateConfigured=false' "$TEST_ROOT/doctor-duplicate-read.out" || fail "Doctor accepted identical READ and UNREAD values."
grep -Fq 'slack.emojiReactionsCapabilityConfigured=false' "$TEST_ROOT/doctor-duplicate-read.out" || fail "Doctor enabled reactions with identical READ and UNREAD values."

# Optional reaction emoji-element selector may be absent, but not blank/placeholder.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_INVALID_OPTIONAL_REACTION'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
selectors = config["slack"]["selectors"]
selectors["conversationUnreadValue"] = "unread"
selectors["reactions"]["containerSelector"] = "[data-qa='reactions']"
selectors["reactions"]["reactionEmojiElementSelector"] = ""
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_INVALID_OPTIONAL_REACTION
DOCTOR_OPTIONAL_REACTION_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor)"
printf '%s\n' "$DOCTOR_OPTIONAL_REACTION_OUTPUT" > "$TEST_ROOT/doctor-optional-reaction.out"
grep -Fq 'slack.reactionsDomSelectorsConfigured=unknown' "$TEST_ROOT/doctor-optional-reaction.out" || fail "Doctor accepted a blank optional reaction selector."
grep -Fq 'slack.emojiReactionsCapabilityConfigured=unknown' "$TEST_ROOT/doctor-optional-reaction.out" || fail "Doctor enabled reactions with a malformed optional selector."

# Malformed allowlist values must be reported as UNKNOWN, never as safely empty.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_INVALID_CONFIG'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
config["outbound"]["allowlistRegex"] = "not-an-array"
config["outbound"]["slackNameAllowlist"] = []
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_INVALID_CONFIG
DOCTOR_UNKNOWN_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor)"
printf '%s\n' "$DOCTOR_UNKNOWN_OUTPUT" > "$TEST_ROOT/doctor-unknown.out"
grep -Fq 'outbound.allowlistRegex.empty=unknown' "$TEST_ROOT/doctor-unknown.out" || fail "Doctor did not mark malformed allowlist data UNKNOWN."
grep -Fq 'outbound.allowlist.empty=unknown' "$TEST_ROOT/doctor-unknown.out" || fail "Doctor did not keep effective allowlist status UNKNOWN for malformed data."
grep -Fq 'sphinx.json' "$TEST_ROOT/doctor-unknown.out" && fail "Doctor leaked the external config path."

# Malformed config structures must remain UNKNOWN rather than looking disabled.
python3 - "$BROWSER_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_INVALID_STRUCTURE'
import json
import sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    config = json.load(source)
config["outbound"] = "not-an-object"
config["slack"]["selectors"]["reactions"] = "not-an-object"
with open(path, "w", encoding="utf-8") as target:
    json.dump(config, target)
DOCTOR_INVALID_STRUCTURE
DOCTOR_STRUCTURE_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor)"
printf '%s\n' "$DOCTOR_STRUCTURE_OUTPUT" > "$TEST_ROOT/doctor-structure.out"
grep -Fq 'outbound.automaticMessagesEnabled=unknown' "$TEST_ROOT/doctor-structure.out" || fail "Doctor did not mark malformed automation settings UNKNOWN."
grep -Fq 'outbound.automaticRepliesEnabled=unknown' "$TEST_ROOT/doctor-structure.out" || fail "Doctor did not mark malformed automatic replies UNKNOWN."
grep -Fq 'outbound.emergencyDisable=unknown' "$TEST_ROOT/doctor-structure.out" || fail "Doctor did not mark malformed emergency-disable UNKNOWN."
grep -Fq 'outbound.allowlistRegex.empty=unknown' "$TEST_ROOT/doctor-structure.out" || fail "Doctor did not mark malformed outbound allowlist UNKNOWN."
grep -Fq 'slack.reactionsDomSelectorsConfigured=unknown' "$TEST_ROOT/doctor-structure.out" || fail "Doctor did not mark malformed reaction selectors UNKNOWN."
grep -Fq 'slack.emojiReactionsCapabilityConfigured=unknown' "$TEST_ROOT/doctor-structure.out" || fail "Doctor did not mark reaction readiness UNKNOWN for malformed selectors."

# Malformed MCP port data must fail closed without echoing the raw config value.
MCP_CONFIG_HOME="$TEST_ROOT/doctor-malformed-mcp-home"
mkdir -p "$MCP_CONFIG_HOME/.config/sphinx"
cat > "$MCP_CONFIG_HOME/.config/sphinx/sphinx.json" <<'DOCTOR_MALFORMED_MCP'
{
  "mcp": {
    "enabled": false,
    "port": "mcp-port-secret-sentinel",
    "endpointPath": "/mcp"
  }
}
DOCTOR_MALFORMED_MCP
if MCP_CONFIG_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$MCP_CONFIG_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor 2>&1)"; then
  fail "sphinx doctor unexpectedly succeeded with a malformed MCP port."
fi
grep -Fq 'Unable to read or validate the Sphinx runtime configuration' <<<"$MCP_CONFIG_OUTPUT" || fail "Doctor did not report the generic malformed-config error for MCP settings."
grep -Fq 'mcp-port-secret-sentinel' <<<"$MCP_CONFIG_OUTPUT" && fail "Doctor leaked a malformed MCP port value."

# Missing and unreadable configs must fail without revealing the external config path.
MISSING_CONFIG_HOME="$TEST_ROOT/doctor-missing-home"
mkdir -p "$MISSING_CONFIG_HOME"
if MISSING_CONFIG_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$MISSING_CONFIG_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor 2>&1)"; then
  fail "sphinx doctor unexpectedly succeeded when the runtime config was missing."
fi
grep -Fq 'Missing Sphinx runtime configuration' <<<"$MISSING_CONFIG_OUTPUT" || fail "Doctor did not report the missing config."
grep -Fq "$MISSING_CONFIG_HOME" <<<"$MISSING_CONFIG_OUTPUT" && fail "Doctor leaked the external home path."
grep -Fq 'sphinx.json' <<<"$MISSING_CONFIG_OUTPUT" && fail "Doctor leaked the config filename."

MALFORMED_CONFIG_HOME="$TEST_ROOT/doctor-malformed-home"
mkdir -p "$MALFORMED_CONFIG_HOME/.config/sphinx"
printf '{' > "$MALFORMED_CONFIG_HOME/.config/sphinx/sphinx.json"
if MALFORMED_CONFIG_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$MALFORMED_CONFIG_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor 2>&1)"; then
  fail "sphinx doctor unexpectedly succeeded with malformed JSON."
fi
grep -Fq 'Unable to read or validate the Sphinx runtime configuration' <<<"$MALFORMED_CONFIG_OUTPUT" || fail "Doctor did not report the generic malformed-config error."
grep -Fq "$MALFORMED_CONFIG_HOME" <<<"$MALFORMED_CONFIG_OUTPUT" && fail "Doctor leaked the malformed config home path."
grep -Fq 'sphinx.json' <<<"$MALFORMED_CONFIG_OUTPUT" && fail "Doctor leaked the malformed config filename."


# Exercise sphinx update against an isolated local bare remote.
command -v git >/dev/null 2>&1 || fail "git is required for update command tests."
UPDATE_ROOT="$TEST_ROOT/update-test"
UPDATE_REMOTE="$UPDATE_ROOT/remote.git"
UPDATE_CHECKOUT="$UPDATE_ROOT/checkout"
UPDATE_PUBLISHER="$UPDATE_ROOT/publisher"
mkdir -p "$UPDATE_ROOT"
git init --bare --initial-branch=main "$UPDATE_REMOTE" >/dev/null
git clone "$UPDATE_REMOTE" "$UPDATE_CHECKOUT" >/dev/null 2>&1
git -C "$UPDATE_CHECKOUT" symbolic-ref HEAD refs/heads/main
mkdir -p "$UPDATE_CHECKOUT/scripts"
cp "$REPO_ROOT/scripts/sphinx.sh" "$UPDATE_CHECKOUT/scripts/sphinx.sh"
git -C "$UPDATE_CHECKOUT" config user.name "Sphinx Installer Test"
git -C "$UPDATE_CHECKOUT" config user.email "sphinx-installer-test@example.invalid"
git -C "$UPDATE_CHECKOUT" add scripts/sphinx.sh
git -C "$UPDATE_CHECKOUT" commit -m "initial Sphinx checkout" >/dev/null
git -C "$UPDATE_CHECKOUT" push -u origin main >/dev/null 2>&1
git clone "$UPDATE_REMOTE" "$UPDATE_PUBLISHER" >/dev/null 2>&1
git -C "$UPDATE_PUBLISHER" config user.name "Sphinx Installer Test"
git -C "$UPDATE_PUBLISHER" config user.email "sphinx-installer-test@example.invalid"
printf 'updated\n' > "$UPDATE_PUBLISHER/update-marker.txt"
git -C "$UPDATE_PUBLISHER" add update-marker.txt
git -C "$UPDATE_PUBLISHER" commit -m "publish update" >/dev/null
git -C "$UPDATE_PUBLISHER" push origin main >/dev/null 2>&1
"$UPDATE_CHECKOUT/scripts/sphinx.sh" update >/dev/null
[[ "$(git -C "$UPDATE_CHECKOUT" rev-parse HEAD)" == "$(git -C "$UPDATE_REMOTE" rev-parse refs/heads/main)" ]] || fail "sphinx update did not fast-forward to origin/main."
printf 'local change\n' > "$UPDATE_CHECKOUT/local-change.txt"
UPDATED_SHA="$(git -C "$UPDATE_CHECKOUT" rev-parse HEAD)"
if "$UPDATE_CHECKOUT/scripts/sphinx.sh" update >/dev/null 2>&1; then
  fail "sphinx update did not refuse a dirty working tree."
fi
[[ "$(git -C "$UPDATE_CHECKOUT" rev-parse HEAD)" == "$UPDATED_SHA" ]] || fail "sphinx update changed HEAD despite local uncommitted changes."

NO_MCP_RUN_LOG="$TEST_ROOT/no-mcp-launcher-gradle.log"
PATH="$FAKE_BIN:$PATH" HOME="$NO_MCP_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$NO_MCP_RUN_LOG" "$NO_MCP_HOME/.local/bin/sphinx"
grep -Fq ':app:desktop:run' "$NO_MCP_RUN_LOG" || fail "The sphinx command did not start Desktop when MCP was explicitly disabled."

printf '[sphinx-install-test] Installer and sphinx command tests passed.\n'
