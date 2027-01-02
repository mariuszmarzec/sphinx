# Slack API offline contract and acceptance matrix (#427)

Parent: [#415](https://github.com/mariuszmarzec/sphinx/issues/415)  
Acceptance suite: [#427](https://github.com/mariuszmarzec/sphinx/issues/427)

This matrix records executable offline evidence in the repository and keeps it separate from
live Slack acceptance. All HTTP tests use loopback fake servers and test OAuth tokens; they
do not contact a Slack workspace. The Playwright suite uses synthetic or sanitized offline
fixtures and does not prove that the API backend works against live Slack.

## Offline API transport and authentication

| Requirement | Executable test | Evidence / limit |
|---|---|---|
| HTTPS host validation and loopback-only HTTP test endpoints | `SlackWebApiClientTest.refusesNonSlackHttpsHostsAndNonLoopbackHttpEndpoints` | Prevents sending credentials to arbitrary hosts. |
| Bearer auth and safe response metadata | `SlackWebApiClientTest.sendsBearerAuthenticatedJsonAndReturnsSafeResponseMetadata` | Verifies the request contract and response metadata. |
| Missing-scope mapping and no raw payload leakage | `SlackWebApiClientTest.mapsMissingScopeAndDoesNotExposeRawSlackPayload` | Typed scope error; raw Slack body is not surfaced. |
| Rate limit / Retry-After behavior | `SlackWebApiClientTest.retriesReadAfter429UsingRetryAfterHeader`; `preservesRetryAfterLongerThanOneDayAndDoesNotRetryEarly` | Read-only retries respect server delay and configured bounds. |
| No retry after ambiguous mutation result | `SlackWebApiClientTest.neverRetriesMutationAfterServerError` | A potentially committed write is not replayed. |
| Workspace isolation | `SlackWebApiClientTest.refusesResponseFromAnotherWorkspace` | A response for another team is rejected. |
| Opaque cursor paging, page bounds and loop detection | `paginationUsesOpaqueCursorsAndReportsCompleteness`; `paginationReturnsExplicitContinuationWhenPageBoundIsReached`; `paginationRejectsRepeatedCursorInsteadOfLooping` | Incomplete reads are explicit; repeated cursors fail rather than loop. |
| Workspace-scoped cache lifecycle | `SlackWebApiClientTest.cacheIsWorkspaceScopedExpiresAndCanBeInvalidated` | Cache isolation and expiry are deterministic. |
| OAuth PKCE and credential vault | `SlackOAuthClientTest.userLoginUsesStatePkceAndStoresUserTokenInCredentialVault`; `callbackWithInvalidStateNeverExchangesTheAuthorizationCode`; `slackDenialIsSurfacedWithoutPersistingCredentials` | Mocked user OAuth callback and vault behavior; not a live consent flow. |
| Token refresh and logout | `expiredAccessTokenRefreshesOnceAndPersistsRotatedRefreshToken`; `expiredTokenWithoutRefreshTokenRequiresExplicitReauthentication`; `logoutRevokesAccessTokenBeforeDeletingAccountCredential` | Covers single-use refresh and revocation ordering. |
| Multi-account isolation | `vaultSupportsMultipleAccountSelectionsWithoutStoringTokensInIndex` | Verifies account selection and token-free index metadata. |

## Directory, conversations, history and search

| Requirement | Executable test | Evidence / limit |
|---|---|---|
| User cursor pagination and ambiguous names | `SlackApiDirectoryClientTest.usersListUsesCursorPagingAndAmbiguousNamesReturnEveryCandidate` | Keeps every match; no first-row guessing. |
| Exact user ID and email lookup | `exactUserIdUsesUsersInfo`; `exactEmailUsesUsersLookupByEmail` | Uses canonical Slack identity endpoints. |
| Missing email scope | `missingEmailScopeIsReturnedAsTypedErrorWithoutFallback` | No fallback to a weaker name match. |
| Channel, private channel, 1:1 DM and MPIM types | `conversationsListDistinguishesChannelDmAndMpim` | Conversation kinds and canonical IDs remain distinct. |
| Ambiguous conversation names / incomplete listings | `duplicateChannelNamesReturnAmbiguousCandidates`; `pageBoundProducesIncompleteResolutionNotFalseNotFound` | Ambiguity and truncation are not reported as definitive success/not-found. |
| DM / MPIM creation guard | `openingDmNeverCreatesByDefaultAndMutationsAreNotRetried`; `openingMpimRequiresUniqueCanonicalUserIds` | Canonical user IDs are required and creation is non-retrying. |
| Message metadata and thread replies | `SlackApiHistoryClientTest.historyNormalizesMessageMetadataAndCollectsAllThreadReplyPages` | Normalizes authors, edits, attachments, reactions, mentions and reply pages. |
| Resolve thread from any reply | `threadResolutionFromAnyReplyUsesTheCanonicalRootTimestamp`; `directThreadLookupAcceptsAnyReplyTimestampAndExcludesTheActualRoot` | Uses canonical root timestamp, not the selected reply timestamp. |
| Empty / inaccessible / partial thread states | `explicitlyEmptyThreadIsCompleteAndDoesNotTriggerRepliesRequest`; `rootWithExplicitZeroRepliesIsCompleteEvenWithoutThreadTs`; `inaccessibleThreadContextIsUnknownRatherThanCompleteEmpty`; `threadsBeyondPerPageInspectionBoundAreExplicitlyUnknown`; `threadPageBoundReturnsPartialContextWithOpaqueContinuation` | Distinguishes empty-complete, unknown and partial; does not invent completeness. |
| History across channel / DM / MPIM | `historyWorksAcrossChannelDmAndMpimConversationKinds` | The same history path accepts every supported conversation kind. |
| History workspace / direction bounds | `historyRejectsWorkspaceMismatchAndUnboundedNewerDirection` | Rejects cross-workspace and unbounded queries. |
| Search filters, paging and stable identity | `SlackApiSearchClientTest.searchEncodesFiltersAndReturnsBoundedPaginationMetadata` | Encodes filters and preserves returned message identity. |
| Invalid search filters and strict permalinks | `rejectsInvalidIdsAndDateRangesBeforeCallingSlack`; `permalinkParserAcceptsOnlyCanonicalSlackArchiveUrls` | Input rejected before network call; foreign URLs rejected. |

## Guarded mutations and audit

| Requirement | Executable test | Evidence / limit |
|---|---|---|
| Message/reply endpoint and stable client message ID | `SlackApiMutationClientTest.post message sends exact channel and thread root without retry`; `top level message omits thread root` | Exact target and root timestamp; non-retrying transport. |
| Mark-as-read transport | `mark conversation read sends exact channel and timestamp without retry`; `mark conversation read rejects malformed target before network` | Transport only; it is not a public MCP operation. |
| Reaction add/remove | `reaction add and remove use Slack write methods and exact target` | Uses documented add/remove methods. |
| Mutation target validation | `malformed ids and reaction names are rejected before network`; `response conversation mismatch is rejected` | Invalid target and response mismatch fail closed. |
| Outbound allowlist / durable audit | `SlackApiOutboundMessagingConnectorTest.deny all policy records denial and makes no Slack request`; `allowlisted channel send binds exact target and stable client message id` | Checks denial before network and allowed-send audit. |
| Exact thread destination | `SlackApiOutboundMessagingConnectorTest.thread reply sends to exact root conversation and timestamp` | Conversation + root timestamp are bound to request. |
| Mutation opt-ins | `SlackApiMutationSettingsTest.API mutations default to disabled`; `send and reaction opt ins are independent`; `invalid mutation opt in type is rejected` | Send/reaction remain default-off and strict-typed. |

## Workspace features and unread state

These tests are part of the current open delivery branches, not yet merged into
`main`:

- [#459](https://github.com/mariuszmarzec/sphinx/pull/459): personal to-dos and user groups. Offline coverage includes todos list/create/update, cursor continuation, due-date clearing, typed scope failures, non-retrying writes, user-group metadata, exact membership reads, and snapshot-confirmed membership replacement.
- [#460](https://github.com/mariuszmarzec/sphinx/pull/460): bounded unread/read-state inventory. Offline coverage includes messages after `last_read`, DM `unread_count`, missing markers, inaccessible conversations, bounded pagination and READ/UNREAD/UNKNOWN mapping through the shared application adapter.
- [#461](https://github.com/mariuszmarzec/sphinx/pull/461): common MCP read-only tools for todos and user groups. It locks names, JSON schemas, read-only annotations, cursor passing and explicit unsupported behavior in Playwright mode. Its `SlackApiDirectoryApplicationApiTest.apiSelectedBackendUsesTheSharedMcpToolsAndExecutesWorkspaceReads` starts a real `LocalMcpHost`, checks `tools/list`, and invokes todos/groups/member reads against a fake Slack Web API. The Playwright `SlackMcpProviderModuleTest` checks the same three tool names and verifies explicit `UNSUPPORTED_CAPABILITY` responses.

No test in these PRs performs a live Slack mutation. Mocked success is not live capability evidence.

## Playwright fixtures and coexistence

Existing offline Playwright coverage remains a separate suite and is not replaced by API tests:

- `bash scripts/test-slack-e2e.sh offline` validates the scenario catalog and deterministic browser fixtures.
- `PlaywrightSlackDomFixtureTest` covers synthetic DOM capture, conversation types, mentions, thread/attachment context, paging, cursor/restart behavior, selectors and no-network operation.
- [captured workspace fixtures](slack-captured-workspace-fixtures.md) documents the sanitized 110-state structural archive and explicitly incomplete workspace coverage.
- [offline Slack mock test matrix](mock-slack-test-matrix.md) records Playwright scenario coverage and invariants.

## Remaining acceptance gaps

The following parent acceptance criteria are not claimed as complete by this matrix:

1. The workspace-read slice now runs the same three MCP tool names against API mode and Playwright mode (success vs explicit unsupported). A full parity harness for every common Slack tool — comparing JSON schemas, normalized payloads and error envelopes across both implementations — remains open.
2. The opt-in live comparison suite is gated by explicit workspace ID and an explicit live opt-in flag; it reports backend identity and differences separately.
3. Live read-only acceptance for API history, search, threads, unread and user groups in a disposable workspace.
4. Live mutation acceptance is separately opted into, auditable and never enabled in CI by default.
5. API and Playwright diagnostics remain separate; no backend's cache/evidence is reused as another backend's evidence.

## CI commands

The API connector and Desktop adapter tests are included in normal JVM verification. Focused local commands:

```bash
./gradlew :connectors:slack-api:test --no-daemon --stacktrace
./gradlew :app:desktop:test --no-daemon --stacktrace
```

The existing offline Playwright suite remains:

```bash
bash scripts/test-slack-e2e.sh offline
```

A green offline workflow proves fixture/contract behavior only. Live acceptance requires explicit operator opt-in and must be reported independently.
