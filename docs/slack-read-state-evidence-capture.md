# Slack READ/UNREAD evidence capture

This utility captures sanitized structural evidence from the **already-open global Threads view** in a real Slack workspace. It is intended to help validate whether Slack exposes a trustworthy read/unread signal on a thread row.

It is separate from the mock-based Gradle tests and from the general UI inventory capture.

## Run

Install the Playwright browser once if needed:

```bash
gradle :connectors:slack:installSlackBrowser
```

Run from the repository root:

```bash
gradle :connectors:slack:captureSlackReadStateEvidence \
  -PslackWorkspaceUrl=https://sphinx-lab.slack.com \
  -PslackWorkspaceId=T0CJ373PAR1
```

The task opens a dedicated persistent Chromium profile. Sign in interactively if needed, then:

1. Type `READY` in the terminal once the expected workspace is visible.
2. In the browser, manually select the global **Threads** view.
3. Do not open a thread, click a row, hover, or scroll.
4. Keep the visible list unchanged. Return to the terminal and type `CAPTURE`.
5. The utility prompts only for visible thread root-heading rows. Annotate `R` only if you independently know that thread is READ, `U` only if you independently know it is UNREAD, or `?` if you do not know. Pressing Enter records UNKNOWN. Message/reply rows and reply composers remain structural context and are not separate annotation targets.

After `CAPTURE`, the utility waits up to 15 seconds for the Threads list to finish rendering. It identifies the Threads list from all rendered virtual rows (including rows outside the browser viewport), but emits only rows currently visible on screen. It annotates only visible root-heading rows, not their message rows or reply composers. The detector accepts relative `/archives/...` links and absolute links on either the current Slack host, the configured workspace vanity host, or canonical `app.slack.com`, while rejecting unrelated Slack workspace subdomains. If detection still fails, the error includes privacy-safe counts for all/rendered/visible lists and rows, root headings and archive-link rows. The evidence JSON stores the same counts in `domDiagnostics`. It also records only boolean `unreadMarkerDetected` values per row and `explicitUnreadMarkerInSelectedList` / `unreadMarkerRowCount` in diagnostics, using the same marker sources and list-boundary correlation as the production Threads reader. Actual class names, test IDs, labels and message text are never exported.

The visible row numbers follow the current top-to-bottom order; prompts name the list-row index of each thread root heading. Keep the Slack view unchanged while answering. Do not label a row based on boldness, color, a generic badge, or a guess. If you cannot independently identify a known READ/UNREAD example, mark every row UNKNOWN; do not create an unread example by opening or manipulating messages.

## Output

Linux/WSL default:

- Evidence: `~/.local/share/sphinx/slack-read-state-evidence/read-state-evidence.json`
- Dedicated browser profile: `~/.local/share/sphinx/slack-read-state-profile`

Windows default:

- Evidence: `%LOCALAPPDATA%\Sphinx\slack-read-state-evidence\read-state-evidence.json`
- Dedicated browser profile: `%LOCALAPPDATA%\Sphinx\slack-read-state-profile`

Optional overrides:

- `-PslackReadStateEvidenceOutput=/path/to/output`
- `-PslackReadStateEvidenceProfile=/path/to/profile`

Share **only** `read-state-evidence.json` after reviewing it. Never share the browser profile.

The artifact records the `global-threads-view` capture category, visible row structure, allowlisted attribute names, `data-qa` / `data-testid` values only when every token is in the structural allowlist, hashed fingerprints only for allowlisted structural class tokens, selected ARIA state, and normalized font/color metadata. It does not export the current route path. Arbitrary syntactically valid identifiers, custom role values, and non-structural class names are omitted. It classifies an ARIA label only into a coarse READ/UNREAD keyword category; it does not export raw labels. It does not export message text, names, screenshots, URLs, message IDs, form values, cookies, browser storage, tokens, or network traffic.

The operator annotations are recorded as `operatorKnownThreadState` on root-heading rows only; `annotationUnit` is `visible-thread-root-heading`. They are **not** DOM-derived truth. Message and reply-composer rows have no operator state annotation. This keeps the comparison unit aligned with the Threads item whose READ/UNREAD state is being investigated. If there is no known pair, the result remains inconclusive and production state must remain UNKNOWN.

## Safety boundary

The task loads the workspace and reads the already-visible global Threads DOM only. It does not navigate within Slack after the operator selects Threads. It never clicks, hovers, scrolls, opens a thread, marks a message read, advances Sphinx's watcher cursor, invokes Manul, or sends a message. The capture fails closed if it cannot identify exactly one visible Threads view marker and exactly one candidate Threads list.
