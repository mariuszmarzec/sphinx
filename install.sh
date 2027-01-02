#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

say() { printf '[sphinx-install] %s\n' "$1"; }
fail() { printf '[sphinx-install] ERROR: %s\n' "$1" >&2; exit 1; }
usage() {
  cat <<'USAGE'
Usage: ./install.sh [--mock] [--skip-browser] [--no-mcp]
Initializes split Sphinx app/workspace configuration, installs Playwright Chromium,
and registers the 'sphinx' command in ~/.local/bin.
Options:
  --mock          Use the synthetic workspace fixture on a fresh install.
  --skip-browser  Skip the Playwright Chromium installation task.
  --no-mcp        Keep the local MCP host disabled (enabled by default).
  -h, --help      Show this help.
Existing app and workspace settings are preserved. Legacy combined sphinx.json
files are split into sphinx.json (app settings) and workspace.json.
USAGE
}

CONFIG_KIND=example
INSTALL_BROWSER=true
ENABLE_MCP=true
while (($# > 0)); do
  case "$1" in
    --mock) CONFIG_KIND=mock ;;
    --skip-browser) INSTALL_BROWSER=false ;;
    --no-mcp) ENABLE_MCP=false ;;
    -h|--help) usage; exit 0 ;;
    *) fail "Unknown option: $1 (use --help for usage)." ;;
  esac
  shift
done

SCRIPT_DIR="$(cd -- "$(dirname -- "$0")" && pwd -P)"
GRADLEW="${SPHINX_GRADLEW:-$SCRIPT_DIR/gradlew}"
MIGRATOR="$SCRIPT_DIR/scripts/migrate-sphinx-workspace-config.py"
command -v python3 >/dev/null 2>&1 || fail "python3 is required."
[[ -f "$MIGRATOR" ]] || fail "Workspace migrator is missing: $MIGRATOR"

OS_NAME="$(uname -s 2>/dev/null || printf unknown)"
IS_WINDOWS=false
case "$OS_NAME" in
  MINGW*|MSYS*|CYGWIN*)
    IS_WINDOWS=true
    [[ -n "${LOCALAPPDATA:-}" ]] || fail "LOCALAPPDATA is not set. Run the installer from Windows Git Bash."
    command -v cygpath >/dev/null 2>&1 || fail "cygpath is required when installing from Windows Git Bash."
    DEFAULT_SPHINX_DIR="$(cygpath -u "$LOCALAPPDATA")/Sphinx"
    CONFIG_DIR="$(cygpath -u "${SPHINX_CONFIG_DIR:-$DEFAULT_SPHINX_DIR}")"
    APP_DATA_DIR="$(cygpath -u "${SPHINX_DATA_DIR:-$CONFIG_DIR}")"
    LEGACY_CONFIG_FILE=""
    CONFIG_DIR="$(mkdir -p "$CONFIG_DIR" && cd -- "$CONFIG_DIR" && pwd -P)"
    APP_DATA_DIR="$(mkdir -p "$APP_DATA_DIR" && cd -- "$APP_DATA_DIR" && pwd -P)"
    export SPHINX_CONFIG_DIR="$(cygpath -w "$CONFIG_DIR")"
    export SPHINX_DATA_DIR="$(cygpath -w "$APP_DATA_DIR")"
    ;;
  *)
    DEFAULT_SPHINX_CONFIG_DIR="$HOME/.config/sphinx"
    DEFAULT_SPHINX_DATA_DIR="$HOME/.local/share/sphinx"
    CONFIG_DIR="${SPHINX_CONFIG_DIR:-$DEFAULT_SPHINX_CONFIG_DIR}"
    APP_DATA_DIR="${SPHINX_DATA_DIR:-$DEFAULT_SPHINX_DATA_DIR}"
    if [[ -n "${SPHINX_CONFIG_DIR:-}" ]]; then LEGACY_CONFIG_FILE=""; else LEGACY_CONFIG_FILE="$APP_DATA_DIR/sphinx.json"; fi
    mkdir -p "$CONFIG_DIR" "$APP_DATA_DIR"
    CONFIG_DIR="$(cd -- "$CONFIG_DIR" && pwd -P)"
    APP_DATA_DIR="$(cd -- "$APP_DATA_DIR" && pwd -P)"
    export SPHINX_CONFIG_DIR="$CONFIG_DIR"
    export SPHINX_DATA_DIR="$APP_DATA_DIR"
    ;;
esac

APP_CONFIG="$CONFIG_DIR/sphinx.json"
WORKSPACE_CONFIG="$CONFIG_DIR/workspace.json"
APP_TEMPLATE="$SCRIPT_DIR/config/sphinx.example.json"
WORKSPACE_TEMPLATE="$SCRIPT_DIR/config/sphinx.workspace.example.json"
if [[ "$CONFIG_KIND" == mock ]]; then
  WORKSPACE_TEMPLATE="$SCRIPT_DIR/config/sphinx.workspace.mock.json"
fi
[[ -f "$APP_TEMPLATE" && -f "$WORKSPACE_TEMPLATE" ]] || fail "App/workspace configuration templates are missing."

mkdir -p "$CONFIG_DIR" "$APP_DATA_DIR"
if [[ "$IS_WINDOWS" == false ]]; then chmod 700 "$CONFIG_DIR"; fi

# Preserve the previous Linux/WSL location when upgrading older installs.
if [[ ! -e "$APP_CONFIG" && -n "$LEGACY_CONFIG_FILE" && -f "$LEGACY_CONFIG_FILE" ]]; then
  mv -- "$LEGACY_CONFIG_FILE" "$APP_CONFIG"
  chmod 600 "$APP_CONFIG"
  say "Recovered legacy config from $LEGACY_CONFIG_FILE"
fi

if [[ ! -e "$APP_CONFIG" ]]; then
  cp -- "$APP_TEMPLATE" "$APP_CONFIG"
  say "Created app configuration: $APP_CONFIG"
elif [[ ! -f "$APP_CONFIG" || -L "$APP_CONFIG" ]]; then
  fail "App config path exists but is not a regular file: $APP_CONFIG"
else
  say "Keeping existing app configuration: $APP_CONFIG"
fi

if [[ ! -e "$WORKSPACE_CONFIG" ]]; then
  HAS_LEGACY_SLACK="$(python3 - "$APP_CONFIG" <<'PY'
import json, sys
try:
    with open(sys.argv[1], encoding="utf-8") as source:
        value = json.load(source)
    print("true" if isinstance(value, dict) and isinstance(value.get("slack"), dict) else "false")
except Exception:
    raise SystemExit(2)
PY
  )" || fail "App config is not valid JSON."
  if [[ "$HAS_LEGACY_SLACK" == true ]]; then
    say "Migrating legacy combined config to workspace.json..."
    python3 "$MIGRATOR" --source "$APP_CONFIG" --output "$WORKSPACE_CONFIG" --apply --prune-source
  else
    cp -- "$WORKSPACE_TEMPLATE" "$WORKSPACE_CONFIG"
    say "Created workspace configuration: $WORKSPACE_CONFIG"
  fi
elif [[ ! -f "$WORKSPACE_CONFIG" || -L "$WORKSPACE_CONFIG" ]]; then
  fail "Workspace config path exists but is not a regular file: $WORKSPACE_CONFIG"
else
  say "Keeping existing workspace configuration: $WORKSPACE_CONFIG"
  # A previous manual migration may have written workspace.json without pruning
  # the old combined app file. Prune only after proving the migrated data matches.
  HAS_LEGACY_SLACK="$(python3 - "$APP_CONFIG" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as source:
    value = json.load(source)
print("true" if isinstance(value, dict) and isinstance(value.get("slack"), dict) else "false")
PY
  )" || fail "App config is not valid JSON."
  if [[ "$HAS_LEGACY_SLACK" == true ]]; then
    python3 - "$SCRIPT_DIR" "$APP_CONFIG" "$WORKSPACE_CONFIG" <<'PY'
import importlib.util, json, sys
root, app_path, workspace_path = sys.argv[1:]
spec = importlib.util.spec_from_file_location(
    "sphinx_workspace_migrator",
    root + "/scripts/migrate-sphinx-workspace-config.py",
)
module = importlib.util.module_from_spec(spec)
assert spec and spec.loader
spec.loader.exec_module(module)
with open(app_path, encoding="utf-8") as source:
    app = json.load(source)
with open(workspace_path, encoding="utf-8") as source:
    workspace = json.load(source)
expected = module.migrate_document(app)
for section in ("workspace", "intake", "security"):
    actual_section = workspace.get(section)
    if not isinstance(actual_section, dict):
        raise SystemExit(f"Cannot prune legacy app config: workspace.json has no {section} object.")
    for key, value in expected[section].items():
        if actual_section.get(key) != value:
            raise SystemExit(
                f"Cannot prune legacy app config: workspace.json {section}.{key} "
                "does not match the legacy source. Reconcile manually; no config was changed."
            )
PY
    say "Pruning duplicate legacy Slack fields after checking workspace.json matches..."
    python3 "$MIGRATOR" --source "$APP_CONFIG" --output "$WORKSPACE_CONFIG" --apply --prune-source-only
  fi
fi

python3 - "$APP_CONFIG" "$WORKSPACE_CONFIG" "$ENABLE_MCP" <<'PY'
import json, os, stat, sys, tempfile
app_path, workspace_path, enabled_arg = sys.argv[1:]
with open(app_path, encoding="utf-8") as source:
    app = json.load(source)
with open(workspace_path, encoding="utf-8") as source:
    workspace = json.load(source)
if not isinstance(app, dict):
    raise SystemExit("sphinx.json must contain a JSON object")
if not isinstance(workspace, dict) or workspace.get("schemaVersion") != 1:
    raise SystemExit("workspace.json must be a schemaVersion 1 object")
if "slack" in app:
    raise SystemExit("Legacy Slack settings remain in sphinx.json; migrate them before installing.")
if "workspace" not in workspace or "security" not in workspace:
    raise SystemExit("workspace.json is missing workspace/security sections")
mcp = app.setdefault("mcp", {})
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

def private_atomic_write(path, document):
    directory = os.path.dirname(path)
    fd, temporary = tempfile.mkstemp(prefix=".sphinx-config.", dir=directory, text=True)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as target:
            json.dump(document, target, indent=2, ensure_ascii=False)
            target.write("\n")
            target.flush()
            os.fsync(target.fileno())
        try:
            os.chmod(temporary, stat.S_IRUSR | stat.S_IWUSR)
        except OSError:
            pass
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)

private_atomic_write(app_path, app)
try:
    os.chmod(workspace_path, 0o600)
except OSError:
    pass
PY
chmod 600 "$APP_CONFIG" "$WORKSPACE_CONFIG"
say "App config: $APP_CONFIG"
say "Workspace config: $WORKSPACE_CONFIG"
say "Local MCP host is $([[ "$ENABLE_MCP" == true ]] && printf enabled || printf disabled)"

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

if [[ "$IS_WINDOWS" == false ]]; then
  SHELL_NAME="$(basename "${SHELL:-}")"
  case "$SHELL_NAME" in
    zsh) SHELL_RC="$HOME/.zshrc" ;;
    bash) SHELL_RC="$HOME/.bashrc" ;;
    *) SHELL_RC="" ;;
  esac
  if [[ -n "$SHELL_RC" ]]; then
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
    say 'Add this to your shell startup file: export PATH="$HOME/.local/bin:$PATH"'
  fi
else
  say "For Windows Git Bash, add $HOME/.local/bin to PATH if the 'sphinx' command is not found."
fi

if [[ "$INSTALL_BROWSER" == true ]]; then
  [[ -x "$GRADLEW" ]] || fail "Gradle Wrapper is missing or not executable: $GRADLEW."
  [[ -f "$SCRIPT_DIR/gradle/wrapper/gradle-wrapper.jar" && -f "$SCRIPT_DIR/gradle/wrapper/gradle-wrapper.properties" ]] || fail "Gradle Wrapper files are incomplete."
  command -v java >/dev/null 2>&1 || fail "Java 21+ was not found on PATH."
  say "Installing Playwright Chromium with the Gradle Wrapper..."
  (cd "$SCRIPT_DIR" && "$GRADLEW" :connectors:slack:installSlackBrowser --no-daemon --console=plain)
else
  say "Skipping Playwright Chromium installation (--skip-browser)."
fi
say "Install complete."
say "Open a new terminal (or run: source ~/.zshrc) and start Desktop + MCP with: sphinx"
say "MCP endpoint: http://127.0.0.1:38700/mcp"
say "Set workspace.name, workspace.url, workspace.id and workspace.currentUserId in $WORKSPACE_CONFIG."
