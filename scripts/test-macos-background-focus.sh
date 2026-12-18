#!/usr/bin/env bash
set -euo pipefail

if [[ "$(uname -s)" != "Darwin" ]]; then
  echo "This focus check must run on macOS." >&2
  exit 2
fi

export SPHINX_INTERACTIVE_MACOS=true

./gradlew :connectors:slack:installSlackBrowser --no-daemon --console=plain
./gradlew :connectors:slack:test \
  --tests "dev.mariusz.sphinx.connectors.slack.MacOsBackgroundLaunchFocusTest" \
  --no-daemon \
  --console=plain
