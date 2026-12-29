#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
MODE="${1:-offline}"
if [[ $# -gt 0 ]]; then
  shift
fi

case "$MODE" in
  offline)
    python3 "$ROOT_DIR/scripts/check-slack-e2e-coverage.py"
    exec "$ROOT_DIR/gradlew" check assemble \
      --rerun-tasks \
      --no-build-cache \
      --max-workers=1 \
      --console=plain \
      "$@"
    ;;
  live)
    exec "$ROOT_DIR/gradlew" :app:desktop:liveSlackE2E \
      --console=plain \
      "$@"
    ;;
  *)
    echo "Usage: $0 [offline|live] [Gradle options]" >&2
    echo "Offline: runs the complete deterministic test/check/assemble suite." >&2
    echo "Live: pass -PslackLiveE2EConfig=..., -PslackLiveE2EWorkspaceId=..., and -PslackLiveE2EScenario=..." >&2
    exit 2
    ;;
esac
