#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

say() {
  printf '[sphinx-install] %s\n' "$1"
}

fail() {
  printf '[sphinx-install] ERROR: %s\n' "$1" >&2
  exit 1
}

usage() {
  cat <<'USAGE'
Usage: ./install.sh [--mock] [--skip-browser]

Initializes the per-user Sphinx configuration and persistent MCP token.
By default it also installs the Playwright Chromium browser through Gradle.

Options:
  --mock          Use config/sphinx.mock.json on a fresh install.
  --skip-browser  Skip the Gradle Playwright Chromium installation task.
  -h, --help      Show this help.

The installer is safe to re-run: existing configuration and MCP tokens are
preserved. On Linux/WSL it migrates the legacy config only when the new config
does not already exist.
USAGE
}

CONFIG_KIND="example"
INSTALL_BROWSER=true

while (($# > 0)); do
  case "$1" in
    --mock)
      CONFIG_KIND="mock"
      ;;
    --skip-browser)
      INSTALL_BROWSER=false
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      fail "Unknown option: $1 (use --help for usage)."
      ;;
  esac
  shift
done

SCRIPT_DIR="$(cd -- "$(dirname -- "$0")" && pwd -P)"
if [[ "$CONFIG_KIND" == "mock" ]]; then
  CONFIG_SOURCE="$SCRIPT_DIR/config/sphinx.mock.json"
else
  CONFIG_SOURCE="$SCRIPT_DIR/config/sphinx.example.json"
fi

[[ -f "$CONFIG_SOURCE" ]] || fail "Config template not found: $CONFIG_SOURCE"

OS_NAME="$(uname -s 2>/dev/null || printf unknown)"
IS_WINDOWS=false
LEGACY_CONFIG_FILE=""

case "$OS_NAME" in
  MINGW*|MSYS*|CYGWIN*)
    IS_WINDOWS=true
    if [[ ! -v LOCALAPPDATA || -z "$LOCALAPPDATA" ]]; then
      fail "LOCALAPPDATA is not set. Run the installer from Git Bash on Windows."
    fi
    command -v cygpath >/dev/null 2>&1 || fail "cygpath is required when installing from Windows Git Bash."
    APP_DATA_DIR="$(cygpath -u "$LOCALAPPDATA")/Sphinx"
    CONFIG_DIR="$APP_DATA_DIR"
    ;;
  *)
    CONFIG_DIR="$HOME/.config/sphinx"
    APP_DATA_DIR="$HOME/.local/share/sphinx"
    LEGACY_CONFIG_FILE="$APP_DATA_DIR/sphinx.json"
    ;;
esac

CONFIG_FILE="$CONFIG_DIR/sphinx.json"
TOKEN_FILE="$CONFIG_DIR/mcp-token"

mkdir -p "$CONFIG_DIR" "$APP_DATA_DIR"
if [[ "$IS_WINDOWS" == false ]]; then
  chmod 700 "$CONFIG_DIR"
fi

if [[ -f "$CONFIG_FILE" ]]; then
  say "Keeping existing config: $CONFIG_FILE"
elif [[ -e "$CONFIG_FILE" || -L "$CONFIG_FILE" ]]; then
  fail "Config path exists but is not a regular file: $CONFIG_FILE"
elif [[ -n "$LEGACY_CONFIG_FILE" && -f "$LEGACY_CONFIG_FILE" ]]; then
  mv -- "$LEGACY_CONFIG_FILE" "$CONFIG_FILE"
  chmod 600 "$CONFIG_FILE"
  say "Migrated existing config from $LEGACY_CONFIG_FILE"
else
  cp -- "$CONFIG_SOURCE" "$CONFIG_FILE"
  chmod 600 "$CONFIG_FILE"
  say "Created config from config/sphinx.$CONFIG_KIND.json at $CONFIG_FILE"
fi

if [[ -n "$LEGACY_CONFIG_FILE" && -f "$LEGACY_CONFIG_FILE" && -f "$CONFIG_FILE" ]]; then
  say "Both old and new config files exist; the new config was kept and the legacy file was left untouched."
fi

if [[ -s "$TOKEN_FILE" ]]; then
  if ! LC_ALL=C awk 'NR == 1 { valid = (length($0) >= 32 && $0 !~ /[^ -~]/) } END { exit !(NR == 1 && valid) }' "$TOKEN_FILE"; then
    fail "Existing MCP token must contain at least 32 printable ASCII characters on one line: $TOKEN_FILE"
  fi
  if [[ "$IS_WINDOWS" == false ]]; then
    chmod 600 "$TOKEN_FILE"
  fi
  say "Keeping existing MCP token: $TOKEN_FILE"
else
  command -v openssl >/dev/null 2>&1 || fail "openssl is required to generate the persistent MCP token."
  TOKEN_TMP="$(mktemp "$TOKEN_FILE.tmp.XXXXXX")"
  cleanup() {
    if [[ -n "$TOKEN_TMP" && -e "$TOKEN_TMP" ]]; then
      rm -f -- "$TOKEN_TMP"
    fi
  }
  trap cleanup EXIT
  (umask 077; openssl rand -hex 32 > "$TOKEN_TMP")
  chmod 600 "$TOKEN_TMP"
  mv -f -- "$TOKEN_TMP" "$TOKEN_FILE"
  TOKEN_TMP=""
  say "Generated persistent MCP token at $TOKEN_FILE (the token value is never printed)."
fi

SHELL_NAME=""
if [[ -v SHELL ]]; then
  SHELL_NAME="$(basename "$SHELL")"
fi

if [[ "$IS_WINDOWS" == false ]]; then
  SHELL_RC=""
  case "$SHELL_NAME" in
    zsh) SHELL_RC="$HOME/.zshrc" ;;
    bash) SHELL_RC="$HOME/.bashrc" ;;
  esac

  if [[ -n "$SHELL_RC" ]]; then
    if grep -Fq '# >>> Sphinx MCP token >>>' "$SHELL_RC" 2>/dev/null; then
      say "Sphinx MCP token loading is already present in $SHELL_RC"
    elif grep -Fq 'SPHINX_MCP_AUTH_TOKEN' "$SHELL_RC" 2>/dev/null; then
      say "A custom SPHINX_MCP_AUTH_TOKEN setting already exists in $SHELL_RC; leaving it untouched."
    else
      cat >> "$SHELL_RC" <<'SPHINX_SHELL_CONFIG'

# >>> Sphinx MCP token >>>
if [[ -r "$HOME/.config/sphinx/mcp-token" ]]; then
  export SPHINX_MCP_AUTH_TOKEN="$(< "$HOME/.config/sphinx/mcp-token")"
fi
# <<< Sphinx MCP token <<<
SPHINX_SHELL_CONFIG
      say "Added persistent MCP token loading to $SHELL_RC"
    fi
  else
    say 'To expose the MCP token in your shell, run:'
    say '  export SPHINX_MCP_AUTH_TOKEN="$(cat "$HOME/.config/sphinx/mcp-token")"'
  fi
else
  say "For Windows PowerShell, load the persistent token with:"
  say '  $env:SPHINX_MCP_AUTH_TOKEN = (Get-Content -Raw "$env:LOCALAPPDATA\Sphinx\mcp-token").Trim()'
fi

if [[ "$INSTALL_BROWSER" == true ]]; then
  command -v gradle >/dev/null 2>&1 || fail "Gradle was not found. Install Gradle or rerun with --skip-browser to initialize config only."
  say "Installing Playwright Chromium..."
  (cd "$SCRIPT_DIR" && gradle :connectors:slack:installSlackBrowser)
else
  say "Skipping Playwright Chromium installation (--skip-browser)."
fi

say "Sphinx setup is ready."
say "Edit $CONFIG_FILE and replace the Slack workspace/user values and selector placeholders before starting the watcher."
say "Start Sphinx with: gradle :app:desktop:run"
