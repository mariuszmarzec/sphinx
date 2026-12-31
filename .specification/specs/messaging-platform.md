# Messaging platform requirements

**Status:** Approved amendments requested by operator 2026-12-18 and 2026-12-30; current Slack backend contract tracked in issue #415.  
**Baseline SHA:** `0d1859df54e7897d790b7f1d2c49b64f747bebd0`  
**Source issue:** #6 · **Tracker:** #3

## Goal and vocabulary

Sphinx is a local-first, provider-neutral messaging assistant. Slack is exposed through one stable MCP facade backed by a startup-selected Slack backend. Standard Sphinx startup uses the existing Playwright implementation; "sphinx api" uses the independent Kotlin Slack Web API implementation. Both backends implement the same Slack application contract and MCP tool catalogue. Teams is a future provider; this milestone creates generic extension points but does not implement Teams.

A **manual send** is an operator-requested MCP action with explicit Sphinx UI confirmation. An **automatic message/reply** is an agent-initiated outbound action permitted only by an explicit configuration opt-in.

## REQ-PLAT-001 — Provider-neutral messaging domain

**Requirement:** Represent providers, workspaces, users, conversations, messages, threads, mentions, attachments, read state and mutations through provider-neutral domain types. Provider IDs remain opaque typed references.

**Acceptance criteria**
- Slack and fake/future providers map into the same domain model.
- Normalized messages include provider/workspace/conversation/message IDs, author, timestamp, body, thread reference, permalink, mention targets, attachment metadata and edit/delete state where available.
- Domain/application modules have no dependency on Playwright or Slack-specific packages.

**Verification:** domain unit tests with two provider mappings and dependency/build checks.

## REQ-PLAT-002 — Connector capabilities

**Requirement:** Every connector implements provider-neutral application ports and declares explicit capabilities. MCP/application code MUST NOT assume unsupported features.

**Acceptance criteria**
- Capabilities cover recent reads, history, threads, attachments, unread, edits/deletes, user/channel lookup and sends.
- All implemented connector capabilities with complete repository-owned implementation profiles MUST be enabled by default. For Slack, the supported manual-send and thread-reply capability flags default to `true`; a complete captured composer/thread selector profile remains required.
- Capability advertisement MUST reflect implementation support, not destination authorization. An empty or invalid outbound allowlist MUST continue to deny every outbound operation, but MUST NOT hide an otherwise supported `SEND_MESSAGES` capability/tool. Authorization, exact target verification, durable audit and post-send verification remain mandatory at execution time.
- Missing or partial selector evidence keeps the affected capability unavailable with a typed unsupported result; defaults MUST NOT fabricate structural support or READ evidence.
- Connector capability defaults are separate from autonomous messaging preferences. Automatic messages/replies remain independently disabled by default under REQ-AUTO-001.
- Unsupported capabilities return typed errors, never fabricated empty data.
- MCP depends on connector ports, not Slack implementations.
- Slack is the only production connector in this milestone; Teams implementation is out of scope.

**Verification:** contract tests with Slack and a fake provider that intentionally lacks capabilities.

## REQ-PLAT-003 — Startup-selected Slack implementations behind one MCP facade

**Requirement:** Sphinx MUST expose one stable Slack MCP facade and select one of two independent Slack backend implementations at process startup. The default Sphinx launch MUST select the existing Playwright/UI backend. The explicit "sphinx api" launch MUST select the Kotlin Slack Web API backend. Both modes MUST expose the same MCP tool names, argument schemas, result contracts and stable error codes.

**Acceptance criteria**
- The MCP facade depends only on a Slack application/backend interface; it MUST NOT import or branch on the concrete Playwright connector or the HTTP API client.
- The Playwright implementation remains an independent implementation and retains its current UI/session behavior, safety gates and test suite.
- The Kotlin API implementation is independent of Playwright and MUST NOT launch, read or reuse the Playwright browser profile/session.
- Backend selection occurs once during process startup and remains immutable for the lifetime of that instance. There is no implicit per-operation fallback, retry or failover between Playwright and API.
- Standard startup selects Playwright; "sphinx api" selects the API implementation. The two modes may run simultaneously as separate Sphinx processes with independently configured runtime/credential state.
- MCP tools are registered from one facade in both modes. Tool registration and JSON schemas do not change according to backend; an unsupported operation, missing OAuth scope or missing authentication is represented by a typed runtime error and MUST NOT be silently returned as empty data.
- The API implementation uses documented Slack Web API methods by default. Undocumented Slack internal/Edge endpoints and scraping tokens from browser storage are prohibited unless a separate ADR explicitly approves them.
- API operations requiring authentication return AUTHENTICATION_REQUIRED until OAuth is configured. The API mode MUST NOT silently reuse the Playwright login.
- All API writes continue to use Sphinx outbound authorization, durable audit/denial handling, operator-confirmation rules and no-blind-retry semantics. API authentication is not a substitute for Sphinx authorization.
- No migration or removal of the Playwright implementation is part of this requirement. Migration requires a later parity review, stable live operation and a separate approved issue/ADR.

**Verification:** mock/contract tests prove identical MCP tool names and schemas in both modes, default/API startup selection, API mode creates no Playwright source/session, and unauthenticated API operations fail closed with typed errors.

## REQ-MCP-001 — Local MCP server

**Requirement:** Expose provider-neutral messaging use cases through an MCP server, local-only by default.

**Acceptance criteria**
- Initialization, tool discovery, schema validation, structured results/errors and graceful shutdown work.
- Bind only to 127.0.0.1/::1; reject remote binding by default.
- Validate Host/Origin and document/test the local authentication/origin-protection model.
- Never expose browser cookies, profile data, credentials or raw session state.
- On-demand MCP requests operate independently of the polling tick.
- A `ThreadReference` reply MUST open the exact root message's per-conversation thread pane from the already active, positively READ conversation. It MUST work for public/private channels and 1:1 DMs; Group DMs are supported only with complete, exact participant-set evidence. Thread sending MUST NOT depend on or navigate to the global Threads view. Revalidate the exact root timestamp, conversation ID/kind, DM peer or complete Group-DM participant set, workspace, READ state, composer binding, exact body and Send readiness before the single click.
- Every browser-affecting MCP task for the same normalized Slack profile MUST enter one shared fair FIFO operation queue, including calls from separate MCP sessions/agents and the watcher. A later agent task waits for the current browser operation to finish; it MUST NOT interleave navigation, composer edits or send clicks with another task.
- A manual send MUST first resolve and verify the exact destination and its unique composer, then clear any existing unsent composer text and confirm the field is empty before inserting the exact requested body. A non-empty draft is not a rejection condition. For thread replies, clear the canonical editor and confirm that all mirrored composer renderings synchronize to empty before filling the requested reply. If clearing cannot be verified, do not click Send.
- A `ThreadReference` reply MUST open the exact root message's per-conversation thread pane from the already active, positively READ conversation. It MUST work for public/private channels and 1:1 DMs; Group DMs are supported only with complete, exact participant-set evidence. Thread sending MUST NOT depend on or navigate to the global Threads view. Revalidate the exact root timestamp, conversation ID/kind, DM peer or complete Group-DM participant set, workspace, READ state, composer binding, exact body and Send readiness before the single click.

**Verification:** MCP contract and security tests, including attempted non-loopback binding.

## REQ-MCP-002 — Recent messages addressed to the operator

**Requirement:** Provide a tool to list recent messages relevant to the configured Sphinx operator. Default scope includes incoming 1:1 DMs, group DMs, explicit mentions and thread replies that address/materially involve the operator. Include @here only when the existing intake policy determines that the operator is expected to contribute; broadcasts/FYI are not personal actions by default.

**Acceptance criteria**
- Return author, conversation/destination, timestamp, body, permalink, available thread context and trigger reason.
- Exclude messages authored by the configured operator by default.
- Support since, limit, unreadOnly, provider/conversation filters and stable pagination cursor.
- Default limit 20; valid range 1–100.
- Newest-first ordering with stable tie-breaker by provider message ID.
- Return freshness/last successful scan metadata; expose session-expired/disconnected state instead of representing stale data as current.
- `refresh=true` by default requests an immediate scan before reading. It must coordinate with the watcher so one browser profile is never controlled concurrently.
- Return attachment metadata/links; do not download binary attachments by default.

**Verification:** contract tests for DMs, group DMs, mentions, @here, threads, unread, own messages, pagination, stale data and disconnected session.

## REQ-MCP-003 — Conversation history and threads

**Requirement:** Provide a tool to retrieve recent conversation history and thread context using provider-neutral references.

**Acceptance criteria**
- Bounded history pages with stable before/after cursors.
- Thread replies are separate normalized messages linked to the root.
- Distinguish unavailable thread context from an empty thread. A non-null context reports an explicit completeness state: `COMPLETE`, `PARTIAL`, or `UNKNOWN`, plus an optional opaque continuation cursor.
- An empty replies list means no replies were observed; it proves the thread has no replies only when completeness is `COMPLETE`.
- Visible DOM replies without positive terminal/pagination evidence are `UNKNOWN`, never `COMPLETE`.
- Thread roots and replies use the same provider-neutral `ThreadReference` across channels, 1:1 DMs and Group DMs. Group-DM identity remains the canonical group conversation plus a complete exact participant set; it MUST NOT be converted to the root author's USER ID.
- `sphinx_thread_by_permalink` accepts a strict workspace-scoped root/reply permalink and returns the exact captured root, requested message identity, cache freshness and observed thread context. It is cache-only: no navigation, Playwright refresh, scrolling, read/unread changes or provider side effects.
- A reply permalink is resolved only when its exact `thread_ts` root and requested reply identity are present in the same conversation. Missing, mismatched, conflicting or ambiguous snapshots fail closed.
- The tool returns only already observed replies. Current Slack DOM snapshots remain `UNKNOWN`; cache-only resolution does not establish that all replies were enumerated.
- Represent edits/deletions when the provider exposes them.
- Thread root resolution, reply context and verified reply sending are conversation-kind-neutral: channels, 1:1 DMs and Group DMs use the same provider-neutral `ThreadReference` bound to the exact conversation and root message. Group-DM identity remains the canonical group conversation plus a complete exact participant set; it MUST NOT be converted to the root author's USER ID.
- Unsupported history/thread capabilities return typed errors.

**Verification:** tests for empty/large history, paging, threads, mutations and unsupported capabilities.

## REQ-MCP-004 — Resolve recipients and channels

**Requirement:** Resolve human-readable user, channel and group direct-message references to canonical destinations before sending.

**Acceptance criteria**
- Resolution is scoped to provider and workspace.
- Stable provider IDs are preferred; names are secondary.
- Ambiguous/incomplete matches return candidates and MUST NOT pick one automatically.
- Canonical destination contains provider, workspace, destination kind (user/channel/group) and stable ID.
- Slack group direct messages are represented as a distinct `GROUP_DIRECT_MESSAGE` destination using the exact observed conversation ID and kind. A group ID prefix MUST NOT be used to guess its kind, and a group conversation MUST NOT be converted to one participant USER.
- Group-DM participant metadata is populated only from the complete, exact group header membership; message authors or display names are not a substitute.
- Display names are never used as authorization identity.

**Verification:** exact IDs/names, ambiguous names, no matches and provider disconnect.

## REQ-MCP-014 — Search and persistent Slack user directory

**Requirement:** Slack recipient discovery MUST be independent of message-history snapshots. Sphinx MUST maintain a workspace-scoped local user directory and provide explicit user search by canonical Slack user ID, display name, real name and username. In the Playwright backend, live search remains UI/Playwright-only and MUST NOT call Slack Web/API. The independent API backend may implement the same MCP contract through documented Slack Web API methods under REQ-PLAT-003.

**Acceptance criteria**
- The user directory is keyed by exact `(provider, workspace ID, user ID)` and persists across Sphinx restarts in the existing local application database.
- Store only identity/profile fields needed for recipient resolution: user ID, display name, real name, username, bot/deleted/restricted flags when observable, and first-seen/last-seen/updated timestamps. Never store cookies, tokens, private profile data or raw session state.
- Index every user observed in message authors, mentions and exact DM peer/member DOM evidence. Merge partial observations without erasing previously known non-null fields.
- Expose `sphinx_search_users` with exact-ID lookup and case-insensitive exact/prefix/substring name matching. Return stable IDs and field-level match reasons; return all ambiguous candidates, never choose one.
- Provide a Playwright-only, workspace-scoped live search fallback for users absent from or stale in the local index. Search UI selectors must be explicitly captured/configured and validated as a complete set; absent selectors return a typed unsupported-capability result, never a fabricated empty result.
- Live search results are merged into the persistent directory. Refreshing must use the same Playwright profile mutex as watcher and read tools; it must not race browser ownership.
- `sphinx_resolve_destination(USER)` searches the directory and may use the live search fallback. Exact canonical user IDs are accepted only when confirmed as a user in the configured workspace; IDs are never inferred from message IDs, conversation IDs or group-DM IDs.
- DM sending continues to use the resolved canonical user ID and the existing exact peer verification, allowlist, manual confirmation, audit and final pre-click authorization. Directory membership never grants send permission.
- Deleted/bot/restricted identities are reported as metadata and are not silently converted to human users. Ambiguous names must be disambiguated before sending.

**Verification:** persistence/restart, partial-record merge, exact ID, display name, real name, username, case-insensitive/prefix/substring search, ambiguous names, stale/missing index live fallback, unsupported selectors, workspace isolation, deleted/bot metadata, and proof that directory/search cannot bypass the existing send authorization or confirmation gates.
## REQ-MCP-005 — Manual send with explicit confirmation

**Requirement:** Support operator-requested messages to a user, channel or group direct-message via MCP. Sending MUST use prepare then confirm; preparing has no provider side effect.

**Acceptance criteria**
- Prepare accepts user/channel/group-DM destination, body and optional thread reference.
- Self-DM is valid: a USER destination that equals the configured current user is not rejected solely due to that equality.
- Group-DM sending, including thread replies, is capability-gated until the repository-owned implementation profile has complete captured selectors for exact route/sidebar identity, complete stable participant set, conversation-bound composer and uniquely owned Send control. The provider rechecks the exact participant set against the approved destination before the click. Missing/partial evidence returns typed unsupported/failed-closed status; a Group DM MUST NOT be mapped to a USER destination.
- Preparation validates destination/limits/capabilities and evaluates allowlist; returns a pending-send reference.
- Sphinx UI shows exact provider, workspace, destination, thread and body.
- Only a confirmation action originating in Sphinx UI can authorize a send; an LLM/tool call alone cannot manufacture approval.
- Confirmation is single-use, expires after five minutes and is bound to exact destination/body. Any edit invalidates it.
- Re-evaluate allowlist immediately before provider side effect.
- Denied/expired/duplicate confirmation causes zero provider side effects.
- Return provider message ID/permalink when available and an audit reference.
- Manual sends remain confirmation-gated even when automation is enabled.

**Verification:** tests for prepare-without-send, UI-only approval, tampering, expiry, single use, allowlist reload and duplicate prevention.

## REQ-SEC-001 — Shared regex outbound allowlist

**Requirement:** Every outbound connector operation MUST pass through one shared authorization policy. A send is allowed only when at least one configured allowlist regex fully matches the canonical destination address. Missing/empty allowlist denies all sends.

Canonical form: `<provider>://<workspace-id>/<destination-kind>/<destination-id>`

Examples:
- `slack://T123456/channel/C123456`
- `slack://T123456/user/U123456`
- `slack://T123456/group/C123456`
- Future provider: `teams://<tenant-id>/channel/<channel-id>`

**Acceptance criteria**
- All manual and autonomous sends use the same authorization port before connector invocation.
- Any matching allow rule permits; no match denies.
- Match the complete canonical address (not display name or partial text).
- Provider, workspace, kind and stable destination ID participate.
- No connector can call its send path without authorization.
- Re-evaluate when executing send, not just when creating a draft.

**Verification:** tests for allowed/denied, user/channel/workspace isolation, full match, multiple providers, policy changes and connector bypass resistance.

## REQ-SEC-002 — Fail-closed regex configuration

**Requirement:** Validate every regex at config load. Invalid patterns/rule formats MUST NOT be silently skipped. Outbound policy becomes invalid/deny-all with an actionable diagnostic; inbound collection and read-only MCP SHOULD continue where safe.

**Acceptance criteria**
- Diagnostic identifies invalid rule index without exposing secrets.
- A mixed valid/invalid ruleset never becomes permissive.
- No outbound send until corrected config is atomically reloaded.
- Use a linear-time safe regex engine (prefer RE2/J on JVM) or equivalently demonstrate ReDoS resistance.
- Callers see either previous valid policy or new valid policy, never partially loaded rules.

**Verification:** malformed/empty/mixed rules, reload behavior and pathological input tests.

## REQ-SEC-004 — Workspace- and kind-scoped Slack name selectors

**Requirement:** In addition to canonical-ID rules under REQ-SEC-001, Sphinx MAY support opt-in Slack name selectors so an operator can allow a set of channels or users without enumerating every opaque ID. Name rules MUST be explicitly typed, workspace-scoped and resolved to a canonical destination before any outbound operation.

Configuration contract:

```json
{
  "outbound": {
    "allowlistRegex": [],
    "slackNameAllowlist": [
      {
        "workspaceId": "T0123456789",
        "destinationKind": "CHANNEL",
        "regex": "^ventures-engineer-.*$"
      }
    ]
  }
}
```

**Acceptance criteria**
- `slackNameAllowlist` is separate from the legacy canonical-address `allowlistRegex`; existing ID rules and their semantics remain unchanged.
- Every name rule contains one exact Slack `workspaceId`, one `destinationKind` (`CHANNEL` or `USER`) and a non-blank RE2/J regex.
- Channel rules full-match the provider-resolved Slack channel name, normalized without a leading `#`. User rules full-match the provider-resolved Slack username/handle; a display name MUST NOT be used as a fallback.
- A rule cannot authorize another workspace, destination kind, provider or non-Slack connector.
- Both rule collections are compiled as one fail-closed policy snapshot. Any malformed rule invalidates the whole policy; empty/missing collections deny all.
- A matching name is a discovery selector only. The send proposal, authorization result, audit record and provider call remain bound to the resolved opaque workspace and destination IDs.
- The active UI revalidates the exact conversation ID and the name/handle used for authorization after suspending audit work and immediately before the provider-side send or reaction click. Renamed or ambiguous destinations fail closed.
- User-name rules require configured, evidence-backed DOM selectors for the member username in a message snapshot and for the exact active 1:1 DM peer. Missing selectors or missing/ambiguous values deny. For emoji reactions, the username must come from the configured exact DM introduction-row peer selectors; group-DM conversation IDs MUST NOT be interpreted as individual member IDs or handles.
- Emoji-reaction authorization is resolved from the already-open exact READ conversation and exact message target. Channel authorization uses the active channel's C… conversation identity; channel-name rules are bound to that exact ID. For a Slack 1:1 DM, the exact visible peer U… member ID is the canonical USER destination for allowlist evaluation, matching an ordinary DM message send. That stable peer ID is sufficient for canonical-ID rules; username is optional metadata used only by typed USER name rules, which fail closed when it is absent or ambiguous. The active peer identity must remain unchanged across the suspending audit write and final pre-click revalidation. The durable reaction request/audit continues to identify the exact D… conversation and target message ID; the D… route ID is not a substitute for the peer U… allowlist destination. Group DMs are never mapped to one individual USER or username and remain canonical G… conversation-ID-only until #307 proves a separate group identity contract.
- Manual UI confirmation, independent automation switches, audit/notification sinks, rate limits, idempotency, loop prevention and emergency disable remain mandatory and are not bypassed by name rules.

**Verification:** tests for channel prefixes (including `^ventures-engineer-.*# Messaging platform requirements

**Status:** Approved amendment requested by operator 2026-12-18; implementation tracked in issue #288.  
**Baseline SHA:** `0d1859df54e7897d790b7f1d2c49b64f747bebd0`  
**Source issue:** #6 · **Tracker:** #3

## Goal and vocabulary

Sphinx is a local-first, provider-neutral messaging assistant. Slack is the first real provider and MUST use Playwright only. Teams is a future provider; this milestone creates generic extension points but does not implement Teams.

A **manual send** is an operator-requested MCP action with explicit Sphinx UI confirmation. An **automatic message/reply** is an agent-initiated outbound action permitted only by an explicit configuration opt-in.

## REQ-PLAT-001 — Provider-neutral messaging domain

**Requirement:** Represent providers, workspaces, users, conversations, messages, threads, mentions, attachments, read state and mutations through provider-neutral domain types. Provider IDs remain opaque typed references.

**Acceptance criteria**
- Slack and fake/future providers map into the same domain model.
- Normalized messages include provider/workspace/conversation/message IDs, author, timestamp, body, thread reference, permalink, mention targets, attachment metadata and edit/delete state where available.
- Domain/application modules have no dependency on Playwright or Slack-specific packages.

**Verification:** domain unit tests with two provider mappings and dependency/build checks.

## REQ-PLAT-002 — Connector capabilities

**Requirement:** Every connector implements provider-neutral application ports and declares explicit capabilities. MCP/application code MUST NOT assume unsupported features.

**Acceptance criteria**
- Capabilities cover recent reads, history, threads, attachments, unread, edits/deletes, user/channel lookup and sends.
- All implemented connector capabilities with complete repository-owned implementation profiles MUST be enabled by default. For Slack, the supported manual-send and thread-reply capability flags default to `true`; a complete captured composer/thread selector profile remains required.
- Capability advertisement MUST reflect implementation support, not destination authorization. An empty or invalid outbound allowlist MUST continue to deny every outbound operation, but MUST NOT hide an otherwise supported `SEND_MESSAGES` capability/tool. Authorization, exact target verification, durable audit and post-send verification remain mandatory at execution time.
- Missing or partial selector evidence keeps the affected capability unavailable with a typed unsupported result; defaults MUST NOT fabricate structural support or READ evidence.
- Connector capability defaults are separate from autonomous messaging preferences. Automatic messages/replies remain independently disabled by default under REQ-AUTO-001.
- Unsupported capabilities return typed errors, never fabricated empty data.
- MCP depends on connector ports, not Slack implementations.
- Slack is the only production connector in this milestone; Teams implementation is out of scope.

**Verification:** contract tests with Slack and a fake provider that intentionally lacks capabilities.

## REQ-MCP-001 — Local MCP server

**Requirement:** Expose provider-neutral messaging use cases through an MCP server, local-only by default.

**Acceptance criteria**
- Initialization, tool discovery, schema validation, structured results/errors and graceful shutdown work.
- Bind only to 127.0.0.1/::1; reject remote binding by default.
- Validate Host/Origin and document/test the local authentication/origin-protection model.
- Never expose browser cookies, profile data, credentials or raw session state.
- On-demand MCP requests operate independently of the polling tick.

**Verification:** MCP contract and security tests, including attempted non-loopback binding.

## REQ-MCP-002 — Recent messages addressed to the operator

**Requirement:** Provide a tool to list recent messages relevant to the configured Sphinx operator. Default scope includes incoming 1:1 DMs, group DMs, explicit mentions and thread replies that address/materially involve the operator. Include @here only when the existing intake policy determines that the operator is expected to contribute; broadcasts/FYI are not personal actions by default.

**Acceptance criteria**
- Return author, conversation/destination, timestamp, body, permalink, available thread context and trigger reason.
- Exclude messages authored by the configured operator by default.
- Support since, limit, unreadOnly, provider/conversation filters and stable pagination cursor.
- Default limit 20; valid range 1–100.
- Newest-first ordering with stable tie-breaker by provider message ID.
- Return freshness/last successful scan metadata; expose session-expired/disconnected state instead of representing stale data as current.
- `refresh=true` by default requests an immediate scan before reading. It must coordinate with the watcher so one browser profile is never controlled concurrently.
- Return attachment metadata/links; do not download binary attachments by default.

**Verification:** contract tests for DMs, group DMs, mentions, @here, threads, unread, own messages, pagination, stale data and disconnected session.

## REQ-MCP-003 — Conversation history and threads

**Requirement:** Provide a tool to retrieve recent conversation history and thread context using provider-neutral references.

**Acceptance criteria**
- Bounded history pages with stable before/after cursors.
- Thread replies are separate normalized messages linked to the root.
- Distinguish unavailable thread context from an empty thread. A non-null context reports an explicit completeness state: `COMPLETE`, `PARTIAL`, or `UNKNOWN`, plus an optional opaque continuation cursor.
- An empty replies list means no replies were observed; it proves the thread has no replies only when completeness is `COMPLETE`.
- Visible DOM replies without positive terminal/pagination evidence are `UNKNOWN`, never `COMPLETE`.
- Represent edits/deletions when the provider exposes them.
- Unsupported history/thread capabilities return typed errors.

**Verification:** tests for empty/large history, paging, threads, mutations and unsupported capabilities.

## REQ-MCP-004 — Resolve recipients and channels

**Requirement:** Resolve human-readable user/channel references to canonical destinations before sending.

**Acceptance criteria**
- Resolution is scoped to provider and workspace.
- Stable provider IDs are preferred; names are secondary.
- Ambiguous/incomplete matches return candidates and MUST NOT pick one automatically.
- Canonical destination contains provider, workspace, destination kind (user/channel) and stable ID.
- Display names are never used as authorization identity.

**Verification:** exact IDs/names, ambiguous names, no matches and provider disconnect.

## REQ-MCP-005 — Manual send with explicit confirmation

**Requirement:** Support operator-requested messages to a user or channel via MCP. Sending MUST use prepare then confirm; preparing has no provider side effect.

**Acceptance criteria**
- Prepare accepts user/channel/group-DM destination, body and optional thread reference. A non-null thread reference may target a root in any supported conversation kind and MUST match the prepared destination's exact workspace, conversation ID and kind.
- Thread replies MUST open the exact root message's per-conversation thread pane; they do not depend on global Threads navigation. Support is conversation-kind-neutral, with exact DM peer verification and complete Group-DM participant evidence where applicable.
- Preparation validates destination/limits/capabilities and evaluates allowlist; returns a pending-send reference.
- Sphinx UI shows exact provider, workspace, destination, thread and body.
- Only a confirmation action originating in Sphinx UI can authorize a send; an LLM/tool call alone cannot manufacture approval.
- Confirmation is single-use, expires after five minutes and is bound to exact destination/body. Any edit invalidates it.
- Re-evaluate allowlist immediately before provider side effect.
- Denied/expired/duplicate confirmation causes zero provider side effects.
- Return provider message ID/permalink when available and an audit reference.
- Manual sends remain confirmation-gated even when automation is enabled.

**Verification:** tests for prepare-without-send, UI-only approval, tampering, expiry, single use, allowlist reload and duplicate prevention.

## REQ-SEC-001 — Shared regex outbound allowlist

**Requirement:** Every outbound connector operation MUST pass through one shared authorization policy. A send is allowed only when at least one configured allowlist regex fully matches the canonical destination address. Missing/empty allowlist denies all sends.

Canonical form: `<provider>://<workspace-id>/<destination-kind>/<destination-id>`

Examples:
- `slack://T123456/channel/C123456`
- `slack://T123456/user/U123456`
- Future provider: `teams://<tenant-id>/channel/<channel-id>`

**Acceptance criteria**
- All manual and autonomous sends use the same authorization port before connector invocation.
- Any matching allow rule permits; no match denies.
- Match the complete canonical address (not display name or partial text).
- Provider, workspace, kind and stable destination ID participate.
- No connector can call its send path without authorization.
- Re-evaluate when executing send, not just when creating a draft.

**Verification:** tests for allowed/denied, user/channel/workspace isolation, full match, multiple providers, policy changes and connector bypass resistance.

## REQ-SEC-002 — Fail-closed regex configuration

**Requirement:** Validate every regex at config load. Invalid patterns/rule formats MUST NOT be silently skipped. Outbound policy becomes invalid/deny-all with an actionable diagnostic; inbound collection and read-only MCP SHOULD continue where safe.

**Acceptance criteria**
- Diagnostic identifies invalid rule index without exposing secrets.
- A mixed valid/invalid ruleset never becomes permissive.
- No outbound send until corrected config is atomically reloaded.
- Use a linear-time safe regex engine (prefer RE2/J on JVM) or equivalently demonstrate ReDoS resistance.
- Callers see either previous valid policy or new valid policy, never partially loaded rules.

**Verification:** malformed/empty/mixed rules, reload behavior and pathological input tests.

## REQ-SEC-004 — Workspace- and kind-scoped Slack name selectors

**Requirement:** In addition to canonical-ID rules under REQ-SEC-001, Sphinx MAY support opt-in Slack name selectors so an operator can allow a set of channels or users without enumerating every opaque ID. Name rules MUST be explicitly typed, workspace-scoped and resolved to a canonical destination before any outbound operation.

Configuration contract:

```json
{
  "outbound": {
    "allowlistRegex": [],
    "slackNameAllowlist": [
      {
        "workspaceId": "T0123456789",
        "destinationKind": "CHANNEL",
        "regex": "^ventures-engineer-.*$"
      }
    ]
  }
}
```

**Acceptance criteria**
- `slackNameAllowlist` is separate from the legacy canonical-address `allowlistRegex`; existing ID rules and their semantics remain unchanged.
- Every name rule contains one exact Slack `workspaceId`, one `destinationKind` (`CHANNEL` or `USER`) and a non-blank RE2/J regex.
- Channel rules full-match the provider-resolved Slack channel name, normalized without a leading `#`. User rules full-match the provider-resolved Slack username/handle; a display name MUST NOT be used as a fallback.
- A rule cannot authorize another workspace, destination kind, provider or non-Slack connector.
- Both rule collections are compiled as one fail-closed policy snapshot. Any malformed rule invalidates the whole policy; empty/missing collections deny all.
- A matching name is a discovery selector only. The send proposal, authorization result, audit record and provider call remain bound to the resolved opaque workspace and destination IDs.
- The active UI revalidates the exact conversation ID and the name/handle used for authorization after suspending audit work and immediately before the provider-side send or reaction click. Renamed or ambiguous destinations fail closed.
- User-name rules require configured, evidence-backed DOM selectors for the member username in a message snapshot and for the exact active 1:1 DM peer. Missing selectors or missing/ambiguous values deny. For emoji reactions, the username must come from the configured exact DM introduction-row peer selectors; group-DM conversation IDs MUST NOT be interpreted as individual member IDs or handles.
- Emoji-reaction authorization is resolved from the already-open exact READ conversation and exact message target. Channel authorization uses the active channel's C… conversation identity; channel-name rules are bound to that exact ID. For a Slack 1:1 DM, the exact visible peer U… member ID is the canonical USER destination for allowlist evaluation, matching an ordinary DM message send. That stable peer ID is sufficient for canonical-ID rules; username is optional metadata used only by typed USER name rules, which fail closed when it is absent or ambiguous. The active peer identity must remain unchanged across the suspending audit write and final pre-click revalidation. The durable reaction request/audit continues to identify the exact D… conversation and target message ID; the D… route ID is not a substitute for the peer U… allowlist destination. Group DMs are never mapped to one individual USER or username and remain canonical G… conversation-ID-only until #307 proves a separate group identity contract.
- Manual UI confirmation, independent automation switches, audit/notification sinks, rate limits, idempotency, loop prevention and emergency disable remain mandatory and are not bypassed by name rules.

), full match, user handle vs display-name spoofing, workspace/kind/provider isolation, missing name evidence, renamed destinations, malformed/mixed rules, atomic reload and final UI revalidation after the audit suspension. Reaction coverage additionally verifies exact active channel/1:1-DM name resolution, 1:1-DM parity with the peer USER allowlist used by ordinary sends (including direct MCP execution), group-DM rejection, conversation-ID audit binding, and policy re-evaluation after both preflight and final-boundary audit suspensions. Offline tests do not satisfy the separate live Slack DOM/mutation gates.

## REQ-SEC-003 — Denial notifications and outbound audit

**Requirement:** Every denied outbound attempt creates an operator-visible notification and audit record. Every successful outbound send is auditable.

**Acceptance criteria**
- MCP returns structured `OUTBOUND_DENIED` including canonical destination and safe reason.
- Denial is visible in Sphinx Inbox/notifications and durable local audit.
- Audit contains timestamp, provider/workspace/destination, operation type, policy version, correlation ID and outcome.
- Do not copy message body to diagnostic logs by default; use hash or configurable redacted representation.
- Successful sends record provider ID/permalink where available.
- Logging failure cannot make an unauthorized send proceed.

**Verification:** tests for allowed/denied, notification fallback, redaction and audit persistence failure.

## REQ-AUTO-001 — Autonomous messages/replies disabled by default

**Requirement:** Sphinx MAY support autonomous agent messages and automatic replies, but each capability MUST be independently configurable and disabled by default. Missing configuration MUST mean disabled.

Configuration contract:

```yaml
outbound:
  allowlistRegex: []
  automation:
    automaticMessages:
      enabled: false
    automaticReplies:
      enabled: false
```

**Acceptance criteria**
- Fresh defaults and absent settings both disable both capabilities.
- When disabled, Sphinx may collect/classify/summarize/create drafts or Todo tasks but MUST NOT send automatically.
- Operator can enable messages and replies independently.
- Enabling automation never bypasses the shared allowlist, audit, connector capability checks or guardrails.
- Manual MCP sends remain separate and require UI confirmation.
- Only operator-controlled configuration can enable automation; inbound messages/agent prompts cannot change toggles.

**Verification:** missing/false/independent true/both true/reload and prompt-injection tests; no side effect when disabled.

## REQ-AUTO-002 — Autonomous outbound guardrails

**Requirement:** When explicitly enabled, autonomous sends require bounded, auditable execution. Per-message UI confirmation may be omitted only because the operator opted into that capability in configuration.

**Acceptance criteria**
- Every automatic send checks the shared allowlist immediately before sending.
- Each send records configured trigger/rule ID and version.
- Enforce configurable per-destination and per-conversation rate limits.
- Idempotency prevents duplicate sends on retries/restarts.
- Suppress Sphinx-authored echoes and prevent self-reply/agent-to-agent loops.
- Provide global emergency outbound disable; read-only collection remains available.
- Missing/corrupt guardrail state or policy errors deny autonomous sends.

**Verification:** rate-limit, retry/restart, echo, loop, kill-switch and authorization-failure tests.

## REQ-AUTO-003 — Configuration-driven automatic reply and proactive-send scope

**Requirement:** Automatic reply and proactive-message eligibility MUST be derived from the independent operator-controlled feature switches and the originating verified Slack event context. Conversation type is not an implicit authorization rule. The destination and optional thread are fixed by Sphinx from the inbound event; the shared outbound allowlist and verified provider capability remain authoritative.

**Acceptance criteria**
- `automaticReplies.enabled` and `automaticMessages.enabled` remain independent and default-off.
- An enabled reply suggestion may be prepared for an inbound channel, 1:1 DM, group DM or thread event. A channel reply is always bound to the exact inbound message's thread root (the inbound message itself when it is a top-level channel message).
- An enabled proactive-message suggestion retains its separate, narrower scope: only top-level 1:1 DM, public-channel or private-channel events are eligible. Group-DM and thread events are ineligible regardless of what the model returns; the application must enforce this gate before invoking the sender. Proactive messages never become thread replies.
- Group-DM messages MUST NOT be converted to `MessagingDestination.User(senderId)`. Group-DM thread replies may use the canonical `MessagingDestination.GroupDirectMessage` only when the exact conversation ID, route/composer binding and complete stable participant set are verified. If that structural evidence is unavailable, the result remains `UnsupportedCapability(SEND_MESSAGES)` without invoking the provider sender.
- Thread contexts are sent only through the dedicated verified thread-send capability. If unavailable, return a typed unsupported result and retain the reply suggestion in the durable Inbox `suggested_reply` field as `DRAFTED`, alongside the existing task. Never fall back to a top-level composer.
- Preserve the draft only for known no-send outcomes: unsupported capability, outbound-policy denial, automation guardrail denial that explicitly proves no send reservation was consumed (automation disabled, rate limit, emergency disable or corrupt guardrail state), explicit message-length validation failure, or a channel/DM/thread composer preflight failure before the provider Send click. An idempotency violation MUST NOT be turned into a retryable draft because an earlier attempt may already have sent the message. Generic provider failures, ambiguous post-click results and post-send verification failures MUST NOT be turned into retryable drafts because the original message may already have been sent.
- Draft persistence is conditional and atomic where supported: only an Inbox item still in `NEW` or `NEEDS_REPLY` may transition to `DRAFTED`. Do not overwrite an existing operator-authored draft or a newer `REPLIED`, `IGNORED`, `FYI` or `WAITING_FOR_REPLY` decision.
- Every supported context still uses the shared canonical-ID and typed name allowlist, automation reservation, rate limits, idempotency, echo-loop prevention, durable audit, emergency disable and final authorization re-check. Automatic reply and proactive-message eligibility are independently enforced in application code, not trusted to the model's returned fields.
- A feature switch permits suggestion/preparation only; it does not authorize an arbitrary destination or enable a missing provider capability.

**Verification:** offline matrix tests cover channel/1:1 DM/group-DM and top-level/thread contexts, exact thread-root binding, typed unsupported outcomes, no sender invocation for unverified group/thread capability, conditional draft preservation, proactive eligibility, and unchanged default-off switches. PR #321 adds private-channel proactive eligibility, 1:1 DM-thread ineligibility and legacy-schema draft-transition coverage; exact-head Build #2044 and post-merge Build #2045 passed. Live Slack verification is tracked separately in [#322](https://github.com/mariuszmarzec/sphinx/issues/322): interrupted channel-thread outcome, reaction ADD/REMOVE, group-DM structural capture/send acceptance and supported-context automation matrix. No unsupported context may be claimed live-supported from offline tests alone.

## REQ-POLL-001 — Background polling

**Requirement:** Watcher polling is configurable with default 60,000ms and independent of MCP calls.

**Acceptance criteria**
- `pollIntervalMillis` defaults to 60000; valid range 5000–3600000ms.
- At most one scan controls a persistent browser profile at a time.
- On-demand MCP refresh joins/serializes with an active scan; no concurrent Playwright navigation.
- MCP calls do not wait for the next scheduled tick.
- Cursor advances only after the persistence/processing boundary succeeds.
- Example and mock configurations share the default.

**Verification:** defaults/boundaries, invalid config, overlapping tick, on-demand scan, shutdown/restart and cursor recovery.

## REQ-SLACK-001 — Playwright-only Slack

**Requirement:** Slack read/send operations MUST use Playwright interactions with the Slack web UI only. No Slack Web API, Events API, Socket Mode, OAuth app or bot tokens.

**Acceptance criteria**
- Dedicated persistent browser profile and manual operator login.
- Session cookies/tokens/profile state never committed or exposed in MCP/logs.
- Session expiry, login-required, selector failure and unsupported UI capabilities are explicit.
- Browser send path is reachable only after common authorization and manual-confirmation/automation policy.

**Verification:** dependency/build scans and connector tests prove no Slack API/token integration.

## REQ-SLACK-002 — Real Slack DOM validation

**Requirement:** Selectors/navigation MUST be based on observed real Slack DOM/accessibility structure, never guessed from screenshots or mock HTML.

**Acceptance criteria**
- Sphinx Lab DOM/accessibility evidence documented without secrets.
- Validate channel, 1:1 DM, group DM, mention, qualifying @here, threads, attachments, edit/delete, unread, navigation and virtualized history.
- Selector failures are visible and do not acknowledge unseen messages.
- A narrowly scoped `readOnlyNavigationAttestationWorkspaceId` MAY authorize read-only observation navigation for UNKNOWN sidebar rows only when it exactly matches the explicitly configured `workspaceId`. A detected UNREAD/badge marker always blocks navigation. This workspace-fixture attestation does not imply the leave-unseen preference and MUST NOT authorize sends or reactions. Outbound mutations retain exact-target positive-state checks and their operation-specific authorization plus allowlist checks; for reactions, the explicit MCP request and exact allowlist match provide that authorization.
- Preserve cursor/dedup behavior across reconnect/navigation.

**Verification:** deterministic mock tests remain distinct from live Slack E2E; live tests run in isolated runner/repo, never on the operator's machine where Manul is installed.

## REQ-SLACK-003 — Slack emoji reaction ADD/REMOVE on exact messages

**Requirement:** Support adding and removing the configured operator's emoji reaction on a precisely identified Slack message through the existing Playwright UI session. The target is identified by workspace ID, conversation ID and message timestamp/permalink. The operation MUST fail closed for missing, foreign-workspace, unread/UNKNOWN read state, or ambiguous identity. Both ADD and REMOVE are idempotent: ADD on an already-present operator reaction and REMOVE on an already-absent reaction return success without clicking and report the observed state. The implementation MUST NOT navigate to a different conversation, retry after an ambiguous click outcome, or bypass the shared outbound authorization policy. Reaction operations are outbound side effects and are NOT invoked automatically by the watcher or intake.

**Rationale**

The operator must be able to express lightweight acknowledgment (👍, ✅, etc.) on specific messages without sending a message. The exact-message identity, fail-closed safety, and shared authorization boundary ensure the same security posture as manual sends. Idempotency avoids accidental toggling. Playwright-only preserves the architecture.

**Acceptance criteria**

- Operation targets exactly one message by provider-neutral `MessageReference` (workspace + conversation + message ID). Foreign workspace, conversation mismatch, or missing message fails with `SLACK_REACTION_TARGET_NOT_CONFIRMED` or equivalent.
- Read-state gate: if the target conversation is not positively READ in the already-open UI, the operation fails closed. Never open an unread or UNKNOWN conversation to perform a reaction.
- No navigation: the operation runs in the currently visible conversation only. It never clicks a sidebar item, switches channels, or opens a thread detail pane.
- Idempotent ADD: when the operator already has the named reaction on the target message, the operation returns success with `changed=false` and no click.
- Idempotent REMOVE: when the operator does not have the named reaction on the target message, the operation returns success with `changed=false` and no click.
- Single logical reaction operation: at most one provider-side state transition is allowed. UI click cardinality is explicit: REMOVE performs one reaction-button click; ADD performs two UI clicks (open the add-reaction picker, then select the named emoji). For ADD, the exact message identity, current READ state, and picker target are revalidated before the picker-selection click; if the target or picker context changes, stop without selecting. No other UI click or navigation is permitted.
- No retry on ambiguity: if the post-click state cannot be confirmed (picker ambiguity, disabled control, network hiccup), the operation fails with `SLACK_REACTION_OUTCOME_UNKNOWN` or similar and does NOT retry.
- Selector completeness: the complete evidence-backed reaction selector set (button, add-button, picker, operator-reacted indicator) must be configured; partial configuration fails closed with `UnsupportedCapability`.
- Result structure: the result MUST include the exact target `MessageReference`, emoji name, action (ADD/REMOVE), post-action state, and a `changed` boolean distinguishing actual mutation from idempotent no-op.
- Provider-neutral domain: the command/result types (`EmojiReactionCommand`, `EmojiReactionResult`) reside in the provider-neutral domain. Slack maps them through the existing `SlackUiEmojiReaction` port.

**Verification**

- Connector contract tests for exact workspace/conversation/message identity, ADD/REMOVE semantics, idempotent no-op, foreign workspace rejection, wrong conversation, read-state gate (READ vs UNKNOWN/UNREAD), ambiguous picker/add-button, disabled control, failed click, and ambiguous outcome.
- Offline Playwright fixture tests for all above scenarios using deterministic HTML fixtures.
- Selector validation: incomplete selector configuration fails with typed error; complete valid selector set enables capability.

## REQ-MCP-006 — MCP tool for emoji reactions with explicit authorization and audit

**Requirement:** Expose a dedicated MCP tool `sphinx_modify_emoji_reaction` for ADD/REMOVE emoji reactions. The tool is an outbound side effect: it requires explicit operator authorization via the Sphinx desktop UI (single-use confirmation bound to exact target, emoji, action), enforces the shared regex outbound allowlist, creates durable audit records for allowed/denied attempts, and is NOT available as a read-only tool. The tool is never invoked automatically by the watcher or intake.

**Rationale**

Reactions are outbound mutations with the same authorization/audit requirements as manual sends. The prepare/confirm pattern is adapted: there is no message body, so the tool directly creates a short-lived proposal that the desktop Confirm action consumes. A dedicated tool keeps the surface explicit and auditable.

**Acceptance criteria**

- Tool name: `sphinx_modify_emoji_reaction`.
- Input schema: `workspaceId` (configured workspace), `message` (provider-neutral `MessageReference` with `conversation` and `id`), `emoji` (non-blank name), `action` (enum ADD/REMOVE), `requestId` (caller-generated idempotency key).
- Tool annotations: `readOnlyHint=false`, `destructiveHint=true`, `idempotentHint=true` (the operation is idempotent at the provider level), `openWorldHint=true`.
- Preparation creates a pending proposal (`PENDING_REVIEW`) showing the exact canonical destination, emoji, and action in the Sphinx desktop review panel. The proposal expires after 5 minutes and is single-use. No provider side effect occurs during preparation. Proposal states are terminal after `CONSUMED`, `DENIED`, or `EXPIRED`; no terminal proposal can be confirmed or reopened.
- Only the desktop Confirm action can authorize the reaction. An LLM/tool call alone cannot manufacture approval. Confirmation is bound to the exact target, emoji, and action. Confirmation uses an atomic compare-and-set transition from `PENDING_REVIEW` to a terminal state; when two Confirm actions race, exactly one may win and invoke the connector. All later confirmations return the stored terminal outcome and MUST NOT click again. Expired and policy-denied proposals become terminal (`EXPIRED` / `DENIED`).
- The shared outbound allowlist is evaluated before preparation reaches the connector and re-evaluated at confirmation immediately before the proposal is atomically consumed and the connector is invoked. The capability gate and exact target/read-state checks are also repeated at confirmation. If the policy no longer permits the operation, consume the proposal as `DENIED` and do not call the connector. Reaction proposal/audit identity remains `slack://<workspace-id>/<kind>/<conversation-id>` (`user` for D…/G… and `channel` for C…). Allowlist evaluation is distinct for a Slack 1:1 DM: resolve the exact active peer and evaluate `slack://<workspace-id>/user/<peer-user-id>`, exactly as for an ordinary DM send. A G… group conversation remains conversation-ID-only and must never be treated as one member.
- Every allowed attempt creates an audit record with timestamp, provider/workspace/conversation, operation type (`EMOJI_REACTION_ADD` / `EMOJI_REACTION_REMOVE`), policy version, correlation ID (`requestId`), and outcome. Denied attempts create an audit record and an operator-visible notification with `OUTBOUND_DENIED` error.
- Read-only MCP tools (recent messages, history, threads, permalink, threads view, resolve destination, unread conversations) remain read-only and are never used to invoke reaction operations.
- The watcher/intake path never invokes this tool; it is only available via explicit MCP call.
- `requestId` is an idempotency key unique within `workspaceId` and is durably recorded with the canonical payload `(workspaceId, conversationId, messageId, emoji, action)`. Repeating the same key with the same payload while pending returns the existing proposal; after a terminal outcome it returns the stored terminal result. It never creates a second proposal or provider click. Reusing the key with a different payload fails with `REQUEST_ID_CONFLICT`. Concurrent identical preparations resolve atomically to the same stored proposal. Keep the key/payload/outcome record for at least 90 days (or the longer audit-retention period); proposal expiry after 5 minutes does not free the key or permit a second operation. Missing/invalid `requestId` or `emoji` fails fast with structured error.
- The tool returns the `EmojiReactionResult` on success (including `changed` boolean), or a structured `ConnectorError` (`OUTBOUND_DENIED`, `UNSUPPORTED_CAPABILITY`, `SLACK_REACTION_TARGET_NOT_CONFIRMED`, `SLACK_REACTION_OUTCOME_UNKNOWN`, etc.).

**Verification**

- MCP contract tests for tool schema, annotations, same-key/same-payload replay, same-key/different-payload conflict, concurrent duplicate preparation, terminal-result replay, retention/expiry behavior, concurrent Confirm compare-and-set (one connector invocation maximum), and error categories.
- Authorization gate tests: missing/empty allowlist denies, matching rule allows, non-matching denies, policy reload during proposal is rechecked atomically at confirmation before connector invocation, capability/read-state/target revalidation at confirmation, concurrent Confirm produces at most one connector invocation, audit recorder/notifier required (no NoOp), denial notification visible in Inbox.
- Audit record structure tests: ALLOWED/DENIED outcomes, correct operation type, correlation ID, redacted body (emoji reactions have no message body; use `bodyLength=0`, constant `REDACTED_BODY_DIGEST`).
- Connector capability gate: `MODIFY_EMOJI_REACTIONS` must be declared and checked before execution.

## REQ-SLACK-004 — Fixture and live-test boundaries for emoji reactions

**Requirement:** Verification of emoji reaction behavior MUST use deterministic offline Playwright fixture tests for all functional scenarios. Live Slack mutation testing is permitted ONLY on an explicitly designated harmless test message identified in advance by the operator; no arbitrary operator or coworker message may be mutated. If no designated test message exists, live mutation testing is BLOCKED and must be reported as such.

**Rationale**

The existing verification boundary (REQ-TEST-001) requires isolated tests and prohibits live E2E on the operator's machine. Emoji reactions are outbound mutations; a dedicated live-test boundary ensures safety and auditability.

**Acceptance criteria**

- Offline fixture tests cover: successful ADD, successful REMOVE, ADD on already-present (idempotent, `changed=false`), REMOVE on already-absent (idempotent, `changed=false`), exact identity (workspace/conversation/message), wrong workspace rejection, wrong conversation rejection, read-state gate (UNKNOWN/UNREAD fails), picker/selector ambiguity, disabled add-button/control, failed click, ambiguous click outcome (no retry).
- Fixture HTML snapshots capture the reaction button, add-button with observed labels ("Add reaction", "Add a reaction"), picker with emoji buttons, and operator-reacted indicator. Mock configuration uses the exact selectors from `SlackDomSelectors`.
- Live mutation test (if authorized): before execution, the operator explicitly designates and authorizes one specific test message (workspace ID, conversation ID, message ID/timestamp, and expected `READ` state) and a harmless emoji (e.g., `:test_tube:`). The runner verifies that exact target is already visible in the dedicated test profile; it MUST NOT navigate to reveal it. The test adds the reaction, verifies `changed=true` and post-state, removes only that same reaction, verifies `changed=true` and removal. No message send/edit/delete/reply is performed. The personal browser profile is NOT used; a dedicated test profile is required.
- Live mutation test result is recorded as evidence; if no test message is designated, the implementation PR documents live mutation testing as BLOCKED.
- All fixture tests pass in CI; the implementation PR links the CI run and maps tests to acceptance criteria.

**Verification**

- `:connectors:slack:test` suite includes the new emoji reaction fixture tests.
- Implementation PR maps each acceptance criterion to specific test names and CI evidence.

## REQ-OPS-001 — Health and recoverable inbox

**Requirement:** Expose provider health and preserve captured events when connector, MCP client, Manul or Todo Local is unavailable.

**Acceptance criteria**
- Health reports connector state, last successful scan, last error, cursor update and data freshness.
- Empty inbox is distinguishable from disconnected/session-expired provider.
- Captured message stays locally available if Manul/Todo fails.
- Retries do not duplicate messages or skip unpersisted events.
- Logs exclude secrets and carry correlation IDs.

**Verification:** fault injection for browser disconnect, expired session, MCP disconnect, Manul/Todo failure, persistence error and restart.

## REQ-TEST-001 — Isolated verification

**Requirement:** Functional behavior MUST be verified with unit/contract tests and appropriate isolated integration/E2E tests. Live Slack E2E MUST NOT run on the operator's Manul machine.

**Acceptance criteria**
- Unit tests cover domain, allowlist, configuration, automation toggles and state transitions.
- MCP contract tests cover every tool.
- Mock Playwright tests cover deterministic extraction.
- Live Slack E2E uses Sphinx Lab and a dedicated isolated runner; session artifacts/profiles are excluded from Git.
- CI evidence is linked in implementation PRs and mapped to REQ IDs.
- No requirement is marked verified without passing concrete evidence.

## Requirement-to-issue mapping

| Requirements | Issue |
| --- | --- |
| REQ-PLAT-001, REQ-PLAT-002 | #7 |
| REQ-MCP-001 | #14 |
| REQ-MCP-002, REQ-MCP-003, REQ-MCP-004 | #8 |
| REQ-MCP-005 | #10 |
| REQ-MCP-006 | #193 |
| REQ-SEC-001, REQ-SEC-002, REQ-SEC-003 | #9 |
| REQ-AUTO-001, REQ-AUTO-002 | #18 |
| REQ-POLL-001 | #11 |
| REQ-SLACK-001, REQ-SLACK-002 | #12 |
| REQ-SLACK-003, REQ-SLACK-004 | #193 |
| REQ-TEST-001 | #13 |
| REQ-OPS-001 / runbook | #15 |



## REQ-CONFIG-001 — Split app and workspace configuration ownership

**Status:** Approved by the operator's explicit implementation request on 2026-12-29; implementation tracked in issue [#402](https://github.com/mariuszmarzec/sphinx/issues/402).

**Requirement:** Sphinx MUST separate operator workspace data from application/service settings and from provider implementation behavior. The user workspace document MUST NOT be able to override selectors, interaction strategies, provider capability flags, polling policy or implementation defaults.

**Acceptance criteria**
- `sphinx.json` contains application/service settings only, including MCP transport, Manul command configuration and autonomous messaging guardrails.
- `workspace.json`, with an explicit schema version, contains provider/workspace identity, browser profile location, read-state preference, intake preferences and workspace-scoped outbound allowlists.
- Slack DOM selectors, browser interaction strategies, polling/timeout tuning and provider capability flags are loaded from versioned repository-owned provider resources.
- Runtime ignores legacy implementation keys in user JSON and fails closed on unknown schema versions or unsupported providers.
- The installer migrates the former combined config without losing workspace identity, intake filters or security allowlists; a timestamped backup is created before legacy Slack fields are removed from the app config.
- MCP, Manul and automation settings survive migration unchanged.
- The migration command remains dry-run by default; source pruning requires an explicit option and an already-written workspace-only destination.

**Verification:** loader isolation tests, schema/provider validation tests, legacy migration and backup tests, installer re-run/upgrade tests, `sphinx doctor` validation, and the full Gradle build.

All requirements in this file are approved or individually marked proposed; no other proposed requirement is authorized by this amendment.
