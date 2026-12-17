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

The recorder commands in this document remain observational capture tools. The operator has separately authorized full product integration testing in the synthetic Sphinx Lab workspace; that authorization does not change this recorder's read-only policy. Use the [live Sphinx E2E runbook](live-slack-e2e-runbook.md) for supported Desktop/MCP write operations.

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

## Sanitize local captures for offline fixtures

Raw captures contain private workspace content and must stay local. The sanitizer
keeps DOM structure and approved selector metadata while replacing visible text,
dynamic identifiers and workspace-specific labels. It intentionally excludes
screenshots, Playwright traces, browser profiles and network metadata.

Run it against a completed capture, writing to a new sibling directory:

```bash
gradle :connectors:slack:sanitizeSlackWorkspaceCapture \
  -PslackCaptureInput="$HOME/.local/share/sphinx/slack-workspace-recorder-v11" \
  -PslackCaptureOutput="$HOME/.local/share/sphinx/slack-workspace-fixtures-v11"
```

The output directory must not already exist. The input and output directories
must be separate and must not contain one another. Review the generated fixture
bundle before committing it; never commit the raw capture or its trace.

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
