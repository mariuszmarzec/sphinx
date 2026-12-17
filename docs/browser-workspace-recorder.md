# Authenticated browser workspace recorder

The generic Playwright recorder supports bounded automatic UI exploration through a provider adapter. The Slack adapter uses it as a breadth-first crawler: it discovers visible links, buttons, tabs, menu items, inputs, selectors, upload fields and content-editable areas; activates only approved navigation/view controls; records distinct rendered states; and replays navigation paths to explore nested UI without manual scenario commands.

The crawler runs in a dedicated persistent Chromium profile. The operator signs in once if required; the process detects when Slack is authenticated and starts automatically. It does not require READY, scenario start/finish, or manual navigation. The crawler is bounded by state, action, depth and per-view control limits so the run terminates instead of looping forever.

The Slack workspace evidence crawl is read-only with respect to message content and forms: it never fills composers, sends messages, uploads files, toggles controls, selects form options or activates items inside menus/dialogs/pickers. It may open channels, DMs and UI views to inspect them; opening a conversation can still affect Slack's read state, so use the dedicated Sphinx Lab workspace and verify the workspace's unread-message preference before running. Sign-out and workspace/account destruction controls are never activated.

The crawler reads and navigates the rendered web UI only. It does not use Slack Web API, Events API, Socket Mode, OAuth tokens or bot tokens. The generic recorder core contains no Slack-specific selectors or route rules.

Slackdump is kept as an independent emergency data backup. Its HTML conversion is a renderer over the exported archive, not Slack's live DOM. The public Slackdump implementation is API-driven after authentication: it enumerates conversation types using cursors, fetches channel history until Slack reports no more pages, discovers thread roots from message metadata and fetches replies separately, and applies retries/rate limits. See [channel enumeration](https://github.com/rusq/slackdump/blob/master/channels.go), [history paging](https://github.com/rusq/slackdump/blob/master/messages.go) and [thread paging](https://github.com/rusq/slackdump/blob/master/thread.go). Sphinx deliberately does not reuse Slackdump code, its API/token path or AGPL-licensed components: the Sphinx Slack connector remains Playwright-only. We borrow only the completeness principles: enumerate conversation kinds, distinguish roots from replies, continue until an explicit end condition, checkpoint progress, and report truncation/failures.

## Linux and WSL setup

Use a Linux checkout and an installed Gradle CLI. This repository currently has no gradlew wrapper script, so use gradle rather than gradle or ./gradle.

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

The crawler starts at the configured workspace root and explores discovered UI states breadth-first. Before the first capture it closes the known Slackbot AI promotional dialog through that dialog's own Close button and excludes the Slackbot AI launcher, so the assistant pane cannot repeatedly occupy the secondary view. It discovers tree items as well as links, buttons, tabs, menus and form controls. Threads is prioritized first, then collapsed sidebar groups are expanded, followed by channel and DM rows; generic controls are explored afterwards. The generic recorder can interact with forms and controls when explicitly configured to do so, but the Slack evidence-capture profile does not fill ordinary fields or composers, submit forms, select form options, toggle controls, upload files, or activate items inside menus/dialogs/pickers. It opens only provider-classified navigation and safe menu/search entry points; unknown controls are skipped.

Each captured state has three files: raw HTML, screenshot PNG, and a structural JSON snapshot. The snapshot stores route, viewport, visible control tags/roles/data-qa/item keys, dialog and landmark structure, and component counts; it omits rendered text and form values. The manifest schema version is 4. In addition to capture states and action metadata, it persists an explicit `viewGraph`: stable view-node IDs derived from route, active tabs, selected navigation-tree items and visible overlay structure. Route-less navigation selections are part of the replay path even when Slack keeps the same URL; this applies to the channel sidebar and secondary trees such as Files. Expandable sidebar groups remain in-view navigation state rather than separate content routes. Directed edges are annotated with the control that produced each transition. Nodes distinguish discovered from actually visited states with a `visited` flag. DOM text changes (timestamps, message updates, dynamic counters) do not by themselves create new view nodes. The report includes visited view nodes, graph edges, discovered visits, and duplicate visits skipped.

For the Slack evidence profile, scroll sampling is adaptive rather than a fixed set of page percentages. The crawler measures the largest visible scroll region and schedules overlapping samples at 80% of that region's viewport height, restarting at the top for every newly discovered view. It samples up to 40 positions per view; a larger or unmeasurable scroll range is recorded as `scroll-sampling-budget-exceeded` and prevents `workspaceCoverageComplete=true`. These captures cover the currently rendered/virtualized UI at each sampled position; they are not an API-equivalent export and do not prove older history is complete when Slack exposes no explicit end marker. The selected step, cap and settle delay plus the maximum required sample count are persisted in the manifest.

The default crawl budget is 750 captured DOM states, 8,000 interactions, depth 8, up to 300 discovered controls per state, and a hard 30-minute wall-clock limit. View nodes are deduplicated separately from DOM snapshots: each channel/DM navigation item is attempted once per workspace except the channel or DM matching the already-captured current route, which is skipped as redundant; secondary route-less navigation trees (including Files) retain the selected item in the replay path; background controls are attempted once per route, and controls inside menus/dialogs once per distinct overlay view. Top-level app-rail tabs (`data-qa` beginning `tab_rail_`) are attempted by the Slack evidence profile. Each is counted as visited when it produces a distinct replayable view, or when the provider explicitly declares that the current route already satisfies an idempotent destination such as Home while a channel route is open under Home. The manifest/report stores the discovered and visited app-rail target IDs. If no app-rail destination is observed, or any discovered destination is neither visited nor explicitly satisfied by the current view, `workspaceCoverageComplete` remains false. `coverageComplete` still means only that every queued route/scroll visit in the discovered subgraph was processed; it is not the whole-workspace signal. Sidebar section headings are prioritized so collapsed Channels and Direct Messages groups are expanded before unrelated controls consume the budget. Section detection uses the Slack `sectionHeading-` item key, not a required ARIA role, and normalizes nested disclosure buttons to the single keyed row. A section is not clicked when `aria-expanded=true`, when a nested disclosure control is expanded, or when its corresponding visible channel/DM child rows prove it is already open. The crawler rescans visible controls after every interaction and immediately promotes newly revealed channel/DM rows ahead of generic controls. Expanding a section does not invalidate the current route identity or force a reload; selected tree navigation items and expansion flags are included in view identity, and a full navigation/history restore replays the selected tree item without toggling an already-expanded group. Up to 200 distinct skipped-control samples are persisted in the final report, aggregated by structural identifiers and reason; labels, placeholders, rendered text and form values are omitted. Additional unique samples are counted in `skippedTargetSamplesTruncated`. Progress is printed and persisted in `manifest.json` every 30 seconds with capture states, actions, skipped controls, failures, queued visits, visited view nodes and graph edges. The manifest records `automaticCrawl.status` as `running`, `failed`, `interrupted`, `completed` or `completed-incomplete`; it stores the selected limits/options, latest progress checkpoint and final report (including stop reason, skipped-by-reason counts, skipped-control samples, queue coverage and workspace-coverage blockers). A hard process kill leaves the last durable status as `running`, which is evidence that the final report was not completed. The runtime limit is checked between browser operations; the crawler finishes the current operation, persists the action and graph, then stops at a safe checkpoint.

The Slack evidence-capture profile explicitly requires provider classification for interactive controls and fails closed on unknown buttons. It disables form and overlay-item interactions and all message/workspace mutations. It separately allows only known read-state-changing navigation to channels, DMs and threads so their rendered UI can be captured; this can mark unread conversations as read. This exception is deliberate for the dedicated Sphinx Lab capture and is recorded as `readStateChangesAllowed=true` in the final report. The crawler does not send, edit, delete, react, upload, join, invite, mute, archive, or deliberately invoke mark-read/mark-unread actions. Sign-out and workspace/account destruction controls are never activated.

This restriction applies to the **recorder/crawler**, not to the overall Sphinx test workspace. The operator has explicitly authorized full integration testing in synthetic Sphinx Lab. Supported Sphinx mutations are tested through their own Desktop/MCP workflows, not by turning the generic crawler into an arbitrary clicker. Follow the [live Sphinx E2E runbook](live-slack-e2e-runbook.md) for the read crawl and the separate write-operation scenarios.

## Raw data handling

The configured Slack Lab workspace `T0CJ373PAR1` is a purpose-built synthetic test workspace for Sphinx. Its channels, members and messages are test data; they do not need to be anonymized before being used as source material for Sphinx mock fixtures. Raw HTML and screenshots are useful evidence, but they reference Slack-hosted scripts/styles and are not a self-contained offline mock by themselves.

Keep authentication material separate from fixtures. Never commit or share:

- The persistent Chromium profile, cookies, browser storage, tokens, passwords or credentials.
- A Playwright trace unless it has been checked for session/network metadata.
- Local downloads or attachments that were not intentionally created as test fixtures.

The manifest's bounded network-event projection omits paths, queries, headers and request/response bodies. The separate trace has different contents and should be reviewed independently.

The recorder's network event manifest stores only allowlisted origins plus bounded method/resource-type/status metadata. Paths, queries, headers, and request/response bodies are not emitted. The trace archive is separate raw diagnostic data and is not covered by this manifest guarantee.

Before the first workspace navigation, a BrowserContext route guard intercepts document/frame navigation requests and aborts destinations outside the configured workspace host/path or explicitly configured authentication hosts. Authentication hosts default to an empty set and must be supplied explicitly. Authenticated pages are never captured while outside the configured workspace.

## Preparing repository fixtures

The recorder emits structural `*.structure.json` files, but there is not yet a supported end-to-end exporter that packages a complete offline Slack mock. The Slack Lab workspace content is synthetic, so channel/member IDs, names and messages may be reused directly as Sphinx fixture source without anonymization. Structural snapshots are an index; raw HTML is useful for extracting realistic DOM and message fixtures, but must be decoupled from Slack-hosted runtime assets for deterministic offline tests.

The Slack Lab content is already synthetic and intentionally prepared for this project. Preserve channel/member IDs, names and messages where that helps reproduce the real UI structure; do not waste time anonymizing them. Use the capture to build a deterministic offline mock: keep the DOM fragments and message data that matter, replace Slack-hosted scripts/styles with local fixtures or controlled stubs, and include only the states needed by tests. Raw HTML/screenshot captures may be retained as test evidence when useful; never include the persistent browser profile or authentication state.

## Redirect and navigation boundary

A configured workspace URL is HTTPS-only and constrained by both an allowed host set and path-segment boundary. Encoded and double-encoded path traversal, credentials, non-standard ports, backslashes, and unrelated hosts are rejected. The BrowserContext navigation route guard is installed before use and aborts disallowed top-level/frame navigation requests, including redirect targets, before they are followed. Redirects to SSO/identity hosts are blocked unless those exact hosts are explicitly added with `slackRecorderAuthHosts`; auth hosts are never accepted as capture destinations. Return to the configured workspace before recording a scenario.

This guard is a navigation boundary, not a complete outbound-network firewall: non-navigation page subresources are not blocked by this route. The trace archive and raw DOM remain sensitive.

## Verification

Run the focused checks from the repository root:

\`\`\`bash
gradle :infrastructure:browser-recorder:test
gradle :connectors:slack:test
gradle :connectors:slack:build
\`\`\`

GitHub Actions verification is available for this repository. Record the exact tested commit and distinguish a successful build/test run from a successful real-workspace crawl.
