# Slack Web API transport

Issue: [#419](https://github.com/mariuszmarzec/sphinx/issues/419)

## Boundary

The `connectors:slack-api` module contains a synchronous Kotlin/JVM transport for the
documented Slack Web API. It is independent of Playwright and does not read browser
profiles, cookies, local storage or internal Slack endpoints.

`SlackWebApiClient` is bound to one configured workspace ID and an injected
`SlackAccessTokenProvider`. `OAuthSlackAccessTokenProvider` adapts the selected OAuth
account through `SlackOAuthClient.accessToken`, so expiry/refresh remains owned by the
OAuth credential lifecycle. The default endpoint is `https://slack.com/api/`; redirects
are disabled and non-HTTPS endpoints are rejected except loopback URLs used by tests.

## Requests and errors

Requests use the selected user's Bearer token and JSON POST bodies by default. GET is
available for documented methods that require query parameters. Authorization headers,
message content and raw Slack response bodies are never included in exception messages.

The transport distinguishes:

- missing authentication and rejected/expired authentication;
- `missing_scope`, including Slack's `needed` scopes and accepted/granted scope headers;
- Slack API-level `ok=false` errors;
- HTTP failures, timeouts, network failures and interrupted requests;
- 429 rate limits with the `Retry-After` delay and Slack request ID;
- responses that identify a different workspace than the selected account;
- malformed JSON or malformed `ok` envelopes.

Slack request IDs and scope headers are returned as safe response metadata. Error payloads
and message text are not copied into logs or exception details.

## Rate limits and retry policy

Every call defaults to `MUTATING`, which means no automatic retry. An adapter must
explicitly mark a known read-only operation `READ_ONLY` to enable bounded retries for
429, transient 5xx, timeout and network failures. Writes, including message sends,
reactions and read-state mutations, are never automatically retried after an ambiguous
outcome.

The shared limiter keys server-directed blocks by workspace and Slack method. A 429
therefore does not block unrelated methods or another workspace. `Retry-After` is
honoured; when the delay exceeds the configured automatic-retry bound, the caller receives
a typed `RATE_LIMITED` result carrying the server delay instead of retrying early.

## Pagination and cache

`SlackApiPaginator` passes Slack's opaque `response_metadata.next_cursor` unchanged,
detects a repeated cursor, bounds the number of pages, and reports `isComplete=false` plus
the continuation cursor when the bound is reached. A bounded result is never mislabeled
complete.

`SlackApiResponseCache` is an explicit in-memory TTL cache keyed by workspace and caller
key. Expired values are not served stale. The application adapter is responsible for
choosing safe read operations to cache and invalidating affected keys after mutations.

## Verification

`SlackWebApiClientTest` uses a local fake HTTP server and covers:

- Bearer authentication, JSON parameters, response request IDs and scope headers;
- typed missing-scope errors without raw response leakage;
- 429 and `Retry-After` retry behavior for read-only calls;
- no retry for a mutation after an HTTP 5xx response;
- workspace identity mismatch;
- cursor forwarding, repeated-cursor detection and explicit page-bound truncation;
- cache TTL expiry, key invalidation and workspace isolation.

These are offline transport tests. They do not claim live Slack connectivity or feature
parity; those are covered by the follow-up application-adapter and live-acceptance issues.
