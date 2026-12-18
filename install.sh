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
Usage: ./install.sh [--mock] [--skip-browser] [--no-mcp]

Initializes Sphinx, installs the persistent MCP token, installs Playwright
Chromium, and registers the 'sphinx' command in ~/.local/bin.

Options:
  --mock          Use config/sphinx.mock.json on a fresh install.
  --skip-browser  Skip the Playwright Chromium installation task.
  --no-mcp        Keep the local MCP host disabled (enabled by default).
  -h, --help      Show this help.

The installer is safe to re-run: non-MCP configuration values and existing
tokens are preserved. On Linux/WSL it migrates the legacy config only when the
new config does not already exist.
USAGE
}

CONFIG_KIND="example"
INSTALL_BROWSER=true
ENABLE_MCP=true

while (($# > 0)); do
  case "$1" in
    --mock)
      CONFIG_KIND="mock"
      ;;
    --skip-browser)
      INSTALL_BROWSER=false
      ;;
    --no-mcp)
      ENABLE_MCP=false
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
GRADLEW="${SPHINX_GRADLEW:-$SCRIPT_DIR/gradlew}"
[[ -f "$SCRIPT_DIR/scripts/sphinx.sh" ]] || fail "Launcher not found: $SCRIPT_DIR/scripts/sphinx.sh"
command -v python3 >/dev/null 2>&1 || fail "python3 is required to safely merge MCP settings into sphinx.json."
command -v openssl >/dev/null 2>&1 || fail "openssl is required to generate the persistent MCP token."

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
      fail "LOCALAPPDATA is not set. Run the installer from Windows Git Bash."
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

# Enable the local MCP host by default while preserving every unrelated user
# setting. --no-mcp is the explicit opt-out.
python3 - "$CONFIG_FILE" "$ENABLE_MCP" <<'PY'
import json
import os
import sys
import tempfile

path, enabled_arg = sys.argv[1:]
with open(path, "r", encoding="utf-8") as source:
    config = json.load(source)
if not isinstance(config, dict):
    raise SystemExit("sphinx.json must contain a JSON object")

mcp = config.setdefault("mcp", {})
if not isinstance(mcp, dict):
    raise SystemExit("sphinx.json field 'mcp' must be a JSON object")

mcp["enabled"] = enabled_arg == "true"
mcp.setdefault("port", 38700)
mcp.setdefault("endpointPath", "/mcp")
mcp.setdefault("maxSessions", 128)
mcp.setdefault("sessionIdleTimeoutMillis", 1800000)
mcp.setdefault("maxRequestBodySize", 1048576)
if not isinstance(mcp.get("providers"), list):
    mcp["providers"] = ["slack"]

directory = os.path.dirname(path)
fd, temporary = tempfile.mkstemp(prefix=".sphinx.json.", dir=directory, text=True)
try:
    with os.fdopen(fd, "w", encoding="utf-8") as target:
        json.dump(config, target, indent=2, ensure_ascii=False)
        target.write("\n")
    try:
        os.chmod(temporary, 0o600)
    except OSError:
        pass
    os.replace(temporary, path)
finally:
    if os.path.exists(temporary):
        os.unlink(temporary)
PY
chmod 600 "$CONFIG_FILE"
say "Local MCP host is $([[ "$ENABLE_MCP" == true ]] && printf enabled || printf disabled) in $CONFIG_FILE"

if [[ -s "$TOKEN_FILE" ]]; then
  if ! LC_ALL=C awk 'NR == 1 { valid = (length($0) >= 32 && $0 !~ /[^ -~]/) } END { exit !(NR == 1 && valid) }' "$TOKEN_FILE"; then
    fail "Existing MCP token must contain at least 32 printable ASCII characters on one line: $TOKEN_FILE"
  fi
  if [[ "$IS_WINDOWS" == false ]]; then
    chmod 600 "$TOKEN_FILE"
  fi
  say "Keeping existing MCP token: $TOKEN_FILE"
else
  TOKEN_TMP="$(mktemp "$TOKEN_FILE.tmp.XXXXXX")"
  cleanup() {
    if [[ -n "${TOKEN_TMP:-}" && -e "$TOKEN_TMP" ]]; then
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

# Install a stable command that points at this checkout. Do not silently
# replace an unrelated executable with the same name.
BIN_DIR="$HOME/.local/bin"
COMMAND_PATH="$BIN_DIR/sphinx"
mkdir -p "$BIN_DIR"
if [[ -e "$COMMAND_PATH" && ! -f "$COMMAND_PATH" ]]; then
  fail "Cannot install the sphinx command: $COMMAND_PATH exists and is not a regular file."
fi
if [[ -f "$COMMAND_PATH" ]] && ! grep -Fq '# Installed by Sphinx install.sh' "$COMMAND_PATH"; then
  fail "Refusing to overwrite an existing unrelated command: $COMMAND_PATH"
fi
COMMAND_TMP="$(mktemp "$BIN_DIR/.sphinx.XXXXXX")"
{
  printf '#!/usr/bin/env bash\n'
  printf '# Installed by Sphinx install.sh; do not edit.\n'
  printf 'exec bash '
  printf '%q' "$SCRIPT_DIR/scripts/sphinx.sh"
  printf ' "$@"\n'
} > "$COMMAND_TMP"
chmod 755 "$COMMAND_TMP"
mv -f -- "$COMMAND_TMP" "$COMMAND_PATH"
say "Installed command: $COMMAND_PATH"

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

    if ! grep -Fq '# >>> Sphinx CLI PATH >>>' "$SHELL_RC" 2>/dev/null; then
      cat >> "$SHELL_RC" <<'SPHINX_PATH_CONFIG'

# >>> Sphinx CLI PATH >>>
export PATH="$HOME/.local/bin:$PATH"
# <<< Sphinx CLI PATH <<<
SPHINX_PATH_CONFIG
      say "Added ~/.local/bin to PATH in $SHELL_RC"
    else
      say "Sphinx CLI PATH is already configured in $SHELL_RC"
    fi
  else
    say 'Add this to your shell startup file to use the sphinx command:'
    say '  export PATH="$HOME/.local/bin:$PATH"'
  fi
else
  say "For Windows Git Bash, add $HOME/.local/bin to PATH if the 'sphinx' command is not found."
fi

if [[ "$INSTALL_BROWSER" == true ]]; then
  [[ -x "$GRADLEW" ]] || fail "Gradle Wrapper is missing or not executable: $GRADLEW."
  [[ -f "$SCRIPT_DIR/gradle/wrapper/gradle-wrapper.jar" && -f "$SCRIPT_DIR/gradle/wrapper/gradle-wrapper.properties" ]] || fail "Gradle Wrapper files are incomplete in $SCRIPT_DIR/gradle/wrapper."
  command -v java >/dev/null 2>&1 || fail "Java 21+ was not found on PATH."
  say "Installing Playwright Chromium with the Gradle Wrapper..."
  (cd "$SCRIPT_DIR" && "$GRADLEW" :connectors:slack:installSlackBrowser --no-daemon --console=plain)
else
  say "Skipping Playwright Chromium installation (--skip-browser)."
fi

say "Install complete."
say "Open a new terminal (or run: source ~/.zshrc) and start Desktop + MCP with: sphinx"
say "MCP endpoint: http://127.0.0.1:38700/mcp"
say "Edit $CONFIG_FILE and replace Slack workspace/user placeholders and unverified selector values before enabling live collection."
