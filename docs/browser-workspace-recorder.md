# Authenticated browser workspace recorder

The browser recorder provides a provider-neutral Playwright lifecycle with a small provider adapter contract. Provider adapters describe safe workspace URLs, expose named capture scenarios, and classify actions as read-only, state-changing, forbidden, or unknown. The generic recorder enforces the declared scenario classification at manual capture start and finish. Unknown actions are never treated as read-only.

The generic recorder does not expose a Playwright `Page`, a click API, a programmatic action callback, or a post-start navigation method. An optional initial workspace URL is validated and opened during `BrowserWorkspaceRecorder.open()`; after startup the API can only capture states and manage the declared manual scenario lifecycle. The visible authenticated browser remains an operator-trust boundary: the recorder cannot technically prevent a human from clicking a mutation control in the provider UI. Follow only the catalogued READ_ONLY instruction for the active scenario; never send/edit/delete messages, add/remove reactions, alter read state, join channels, or invite users. Do not treat the scenario label as proof of the actual human interaction.

The Slack adapter is the reference implementation. The generic recorder core does not contain Slack routes, selectors, channel IDs, message IDs, or action names.

## Linux and WSL setup

Use a Linux checkout and the repository Gradle wrapper:

\`\`\`bash
./gradlew :connectors:slack:installSlackBrowser
\`\`\`

The interactive Slack recorder launches a headed Chromium window. Complete Slack sign-in, SSO, or MFA in that browser window; never paste passwords or one-time codes into the terminal. WSL users need a working graphical session (for example, WSLg) for headed Chromium.

The defaults are intentionally outside the checkout:

- Browser profile: \`~/.local/share/sphinx/slack-workspace-recorder-profile\`
- Raw capture: \`~/.local/share/sphinx/slack-workspace-recorder\`

Override them only with private local paths:

\`\`\`bash
./gradlew :connectors:slack:captureSlackWorkspace \
  -PslackRecorderWorkspaceUrl=https://app.slack.com/client/T0CJ373PAR1 \
  -PslackRecorderWorkspaceId=T0CJ373PAR1 \
  -PslackRecorderProfile="$HOME/.local/share/sphinx/slack-workspace-recorder-profile" \
  -PslackRecorderOutput="$HOME/.local/share/sphinx/slack-workspace-recorder" \
  -PslackRecorderAuthHosts=accounts.example.com,login.identity.example.com
\`\`\`

The profile and output directories must be separate, must not be inside any Git repository, and must not contain one another. The recorder applies owner-only directory permissions where the filesystem supports POSIX permissions.

Redirects to other hosts are blocked before navigation. SSO/authentication hosts are **not** allowed by default. Add only the exact HTTPS host names required by your identity provider using `-PslackRecorderAuthHosts=host1.example.com,host2.example.com`; wildcards are supported only when explicitly supplied. Auth hosts permit login navigation but never count as a workspace page and cannot be captured. Return to the configured Slack workspace before starting any scenario.

## Interactive capture workflow

After the browser displays the configured workspace, type \`READY\` in the terminal. List the reviewed scenario catalogue:

\`\`\`text
scenarios
scenario report
\`\`\`

For each safe UI state:

1. Type \`scenario start <id>\`.
2. Perform only the read-only UI navigation described by that scenario.
3. Type \`scenario finish\`.
4. Use \`scenario report\` to see captured, skipped, interrupted, and not-started scenarios.

Use \`scenario skip <id> <reason>\` to record a state that is unavailable or unsafe. The recorder never sends, edits, deletes, reacts, joins, invites, or changes read state on the operator's behalf. Opening a conversation or thread can itself affect unread state; skip it unless the operator has confirmed that opening it is safe.

The progress file is local to the raw capture directory. It records scenario status and attempt counts, not workspace content.

## Raw data handling

Treat the entire raw capture directory and persistent Chromium profile as sensitive. Raw HTML, screenshots and Playwright traces may contain private workspace content, account identifiers, message text, URLs, and network metadata. The trace is explicitly considered sensitive even when the manifest's network event projection is redacted.

Do not commit or share:

- Chromium profiles, cookies, browser storage, tokens, or credentials.
- Raw HTML, screenshots, trace archives, or raw manifests.
- Private messages, member names, workspace-specific identifiers, or unreviewed attachments.

The recorder's network event manifest stores only allowlisted origins plus bounded method/resource-type/status metadata. Paths, queries, headers, and request/response bodies are not emitted. The trace archive is separate raw diagnostic data and is not covered by this manifest guarantee.

Before the first workspace navigation, a BrowserContext route guard intercepts document/frame navigation requests and aborts destinations outside the configured workspace host/path or explicitly configured authentication hosts. Authentication hosts default to an empty set and must be supplied explicitly. Authenticated pages are never captured while outside the configured workspace.

## Sanitizing a capture

Create a sanitized fixture bundle into a new directory outside the raw input directory:

\`\`\`bash
./gradlew :connectors:slack:sanitizeSlackWorkspaceCapture \
  -PslackCaptureInput="$HOME/.local/share/sphinx/slack-workspace-recorder" \
  -PslackCaptureOutput="$HOME/.local/share/sphinx/slack-workspace-recorder-sanitized"
\`\`\`

The sanitizer reads only HTML files referenced by the raw manifest. It removes scripts, styles, comments, external resources, free-form attributes and raw text; preserves the DOM hierarchy and allowlisted structural/ARIA metadata; aliases dynamic IDs and selector values; and runs sensitive-content detectors before publishing the staged output. It does not copy screenshots, traces, profiles, network events, or the raw manifest.

The sanitized HTML is intended for selector and interaction testing, not as a visually faithful or content-preserving archive. Review the generated manifest and fixtures before copying them into test resources. Sanitization is a fail-closed aid, not a substitute for human review.

## Redirect and navigation boundary

A configured workspace URL is HTTPS-only and constrained by both an allowed host set and path-segment boundary. Encoded and double-encoded path traversal, credentials, non-standard ports, backslashes, and unrelated hosts are rejected. The BrowserContext navigation route guard is installed before use and aborts disallowed top-level/frame navigation requests, including redirect targets, before they are followed. Redirects to SSO/identity hosts are blocked unless those exact hosts are explicitly added with `slackRecorderAuthHosts`; auth hosts are never accepted as capture destinations. Return to the configured workspace before recording a scenario.

This guard is a navigation boundary, not a complete outbound-network firewall: non-navigation page subresources are not blocked by this route. The trace archive and raw DOM remain sensitive.

## Verification

Run the focused checks from the repository root:

\`\`\`bash
./gradlew :infrastructure:browser-recorder:test
./gradlew :connectors:slack:test
./gradlew :connectors:slack:build
\`\`\`

GitHub Actions are disabled in this repository because hosted minutes were exhausted. Record local Gradle output and exact test counts; do not describe the branch as CI-green.
