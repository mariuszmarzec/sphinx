# Authenticated browser workspace recorder

The generic Playwright recorder supports bounded automatic UI exploration through a provider adapter. The Slack adapter uses it as a breadth-first crawler: it discovers visible links, buttons, tabs, menu items, inputs, selectors, upload fields and content-editable areas; clicks or fills them; records distinct rendered states; and replays navigation/menu paths to explore nested UI without manual scenario commands.

The crawler runs in a dedicated persistent Chromium profile. The operator signs in once if required; the process detects when Slack is authenticated and starts automatically. It does not require READY, scenario start/finish, or manual navigation. The crawler is bounded by state, action, depth and per-view control limits so the run terminates instead of looping forever.

The configured test workspace T0CJ373PAR1 enables ordinary state-changing UI interactions. It uses synthetic test values and sends at most two clearly marked test messages per run. It skips sign-out and workspace/account destruction controls. Other workspace IDs use the conservative mode and do not send synthetic messages or run controls classified as state-changing. This crawler is intended for a dedicated test workspace, not a production Slack workspace.

The crawler reads and interacts with the rendered web UI only. It does not use Slack Web API, Events API, Socket Mode, OAuth tokens or bot tokens. The generic recorder core contains no Slack-specific selectors or route rules.

## Linux and WSL setup

Use a Linux checkout and an installed Gradle CLI. This repository currently has no gradlew wrapper script, so use gradle rather than ./gradlew or ./gradle.

~~~bash
gradle :connectors:slack:installSlackBrowser

gradle :connectors:slack:crawlSlackWorkspace \
  -PslackRecorderWorkspaceUrl=https://app.slack.com/client/T0CJ373PAR1 \
  -PslackRecorderWorkspaceId=T0CJ373PAR1 \
  -PslackRecorderProfile="$HOME/.local/share/sphinx/slack-workspace-recorder-profile" \
  -PslackRecorderOutput="$HOME/.local/share/sphinx/slack-workspace-recorder"
~~~

The legacy task name captureSlackWorkspace runs the same automatic crawler. The profile and output directories default to ~/.local/share/sphinx/slack-workspace-recorder-profile and ~/.local/share/sphinx/slack-workspace-recorder. Override them only with private local paths.

The Chromium window is visible. If the persistent profile is already authenticated, the crawl starts without input. Otherwise, complete Slack sign-in, SSO or MFA in that browser window; the process waits for the authenticated workspace and then starts automatically. Never paste passwords or one-time codes into the terminal. WSL users need a working graphical session (for example, WSLg) for headed Chromium.

Redirects outside the workspace are blocked before navigation. Slack's own app.slack.com sign-in routes are allowed for authentication only; they do not count as workspace pages and can never be captured. External SSO/authentication hosts are not allowed by default. Add only exact HTTPS host names required by your identity provider using -PslackRecorderAuthHosts=host1.example.com,host2.example.com.

## Automatic crawl behaviour

The crawler starts at the configured workspace root and explores discovered UI states breadth-first. It captures the initial shell, follows internal Slack navigation, opens menus/popovers/dialogs, explores visible menu items, fills search and other text fields with synthetic values, selects available options, toggles controls, and attaches a generated local text fixture to visible file inputs. It records each distinct DOM/screenshot state and an action summary in manifest.json.

The default crawl budget is 750 distinct states, 8,000 interactions, depth 8, and up to 300 discovered controls per state. These limits prevent infinite loops and unbounded output. The report printed at the end lists states, interactions, skipped controls, failures, queued views and whether a limit was reached.

For the configured test workspace, ordinary state-changing controls are exercised too. Synthetic composer messages are marked [SPHINX CRAWL ...] and capped at two per run. Sign-out and workspace/account destruction controls are deliberately not clicked because they would terminate the crawl or destroy its target. The crawl is not intended for a production workspace.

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
