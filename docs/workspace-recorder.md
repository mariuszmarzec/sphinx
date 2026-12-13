# Browser workspace recorder

Sphinx includes a provider-neutral Playwright recorder in
`:infrastructure:browser-recorder`. The first adapter targets Slack Lab.

## Requirements

- JDK 21 and the repository's Gradle wrapper.
- Playwright Chromium installed with
  `gradle :connectors:slack:installSlackBrowser`.
- A workspace account and permission to view the areas being captured.

## Start the Slack recorder

From the repository root:

```bash
gradle :connectors:slack:captureSlackWorkspace
```

Optional Gradle properties:

```bash
gradle :connectors:slack:captureSlackWorkspace \
  -PslackRecorderWorkspaceUrl=https://app.slack.com/client/T0CJ373PAR1 \
  -PslackRecorderWorkspaceId=T0CJ373PAR1 \
  -PslackRecorderProfile="$HOME/.local/share/sphinx/slack-workspace-recorder-profile" \
  -PslackRecorderOutput="$HOME/.local/share/sphinx/slack-workspace-recorder"
```

The first run opens a dedicated visible Chromium profile. Sign in to Slack in
that browser window and complete SSO/MFA there. Do not enter credentials or
one-time codes in the terminal. Once the target workspace is visible, type
`READY`. The profile is persistent: later runs reuse the same browser session
until Slack requires authentication again.

The default profile and output directories are under
`~/.local/share/sphinx` on Linux/WSL or `%LOCALAPPDATA%\Sphinx` on Windows.
They are deliberately separate from the user's normal Chrome profile and from
the repository.

## Capture UI states

The recorder captures the current rendered page only when it is on the
configured HTTPS Slack workspace route. Navigate manually through the UI,
then use the terminal prompt:

- `capture workspace-sidebar-expanded`
- `capture channel-details-open`
- `capture message-hover-actions`
- `capture emoji-picker-open`
- `capture emoji-picker-search-results`
- `capture thread-pane-open`
- `capture user-profile-popover`
- `capture user-profile-full`
- `capture search-modal-open`
- `capture search-filter-results`
- `capture composer-formatting-toolbar`
- `capture attachment-preview`

To capture a transition around a manually performed interaction, use
`begin <action-label>`, perform exactly one UI interaction in Chromium, then
type `finish`. This writes separate before/after DOM and screenshots and indexes
the action in the manifest. Example: `begin open-emoji-picker`, click the
reaction button in Slack, then `finish`.

These labels are examples, not claims that those states were captured. The
operator must navigate to each state. Capture is intentionally explicit and
scenario-driven; it does not crawl arbitrary links or click unknown controls.

Each state writes a rendered DOM HTML file and full-page screenshot. A manifest
indexes state labels, sanitized URLs and timestamps. Playwright also writes a
`trace.zip` on clean shutdown. Request/response metadata is limited to
allowlisted Slack hosts; query parameters, headers, cookies and response bodies
are not recorded.

## Safety and handling

- Capture is observational. Do not send/edit/delete messages, add/remove
  reactions, change read state, join channels, invite users or submit forms.
- The recorder does not export cookies or browser storage. The dedicated
  Chromium profile itself contains authentication material and must remain
  private.
- Raw HTML and screenshots may contain message bodies, names, email addresses
  and other workspace content. Keep raw captures local; do not commit or share
  them. Build sanitized fixtures separately after review.
- Do not use the personal Chrome profile or capture workspaces outside the
  configured host/path scope.
- If Slack signs out, complete sign-in manually in the recorder's browser and
  continue. Never bypass SSO, MFA or workspace access controls.

## Generic recorder API

Provider adapters create a `BrowserWorkspaceRecorderConfig` with an explicit
`WorkspaceUrlPolicy`, then call `BrowserWorkspaceRecorder.open`. The core
provides:

- a dedicated persistent Chromium context;
- explicit, scope-checked navigation;
- `captureCurrentState(label)` for DOM and screenshot evidence;
- `recordAction(label) { ... }` for provider-reviewed interactions with
  before/after snapshots;
- `beginManualAction(label)` / `finishManualAction()` for operator-driven
  interactions with before/after snapshots;
- a manifest, redacted URL metadata, console/page-error categories, safe
  request/response metadata and a Playwright trace.

The core rejects capture output/profile paths located inside a Git repository.
Its trace and raw DOM can still contain sensitive workspace data; local-only
storage is not equivalent to anonymization.

### Security hardening

The `WorkspaceUrlPolicy` provides origin/workspace allowlisting with:

- Host allowlist: exact hosts or `*.domain` suffix patterns
- Path prefix allowlist: segment-boundary matching (e.g., `/workspace/123` 
  does not match `/workspace/1234`)
- Redirect chain validation: all redirects in the chain must satisfy the 
  allowlist; redirect loops are detected and rejected
- Cross-origin redirect control: configurable via `allowCrossOriginRedirects`
- Maximum redirect limit: prevents infinite redirect loops

Query parameters, fragments, and credentials are stripped from manifest URLs
via `safeUrl()`. The `parseHttpsUrl` function:
- Rejects non-HTTPS URLs
- Rejects URLs with embedded credentials (userInfo)
- Rejects non-standard ports
- Rejects path traversal sequences (`.` and `..`)
- Rejects backslashes in paths

Provider adapters should use `safeUrl()` for all recorded URLs to ensure
secrets are never included in manifests or captured traces.

Provider-specific route discovery, UI selectors, read-only action definitions,
and completeness reporting belong in adapters, not in the generic recorder.


## Slack-first scenario checklist

The Slack adapter exposes `scenarios` in its interactive prompt. This prints the
operator-driven capture checklist covering workspace navigation, channels,
message hover/overflow controls, composer/formatting, emoji and reaction
pickers, threads, user profiles, search, attachments, overlays and keyboard
navigation.

For each item, use `begin <scenario-id>`, perform only the read-only UI step
described by the checklist, and use `finish`. The manifest will contain paired
before/after states and an action record. The checklist is deliberately
operator-driven: opening a channel or thread can affect unread state, so the
recorder does not automatically traverse those surfaces. Do not select
reactions, submit composer forms, edit/delete messages, mark items unread,
join channels or invite users.

This checklist is a coverage plan, not proof that the workspace was captured.
The manifest currently records states/actions that were actually captured;
uncaptured checklist items remain gaps until a separate coverage-reporting
step is delivered.

## Linux/WSL specifics

On Linux and WSL2, Playwright Chromium runs natively without sandboxing
restrictions. The recorder uses the system's libdrm, libgbm, and libasound2
libraries for GPU acceleration and audio. Ensure these are installed:

```bash
# Debian/Ubuntu
sudo apt-get install -y libnss3 libatk1.0-0 libatk-bridge2.0-0 \
    libcups2 libdrm2 libxkbcommon0 libxcomposite1 libxdamage1 \
    libxfixes3 libxrandr2 libgbm1 libasound2

# Fedora/RHEL
sudo dnf install -y nss atk at-spi2-atk cups drm \
    libxkbcommon libXcomposite libXdamage libXrandr \
    gbm alsa-lib
```

### WSL2 considerations

WSL2 includes a Linux kernel with full systemd support. The Chromium profile
and output directories live in the WSL filesystem (e.g.,
`~/./local/share/sphinx/`), not in the mounted Windows filesystem. This avoids
Windows file locking issues and ensures consistent performance.

If using WSLg (Windows Subsystem for Linux with GUI support), display
forwarding is automatic. For plain WSL2 without WSLg, use a remote desktop
solution or X server:

```bash
# Enable Wayland support (WSLg)
export WAYLAND_DISPLAY=wayland-0
export DISPLAY=$(grep -oP '(?<=LIBGL_ALWAYS_INDIRECT=).+' /etc/wsl.conf 2>/dev/null || echo '')

# Or use Xvfb for headless operation
export DISPLAY=:99
</code>
```

### Profile and output isolation

The recorder enforces that profile and output paths are outside Git
repositories. Attempting to configure a `--slackRecorderProfile` or
`--slackRecorderOutput` path inside the repository will cause immediate
rejection. This prevents accidental exposure of cookies, tokens, or workspace
content through version control.

**Important:** Even with external storage, the Chromium profile and output
directories contain authentication data (cookies, localStorage, IndexedDB) and
workspace content (screenshots, HTML). Treat them as private:

- Add to `.gitignore`: `~/.local/share/sphinx/slack-workspace-recorder*/*`
- Use `.git/info/exclude` or global exclude for system paths
- Consider encrypting backups or using a secrets manager
