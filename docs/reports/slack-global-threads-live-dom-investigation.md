# Global Slack Threads View — Live DOM Investigation

- Date: 2026-12-11
- Issue: [#156](https://github.com/mariuszmarzec/sphinx/issues/156)
- Requirement: REQ-SLACK-002 (SDD spec commit `c72d2d980ead342c2fb363aa97d81840a6307ea4`)
- Branch: `fix/slack-global-threads-live-dom`

## 1. Symptom

The passive global Slack Threads read returned `THREADS_LIST_NOT_FOUND` with
`validRootIdentityCount = 0` even though the authenticated Threads view marker
(`[role='group'][aria-label='Threads']`) and its virtual list were visible.
The MCP tool call `sphinx_threads_view` observed 10 inspected rows and
`matchingListCount = 0`, with the root-identity reason counts:

| Reason | Count |
| --- | --- |
| `ARCHIVE_LINK_UNPARSEABLE` | 3 |
| `ROW_HAS_MESSAGE_CONTAINER` | 4 |
| `ROW_HAS_NO_ARCHIVE_LINK` | 1 |
| `ROW_HAS_REPLY_COMPOSER` | 2 |

By design, message-container rows, reply-composer rows and rows without an
archive link are rejected root-identity candidates. The blocker was the
`ARCHIVE_LINK_UNPARSEABLE` count on the rows that *are* root-heading
candidates.

## 2. Method

Live DOM facts were captured with a strictly passive Playwright probe driven
against a **scratch copy** of the authenticated Sphinx browser profile
(the live profile is held by a sibling task's running desktop instance and
was not touched):

- Launched a dedicated Chromium on the profile copy via CDP and connected
  with Playwright's `connectOverCDP`.
- Navigated to the configured workspace URL (`https://app.slack.com/client/T0CJ373PAR1`);
  the authenticated profile restored the global Threads route.
- No clicks, typing, scrolling, or read-state changes. The probe read DOM
  structure only and recorded **sanitized structural facts** (row shape,
  archive href shape, the permalink-resolver gate each link fails at). No
  personal content, messages, or names were captured.
- The probe ran the same production path the app uses:
  `SlackThreadsViewDomReader.inspect(...)`, so its before/after results are
  the app's own verdict.

## 3. Findings

### 3.1 Live row shape (9 visible `virtual-list-item` rows)

| Row | Shape | Archive link | `data-channel-id` |
| --- | --- | --- | --- |
| 0 | Unread/divider row (no containers) | none | none |
| 1 | Root-heading candidate | `https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935736924989` | `C0CK3QVB8AC` |
| 2 | Message row (`message_container`) | present | — |
| 3 | Message row (`message_container`) | present | — |
| 4 | Reply-composer row | none | `C0CK3QVB8AC` |
| 5 | Root-heading candidate | `https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949` | `C0CK3QVB8AC` |
| 6 | Message row (`message_container`) | present | — |
| 7 | Message row (`message_container`) | present | — |
| 8 | Reply-composer row | none | `C0CK3QVB8AC` |

### 3.2 Why the root-identity gate rejected the heading rows

The live DOM renders root-heading archive links on the **workspace
subdomain** (`https://sphinx-lab.slack.com/archives/...`), while the app
reads the global Threads view from the **shared host**
(`https://app.slack.com/client/...`, the configured `workspaceUrl`).
`SlackPermalinkResolver.parseCapturedArchiveLink` only trusted links whose
host is one of `{currentHost, configuredHost, app.slack.com}`. With the
current page on `app.slack.com`, a target on `sphinx-lab.slack.com` fell
outside the allowlist and failed the `HOST_NOT_ALLOWED` gate, so both
root-heading rows were rejected as `ARCHIVE_LINK_UNPARSEABLE` and the list
reported zero valid roots → `THREADS_LIST_NOT_FOUND`.

## 4. Root cause

Host-allowlist asymmetry in `SlackPermalinkResolver`: Slack's DOM emits
archive links on the workspace's own subdomain even when the page is served
from the shared `app.slack.com` host, but the resolver only accepted the
current host, the configured host, or `app.slack.com` itself.

## 5. Fix

`connectors/slack/src/main/kotlin/dev/mariusz/sphinx/connectors/slack/SlackPermalinkResolver.kt`
(`parseCapturedArchiveLink`): when the validated current page is on the
**shared** `app.slack.com` host (which encodes no workspace identity), an
archive link target on a concrete Slack workspace subdomain
(`<workspace>.slack.com`) is additionally accepted — but only when the
configured workspace URL does **not** pin a concrete subdomain. If it does
pin one, only that subdomain is trusted.

Fail-closed behavior is preserved:

- The relaxation applies **only** when the current page is on the shared
  `app.slack.com` host. When the page is on a specific workspace subdomain,
  the workspace is pinned and links on *other* subdomains remain rejected
  (covered by regression tests).
- If the configured workspace URL pins a concrete subdomain, the
  any-subdomain fallback is disabled and only that subdomain is trusted
  (defense-in-depth; covered by a dedicated regression test).
- Only `*.slack.com` subdomain targets are eligible (bare `slack.com` and
  all non-Slack hosts stay rejected).
- The existing `isAllowedSlackUri` gate (HTTPS-only, no user-info,
  default/443 port) runs **before** the host allowlist, so scheme and
  authority tricks cannot reach it.
- Downstream identity checks are unchanged: the threads reader still
  requires the parsed conversation ID to equal the row's DOM
  `data-channel-id` (`ARCHIVE_LINK_CHANNEL_ID_MISMATCH` otherwise), and
  `resolve()` still requires exact conversation + timestamp match.

## 6. Regression coverage

New tests and sanitized fixture reproducing the live DOM shape:

- `SlackPermalinkResolverTest`:
  - `shared app host accepts absolute workspace subdomain archive links`
  - `shared app host accepts relative archive links resolving to a workspace subdomain`
  - `shared app host rejects archive links on the slack root host`
  - `shared app host rejects non-Slack archive targets`
  - `workspace subdomain page rejects cross-workspace archive links`
  - `shared app host pins the configured workspace subdomain when one is configured`
- `PlaywrightSlackThreadsViewDomReaderGlobalAppHostTest` (new fixture
  `connectors/slack/src/test/resources/slack/fixtures/sphinx-lab-global-threads-app-host.html`):
  - `global Threads list on the shared app host with absolute workspace subdomain links succeeds`
  - `global Threads list on the shared app host rejects CID mismatch in archive link`
- All pre-existing module tests pass unchanged, including the
  cross-workspace rejection cases that pin a specific subdomain page.

## 7. Verification

| Check | Before fix | After fix |
| --- | --- | --- |
| Live `SlackThreadsViewDomReader.inspect` status | `THREADS_LIST_NOT_FOUND` | `AVAILABLE` |
| `validRootIdentityCount` | 0 | 2 |
| Root-identity reasons | 2× `ARCHIVE_LINK_UNPARSEABLE` | 2× `VALID_ROOT_IDENTITY` |
| By-design rejections (message/composer/divider rows) | unchanged | unchanged |
| Module test suite (`:connectors:slack` affected classes) | 60 tests | 61 tests, 0 failures |

## 8. Hygiene constraints honored

- Evidence capture was performed on a **profile copy** under a scratch
  directory; the live profile (owned by a sibling task's running desktop
  instance) was never launched, locked, or modified.
- The structural probe was untracked scaffolding and was **deleted before
  commit**; only the resolver change, regression tests, and the sanitized
  fixture are delivered.
- No Slack read-state changes, no clicks, no navigation past the initial
  workspace URL during the investigation.
