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
grep -Fq '"legacy":true' "$MIGRATION_HOME/.config/sphinx/sphinx.json" || fail "Migrated config content changed."
[[ ! -e "$MIGRATION_HOME/.local/share/sphinx/sphinx.json" ]] || fail "Legacy config was not moved."
[[ -s "$MIGRATION_HOME/.config/sphinx/mcp-token" ]] || fail "Persistent MCP token was not generated."
[[ "$(stat -c '%a' "$MIGRATION_HOME/.config/sphinx/mcp-token")" == "600" ]] || fail "MCP token permissions are not 600."

FRESH_HOME="$TEST_ROOT/fresh-home"
mkdir -p "$FRESH_HOME"
HOME="$FRESH_HOME" SHELL=/usr/bin/zsh "$INSTALLER" --skip-browser --mock >/dev/null
cmp "$REPO_ROOT/config/sphinx.mock.json" "$FRESH_HOME/.config/sphinx/sphinx.json" >/dev/null || fail "Mock template was not installed."
[[ -d "$FRESH_HOME/.local/share/sphinx" ]] || fail "Runtime data directory was not created."
[[ -f "$FRESH_HOME/.zshrc" ]] || fail "Zsh startup file was not configured."
[[ "$(grep -Fc '# >>> Sphinx MCP token >>>' "$FRESH_HOME/.zshrc")" == "1" ]] || fail "Zsh token block was not added exactly once."
TOKEN_BEFORE="$(cat "$FRESH_HOME/.config/sphinx/mcp-token")"
printf '{"custom":true}\n' > "$FRESH_HOME/.config/sphinx/sphinx.json"
HOME="$FRESH_HOME" SHELL=/usr/bin/zsh "$INSTALLER" --skip-browser --mock >/dev/null
grep -Fq '"custom":true' "$FRESH_HOME/.config/sphinx/sphinx.json" || fail "Existing config was overwritten on rerun."
[[ "$(cat "$FRESH_HOME/.config/sphinx/mcp-token")" == "$TOKEN_BEFORE" ]] || fail "Existing MCP token was rotated on rerun."
[[ "$(grep -Fc '# >>> Sphinx MCP token >>>' "$FRESH_HOME/.zshrc")" == "1" ]] || fail "Zsh token block was duplicated."

CONFLICT_HOME="$TEST_ROOT/conflict-home"
mkdir -p "$CONFLICT_HOME/.config/sphinx" "$CONFLICT_HOME/.local/share/sphinx"
printf '{"new":true}\n' > "$CONFLICT_HOME/.config/sphinx/sphinx.json"
printf '{"old":true}\n' > "$CONFLICT_HOME/.local/share/sphinx/sphinx.json"
HOME="$CONFLICT_HOME" SHELL=/bin/bash "$INSTALLER" --skip-browser >/dev/null
grep -Fq '"new":true' "$CONFLICT_HOME/.config/sphinx/sphinx.json" || fail "Existing new config was overwritten."
grep -Fq '"old":true' "$CONFLICT_HOME/.local/share/sphinx/sphinx.json" || fail "Legacy config was removed when both versions existed."

OTHER_SHELL_HOME="$TEST_ROOT/other-shell-home"
mkdir -p "$OTHER_SHELL_HOME"
OTHER_SHELL_OUTPUT="$(HOME="$OTHER_SHELL_HOME" SHELL=/bin/fish "$INSTALLER" --skip-browser)"
OTHER_SHELL_TOKEN="$(cat "$OTHER_SHELL_HOME/.config/sphinx/mcp-token")"
[[ "$OTHER_SHELL_OUTPUT" != *"$OTHER_SHELL_TOKEN"* ]] || fail "Installer printed the MCP token."
grep -Fq 'export SPHINX_MCP_AUTH_TOKEN="$(cat "$HOME/.config/sphinx/mcp-token")"' <<< "$OTHER_SHELL_OUTPUT" || fail "Non-Bash/Zsh shell setup hint is missing."

BROWSER_HOME="$TEST_ROOT/browser-home"
FAKE_BIN="$TEST_ROOT/fake-bin"
mkdir -p "$BROWSER_HOME" "$FAKE_BIN"
cat > "$FAKE_BIN/gradle" <<'FAKE_GRADLE'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$SPHINX_GRADLE_LOG"
FAKE_GRADLE
chmod +x "$FAKE_BIN/gradle"
BROWSER_LOG="$TEST_ROOT/gradle.log"
HOME="$BROWSER_HOME" SHELL=/bin/bash PATH="$FAKE_BIN:$PATH" SPHINX_GRADLE_LOG="$BROWSER_LOG" "$INSTALLER" >/dev/null
grep -Fq ':connectors:slack:installSlackBrowser' "$BROWSER_LOG" || fail "Default install did not install Playwright Chromium."

printf '[sphinx-install-test] All installer tests passed.\n'
