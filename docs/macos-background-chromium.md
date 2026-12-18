# macOS background Slack Chromium

The Slack connector normally starts a visible persistent Chromium context directly through Playwright. On macOS, the initial app launch can activate Chromium and steal focus from the application the operator is using.

An opt-in alternative uses macOS Launch Services to open a dedicated instance of the Playwright-bundled Chromium app with `open -n -g` (new instance, background launch, not hidden), then attaches Playwright to the same persistent profile over Chrome DevTools Protocol (CDP).

## Configuration

The default remains unchanged:

```json
{
  "slack": {
    "headless": false,
    "macOsBackgroundLaunch": false
  }
}
```

To try background launch on macOS:

```json
{
  "slack": {
    "headless": false,
    "macOsBackgroundLaunch": true
  }
}
```

The option is rejected when `headless=true` or when using a synthetic mock fixture. It is not enabled by default.

## Lifecycle and safety

- Launch Services receives `open -n -g -a <Chromium.app>`; Sphinx does not request hidden mode and does not use Accessibility APIs.
- Chromium receives the dedicated Sphinx `user-data-dir`, `--remote-debugging-address=127.0.0.1` and `--remote-debugging-port=0`. CDP is not exposed on the LAN.
- Sphinx attaches to the default persistent BrowserContext. The existing cookies, local storage, login and other profile data are retained.
- The CDP connection is configured as local and with `noDefaults=true`, so Playwright does not apply its default context overrides to the operator's persistent browser settings.
- A live local `SingletonLock` must be verified before an existing `DevToolsActivePort` is trusted. A profile owned by another host, an unreadable lock, or a live process without a usable CDP endpoint causes a fail-closed error; Sphinx will not start a second Chromium against that profile.
- Stale Chromium singleton metadata is removed only after the lock is proven stale for this host. Sphinx does not delete cookies, local storage, history, preferences or other profile contents.
- Popup handling remains scoped to popups created by the Sphinx-managed page during watcher scans. Unrelated pages are not closed.
- Recovery and explicit reset close the Sphinx-owned Chromium process while retaining the profile, then reconnect on the next scan.

## CDP trade-off

Playwright documents CDP attachment as significantly lower fidelity than its native Playwright browser protocol. The option therefore remains opt-in until the full Sphinx test suite and macOS focus smoke test pass on the target environment. Do not silently enable it for Windows/Linux or for profiles shared with another browser owner.

## Verification

The hosted macOS workflow `.github/workflows/macos-background-browser.yml` (added in PR #284 and narrowed in PR #286) is a hard CI check for the CDP lifecycle and actual Launch Services `open -n -g` start. It deliberately does not claim to verify foreground preservation:

```sh
./gradlew :connectors:slack:installSlackBrowser --no-daemon --console=plain
./gradlew :connectors:slack:test \
  --tests "dev.mariusz.sphinx.connectors.slack.MacOsBackgroundChromiumLauncherTest" \
  --no-daemon --console=plain
```

GitHub-hosted macOS runners used by this repository do not expose a usable interactive frontmost application to `NSWorkspace`; the AppKit foreground probe timed out there even before launching Chromium. The hosted workflow therefore verifies CDP, persistent context and popup lifecycle, but it does not claim that foreground preservation has passed.

Run the separate focus test from an interactive Terminal session on a real Mac:

```sh
bash scripts/test-macos-background-focus.sh
```

The script sets `SPHINX_INTERACTIVE_MACOS=true`. The test compares `NSWorkspace.shared.frontmostApplication` before and after launching the visible Chromium app using `open -n -g`. It fails if no frontmost application can be read; it is not silently skipped. Keep `macOsBackgroundLaunch` disabled until this check passes on the target Mac.
