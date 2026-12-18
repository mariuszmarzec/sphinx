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
[[ -s "$MIGRATION_HOME/.config/sphinx/mcp-token" ]] || fail "Persistent MCP token was not generated."
[[ "$(stat -c '%a' "$MIGRATION_HOME/.config/sphinx/mcp-token")" == "600" ]] || fail "MCP token permissions are not 600."
grep -Fq '"enabled": true' "$MIGRATION_HOME/.config/sphinx/sphinx.json" || fail "MCP was not enabled on install."

FRESH_HOME="$TEST_ROOT/fresh-home"
mkdir -p "$FRESH_HOME"
HOME="$FRESH_HOME" SHELL=/usr/bin/zsh "$INSTALLER" --skip-browser --mock >/dev/null
cmp "$REPO_ROOT/config/sphinx.mock.json" "$FRESH_HOME/.config/sphinx/sphinx.json" >/dev/null && fail "Installer did not merge MCP defaults into the mock config."
grep -Fq '"enabled": true' "$FRESH_HOME/.config/sphinx/sphinx.json" || fail "MCP was not enabled in the fresh config."
grep -Fq '"port": 38700' "$FRESH_HOME/.config/sphinx/sphinx.json" || fail "MCP port default is missing."
[[ -d "$FRESH_HOME/.local/share/sphinx" ]] || fail "Runtime data directory was not created."
[[ -f "$FRESH_HOME/.zshrc" ]] || fail "Zsh startup file was not configured."
[[ "$(grep -Fc '# >>> Sphinx MCP token >>>' "$FRESH_HOME/.zshrc")" == "1" ]] || fail "Zsh token block was not added exactly once."
[[ "$(grep -Fc '# >>> Sphinx CLI PATH >>>' "$FRESH_HOME/.zshrc")" == "1" ]] || fail "Sphinx CLI PATH block was not added exactly once."
[[ -f "$FRESH_HOME/.local/bin/sphinx" ]] || fail "Global sphinx command was not installed."
grep -Fq '# Installed by Sphinx install.sh' "$FRESH_HOME/.local/bin/sphinx" || fail "Installed command marker is missing."
TOKEN_BEFORE="$(cat "$FRESH_HOME/.config/sphinx/mcp-token")"
printf '{"custom":true,"mcp":{"enabled":false}}\n' > "$FRESH_HOME/.config/sphinx/sphinx.json"
HOME="$FRESH_HOME" SHELL=/usr/bin/zsh "$INSTALLER" --skip-browser --mock >/dev/null
grep -Fq '"custom": true' "$FRESH_HOME/.config/sphinx/sphinx.json" || fail "Existing config values were overwritten on rerun."
grep -Fq '"enabled": true' "$FRESH_HOME/.config/sphinx/sphinx.json" || fail "Existing config MCP setting was not enabled on rerun."
[[ "$(cat "$FRESH_HOME/.config/sphinx/mcp-token")" == "$TOKEN_BEFORE" ]] || fail "Existing MCP token was rotated on rerun."
[[ "$(grep -Fc '# >>> Sphinx MCP token >>>' "$FRESH_HOME/.zshrc")" == "1" ]] || fail "Zsh token block was duplicated."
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
OTHER_SHELL_TOKEN="$(cat "$OTHER_SHELL_HOME/.config/sphinx/mcp-token")"
[[ "$OTHER_SHELL_OUTPUT" != *"$OTHER_SHELL_TOKEN"* ]] || fail "Installer printed the MCP token."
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
if [[ "${1:-}" == "--version" ]]; then
  printf 'Gradle 9.7.0\n'
  exit 0
fi
if [[ -n "${SPHINX_EXPECT_TOKEN:-}" ]]; then
  [[ "${SPHINX_MCP_AUTH_TOKEN:-}" == "$SPHINX_EXPECT_TOKEN" ]] || exit 92
fi
printf '%s\n' "$*" >> "$SPHINX_GRADLE_LOG"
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
EXPECTED_TOKEN="$(cat "$BROWSER_HOME/.config/sphinx/mcp-token")"
PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_EXPECT_TOKEN="$EXPECTED_TOKEN" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$RUN_LOG" "$BROWSER_HOME/.local/bin/sphinx"
grep -Fq ':app:desktop:run' "$RUN_LOG" || fail "The sphinx command did not start Desktop through the Gradle Wrapper."
grep -Fq -- '--no-daemon' "$RUN_LOG" || fail "The sphinx command did not use --no-daemon."

DOCTOR_LOG="$TEST_ROOT/doctor-gradle-wrapper.log"
DOCTOR_OUTPUT="$(PATH="$FAKE_BIN:$PATH" HOME="$BROWSER_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$DOCTOR_LOG" "$BROWSER_HOME/.local/bin/sphinx" doctor)"
grep -Fq -- '--version' "$DOCTOR_LOG" || fail "sphinx doctor did not inspect the Gradle Wrapper."
grep -Fq 'Gradle: 9.7.0' <<<"$DOCTOR_OUTPUT" || fail "sphinx doctor did not report the wrapper Gradle version."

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
env -u SPHINX_MCP_AUTH_TOKEN PATH="$FAKE_BIN:$PATH" HOME="$NO_MCP_HOME" SPHINX_GRADLEW="$FAKE_BIN/gradlew" SPHINX_GRADLE_LOG="$NO_MCP_RUN_LOG" "$NO_MCP_HOME/.local/bin/sphinx"
grep -Fq ':app:desktop:run' "$NO_MCP_RUN_LOG" || fail "The sphinx command did not start Desktop when MCP was explicitly disabled."

printf '[sphinx-install-test] Installer and sphinx command tests passed.\n'
