#!/usr/bin/env bash
set -Eeuo pipefail

REPO_ROOT="$(cd -- "$(dirname -- "$0")/.." && pwd -P)"
INSTALLER="$REPO_ROOT/install.sh"
TEST_ROOT="$(mktemp -d)"
trap 'rm -rf "$TEST_ROOT"' EXIT
fail() { printf '[sphinx-install-test] FAIL: %s\n' "$1" >&2; exit 1; }

# Upgrade from the old combined config. Workspace/security move; app settings survive.
LEGACY_HOME="$TEST_ROOT/legacy-home"
mkdir -p "$LEGACY_HOME/.config/sphinx"
cat > "$LEGACY_HOME/.config/sphinx/sphinx.json" <<'LEGACY'
{
  "slack": {
    "workspaceName": "Sphinx Lab",
    "workspaceId": "T0123456789",
    "workspaceUrl": "https://app.slack.com/client/T0123456789",
    "currentUserId": "U0123456789",
    "profileDirectory": "/tmp/slack-profile",
    "includeDirectMessages": false,
    "selectors": {"conversationItems": "BROKEN_SELECTOR"},
    "sendMessagesEnabled": true
  },
  "mcp": {"enabled": false},
  "manul": {"shellExecutable": "zsh"},
  "outbound": {
    "allowlistRegex": ["^slack://T0123456789/channel/C123$"],
    "slackNameAllowlist": [{"workspaceId":"T0123456789","destinationKind":"USER","regex":"^Tester$"}],
    "automation": {"automaticMessages": {"enabled": false}}
  }
}
LEGACY
HOME="$LEGACY_HOME" SHELL=/bin/bash "$INSTALLER" --skip-browser >/dev/null
[[ -f "$LEGACY_HOME/.config/sphinx/workspace.json" ]] || fail "Legacy workspace config was not migrated."
python3 - "$LEGACY_HOME/.config/sphinx/sphinx.json" "$LEGACY_HOME/.config/sphinx/workspace.json" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f: app=json.load(f)
with open(sys.argv[2], encoding="utf-8") as f: workspace=json.load(f)
assert "slack" not in app
assert "mcp" in app and "manul" in app
assert app["outbound"]["automation"]["automaticMessages"]["enabled"] is False
assert workspace["workspace"]["id"] == "T0123456789"
assert workspace["workspace"]["browserProfileDirectory"] == "/tmp/slack-profile"
assert workspace["intake"]["includeDirectMessages"] is False
assert workspace["security"]["outboundAllowlistRegex"] == ["^slack://T0123456789/channel/C123$"]
assert len(workspace["security"]["slackNameAllowlist"]) == 1
PY
BACKUP_COUNT="$(find "$LEGACY_HOME/.config/sphinx" -name 'sphinx.json.bak.*' | wc -l | tr -d ' ')"
[[ "$BACKUP_COUNT" == "1" ]] || fail "Legacy source was not backed up before pruning."

# A workspace.json created by the earlier non-destructive migration is reconciled
# with the existing legacy source before the installer prunes duplicate legacy settings.
PREMIGRATED_HOME="$TEST_ROOT/premigrated-home"
mkdir -p "$PREMIGRATED_HOME/.config/sphinx"
cat > "$PREMIGRATED_HOME/.config/sphinx/sphinx.json" <<'PREMIGRATED'
{
  "slack": {
    "workspaceName": "Sphinx Lab",
    "workspaceId": "T0123456789",
    "workspaceUrl": "https://app.slack.com/client/T0123456789",
    "currentUserId": "U0123456789",
    "profileDirectory": "/tmp/slack-profile",
    "includeDirectMessages": false,
    "selectors": {"conversationItems": "BROKEN_SELECTOR"},
    "sendMessagesEnabled": true
  },
  "mcp": {"enabled": false},
  "outbound": {
    "allowlistRegex": ["^slack://T0123456789/channel/C123$"],
    "slackNameAllowlist": [{"workspaceId":"T0123456789","destinationKind":"USER","regex":"^Tester$"}],
    "automation": {"automaticMessages": {"enabled": false}}
  }
}
PREMIGRATED
python3 "$REPO_ROOT/scripts/migrate-sphinx-workspace-config.py" \
  --source "$PREMIGRATED_HOME/.config/sphinx/sphinx.json" \
  --output "$PREMIGRATED_HOME/.config/sphinx/workspace.json" \
  --apply >/dev/null
HOME="$PREMIGRATED_HOME" SHELL=/bin/bash "$INSTALLER" --skip-browser >/dev/null
python3 - "$PREMIGRATED_HOME/.config/sphinx/sphinx.json" "$PREMIGRATED_HOME/.config/sphinx/workspace.json" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f: app=json.load(f)
with open(sys.argv[2], encoding="utf-8") as f: workspace=json.load(f)
assert "slack" not in app, "installer should prune the reconciled legacy section"
assert workspace["workspace"]["id"] == "T0123456789"
assert workspace["security"]["outboundAllowlistRegex"] == ["^slack://T0123456789/channel/C123$"]
PY
PREMIGRATED_BACKUPS="$(find "$PREMIGRATED_HOME/.config/sphinx" -name 'sphinx.json.bak.*' | wc -l | tr -d ' ')"
[[ "$PREMIGRATED_BACKUPS" == "1" ]] || fail "Pre-migrated source was not backed up before pruning."

# Fresh standard install creates two independent private configs and enables MCP.
FRESH_HOME="$TEST_ROOT/fresh-home"
mkdir -p "$FRESH_HOME"
HOME="$FRESH_HOME" SHELL=/usr/bin/zsh "$INSTALLER" --skip-browser >/dev/null
[[ -f "$FRESH_HOME/.config/sphinx/sphinx.json" ]] || fail "App config missing on fresh install."
[[ -f "$FRESH_HOME/.config/sphinx/workspace.json" ]] || fail "Workspace config missing on fresh install."
python3 - "$FRESH_HOME/.config/sphinx/sphinx.json" "$FRESH_HOME/.config/sphinx/workspace.json" <<'PY'
import json, os, stat, sys
with open(sys.argv[1], encoding="utf-8") as f: app=json.load(f)
with open(sys.argv[2], encoding="utf-8") as f: workspace=json.load(f)
assert "slack" not in app and app["mcp"]["enabled"] is True
assert workspace["schemaVersion"] == 1 and workspace["workspace"]["provider"] == "slack"
assert workspace["security"]["outboundAllowlistRegex"] == []
assert stat.S_IMODE(os.stat(sys.argv[1]).st_mode) == 0o600
assert stat.S_IMODE(os.stat(sys.argv[2]).st_mode) == 0o600
PY
[[ -f "$FRESH_HOME/.local/bin/sphinx" ]] || fail "Global sphinx command missing."
[[ -f "$FRESH_HOME/.zshrc" ]] || fail "Zsh startup file was not configured."
[[ "$(grep -Fc '# >>> Sphinx CLI PATH >>>' "$FRESH_HOME/.zshrc")" == "1" ]] || fail "Sphinx CLI PATH block missing or duplicated."

# Mock mode selects only a workspace fixture; implementation stays in repository resources.
MOCK_HOME="$TEST_ROOT/mock-home"
mkdir -p "$MOCK_HOME"
HOME="$MOCK_HOME" SHELL=/bin/bash "$INSTALLER" --skip-browser --mock >/dev/null
python3 - "$MOCK_HOME/.config/sphinx/workspace.json" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f: workspace=json.load(f)
assert workspace["workspace"]["provider"] == "mock"
assert workspace["workspace"]["fixturePath"].endswith("mock-workspace.html")
PY

# Re-running preserves app and workspace settings.
python3 - "$FRESH_HOME/.config/sphinx/workspace.json" "$FRESH_HOME/.config/sphinx/sphinx.json" <<'PY'
import json, sys
p=sys.argv[1]
with open(p, encoding="utf-8") as f: w=json.load(f)
w["workspace"]["name"]="Operator workspace"
with open(p,"w",encoding="utf-8") as f: json.dump(w,f)
p=sys.argv[2]
with open(p, encoding="utf-8") as f: a=json.load(f)
a["outbound"]["automation"]["emergencyDisable"]=True
with open(p,"w",encoding="utf-8") as f: json.dump(a,f)
PY
HOME="$FRESH_HOME" SHELL=/usr/bin/zsh "$INSTALLER" --skip-browser >/dev/null
grep -Fq '"Operator workspace"' "$FRESH_HOME/.config/sphinx/workspace.json" || fail "Workspace config was overwritten on rerun."
grep -Fq '"emergencyDisable": true' "$FRESH_HOME/.config/sphinx/sphinx.json" || fail "App automation setting was overwritten on rerun."

# --no-mcp explicitly disables the app-level MCP host.
NO_MCP_HOME="$TEST_ROOT/no-mcp-home"
mkdir -p "$NO_MCP_HOME"
HOME="$NO_MCP_HOME" SHELL=/bin/bash "$INSTALLER" --skip-browser --no-mcp >/dev/null
grep -Fq '"enabled": false' "$NO_MCP_HOME/.config/sphinx/sphinx.json" || fail "--no-mcp did not disable MCP."

# Configure syntactically valid synthetic workspace identity before invoking doctor.
python3 - "$FRESH_HOME/.config/sphinx/workspace.json" <<'PY'
import json, sys
path = sys.argv[1]
with open(path, encoding="utf-8") as source:
    workspace = json.load(source)
workspace["workspace"]["name"] = "Sphinx Test Workspace"
workspace["workspace"]["id"] = "T0123456789"
workspace["workspace"]["url"] = "https://app.slack.com/client/T0123456789"
workspace["workspace"]["currentUserId"] = "U0123456789"
with open(path, "w", encoding="utf-8") as target:
    json.dump(workspace, target)
PY

# Exercise doctor and launch using a fake Java/Gradle wrapper.
FAKE_BIN="$TEST_ROOT/fake-bin"
mkdir -p "$FAKE_BIN"
cat > "$FAKE_BIN/java" <<'JAVA'
#!/usr/bin/env bash
echo 'openjdk version "21.0.1" 2023-10-17' >&2
JAVA
cat > "$FAKE_BIN/gradlew" <<'GRADLE'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$SPHINX_GRADLE_LOG"
if [[ "${1:-}" == "--version" ]]; then echo 'Gradle 9.7.0'; fi
GRADLE
chmod +x "$FAKE_BIN/java" "$FAKE_BIN/gradlew"
[[ -f "$REPO_ROOT/gradle/wrapper/gradle-wrapper.jar" ]] || fail "Gradle wrapper JAR missing."
DOCTOR_LOG="$TEST_ROOT/doctor.log"
DOCTOR_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$FRESH_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$FRESH_HOME/.local/bin/sphinx" doctor)"
grep -Fq "workspace.provider=slack" <<<"$DOCTOR_OUTPUT" || fail "Doctor did not inspect workspace provider."
grep -Fq "security.outboundAllowlistRegex.empty=true" <<<"$DOCTOR_OUTPUT" || fail "Doctor did not inspect workspace security policy."
grep -Fq "outbound.emergencyDisable=true" <<<"$DOCTOR_OUTPUT" || fail "Doctor did not inspect app automation settings."
grep -Fq "MCP: enabled" <<<"$DOCTOR_OUTPUT" || fail "Doctor did not report MCP enabled."
RUN_LOG="$TEST_ROOT/run.log"
PATH="$FAKE_BIN:$PATH" HOME="$FRESH_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$RUN_LOG" "$FRESH_HOME/.local/bin/sphinx"
grep -Fq ':app:desktop:run' "$RUN_LOG" || fail "sphinx command did not start Desktop."

# Side-by-side Playwright/API installs use independent config, SQLite, logs and MCP ports.
SIDE_HOME="$TEST_ROOT/side-by-side-home"
PLAY_CONFIG="$TEST_ROOT/playwright-instance/config"
PLAY_DATA="$TEST_ROOT/playwright-instance/data"
API_CONFIG="$TEST_ROOT/api-instance/config"
API_DATA="$TEST_ROOT/api-instance/data"
mkdir -p "$SIDE_HOME"
HOME="$SIDE_HOME" SHELL=/bin/bash SPHINX_CONFIG_DIR="$PLAY_CONFIG" SPHINX_DATA_DIR="$PLAY_DATA" \
  "$INSTALLER" --skip-browser >/dev/null
HOME="$SIDE_HOME" SHELL=/bin/bash SPHINX_CONFIG_DIR="$API_CONFIG" SPHINX_DATA_DIR="$API_DATA" \
  "$INSTALLER" --skip-browser >/dev/null

python3 - "$PLAY_CONFIG" "$API_CONFIG" <<'PY'
import json, sys
for directory, port, name in ((sys.argv[1], 38710, "Playwright instance"), (sys.argv[2], 38711, "API instance")):
    with open(directory + "/sphinx.json", encoding="utf-8") as f:
        app=json.load(f)
    app.setdefault("mcp", {})["port"]=port
    with open(directory + "/sphinx.json", "w", encoding="utf-8") as f:
        json.dump(app, f)
    with open(directory + "/workspace.json", encoding="utf-8") as f:
        workspace=json.load(f)
    workspace["workspace"].update({
        "provider": "slack",
        "name": name,
        "id": "T0123456789",
        "url": "https://app.slack.com/client/T0123456789",
        "currentUserId": "U0123456789"
    })
    with open(directory + "/workspace.json", "w", encoding="utf-8") as f:
        json.dump(workspace, f)
PY

[[ -f "$PLAY_CONFIG/sphinx.json" && -f "$PLAY_CONFIG/workspace.json" ]] || fail "Playwright config instance was not created."
[[ -f "$API_CONFIG/sphinx.json" && -f "$API_CONFIG/workspace.json" ]] || fail "API config instance was not created."
[[ -d "$PLAY_DATA" && -d "$API_DATA" && "$PLAY_DATA" != "$API_DATA" ]] || fail "Side-by-side data directories are not isolated."
[[ "$PLAY_CONFIG" != "$API_CONFIG" ]] || fail "Side-by-side config directories are not isolated."

SIDE_LOG="$TEST_ROOT/side-by-side-gradle.log"
SPHINX_BIN="$SIDE_HOME/.local/bin/sphinx"
PATH="$FAKE_BIN:$PATH" HOME="$SIDE_HOME" SPHINX_CONFIG_DIR="$PLAY_CONFIG" SPHINX_DATA_DIR="$PLAY_DATA" \
  SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$SIDE_LOG" "$SPHINX_BIN" >/dev/null
PATH="$FAKE_BIN:$PATH" HOME="$SIDE_HOME" SPHINX_CONFIG_DIR="$API_CONFIG" SPHINX_DATA_DIR="$API_DATA" \
  SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$SIDE_LOG" "$SPHINX_BIN" api >/dev/null
PATH="$FAKE_BIN:$PATH" HOME="$SIDE_HOME" SPHINX_CONFIG_DIR="$API_CONFIG" SPHINX_DATA_DIR="$API_DATA" \
  SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$SIDE_LOG" "$SPHINX_BIN" api login >/dev/null
PATH="$FAKE_BIN:$PATH" HOME="$SIDE_HOME" SPHINX_CONFIG_DIR="$API_CONFIG" SPHINX_DATA_DIR="$API_DATA" \
  SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$SIDE_LOG" "$SPHINX_BIN" api accounts >/dev/null
PATH="$FAKE_BIN:$PATH" HOME="$SIDE_HOME" SPHINX_CONFIG_DIR="$API_CONFIG" SPHINX_DATA_DIR="$API_DATA" \
  SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$SIDE_LOG" "$SPHINX_BIN" api logout T0123456789:U0123456789 >/dev/null
grep -Fxq ':app:desktop:run --no-daemon --console=plain' "$SIDE_LOG" || fail "Default sphinx did not preserve Playwright startup."
grep -Fxq ':app:desktop:run --no-daemon --console=plain --args=api' "$SIDE_LOG" || fail "sphinx api did not select the API backend."
grep -Fxq ':app:desktop:run --no-daemon --console=plain --args=api login' "$SIDE_LOG" || fail "sphinx api login dispatch is incorrect."
grep -Fxq ':app:desktop:run --no-daemon --console=plain --args=api accounts' "$SIDE_LOG" || fail "sphinx api accounts dispatch is incorrect."
grep -Fxq ':app:desktop:run --no-daemon --console=plain --args=api logout T0123456789:U0123456789' "$SIDE_LOG" || fail "sphinx api logout dispatch is incorrect."
[[ "$(grep -Fc ':connectors:slack:installSlackBrowser' "$SIDE_LOG" || true)" == "0" ]] || fail "API side-by-side launch unexpectedly installed or invoked Playwright Chromium."

# Default install uses the Gradle Wrapper to install Chromium (no system Gradle).
BROWSER_HOME="$TEST_ROOT/browser-home"
mkdir -p "$BROWSER_HOME"
SPHINX_GRADLE_LOG="$TEST_ROOT/browser.log"
PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SHELL=/bin/bash SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$SPHINX_GRADLE_LOG" "$INSTALLER" >/dev/null
grep -Fq ':connectors:slack:installSlackBrowser' "$SPHINX_GRADLE_LOG" || fail "Browser installation did not use Gradle Wrapper."
printf '[sphinx-install-test] PASS\n'
