# Slack Web API transport

The reusable Kotlin/JVM 21 transport lives in `connectors/slack-api`. It is independent of
the Playwright connector and accepts only an injected user access-token provider. The
default token-provider adapter uses `SlackOAuthClient.accessTokenProvider(accountKey)`,
so expiry/refresh remains owned by the OAuth credential vault.

## Request contract

A request includes the exact account/workspace key, Slack Web API method, JSON parameters,
and whether the method is a read or a write:

- `READ` requests may use bounded retries for rate limits, timeouts, transient network
  failures and HTTP 5xx responses.
- `WRITE` requests are never automatically retried. A timeout, disconnected connection,
  or server-side 5xx returns `AMBIGUOUS_WRITE_OUTCOME`, because Slack may have applied the
  mutation even though the client did not receive confirmation.
- All requests use HTTPS against `https://slack.com/api/` and
  `Authorization: Bearer <user token>`. No token is put in the URL or JSON request body.
- The HTTP layer posts JSON, disables automatic redirects, and never includes credentials,
  response bodies or message text in public diagnostic messages.

## Typed failures

The result contract distinguishes authentication/reauthentication, missing scopes,
rate limiting, request interruption, timeout, network failure, HTTP failure, Slack-level
API errors, invalid responses and ambiguous write outcomes. A `missing_scope` response
includes validated `needed` and `provided` scope sets when Slack returns those fields.
The Slack request ID header is preserved for support diagnostics.

Rate-limit state is keyed by workspace/account and method. The client honours a bounded
`Retry-After` delay, coordinates subsequent calls for the same key, and never waits past
the configured maximum delay. A delay beyond that maximum is returned to the caller
without an automatic retry.

## Pagination

`SlackCursorPaginator` follows `response_metadata.next_cursor`, not the number of items
returned in the current page. Slack can return a short page or even an empty page while
still providing another cursor. The paginator detects repeated cursors and enforces a
maximum page count; when that bound is reached it returns an explicit incomplete result
with the next cursor rather than implying completeness.

## Cache

`SlackApiResponseCache` is bounded, in-memory and workspace scoped. It canonicalizes JSON
parameters, supports TTL and LRU eviction, and provides workspace/method invalidation.
Caching is opt-in on each read request through `cacheTtl`; writes cannot be cached and
invalidate cached entries for the workspace. No stale-while-revalidate behavior is enabled.

## Verification

The module contains fake-transport contract tests and a local loopback HTTP server test.
Coverage includes Bearer authentication, request IDs, JSON bodies, missing scope, invalid
authentication, `429` / `Retry-After`, bounded retries, timeout/network categories,
ambiguous writes, cursor pagination (including empty pages with another cursor), cache
isolation/expiry/eviction and malformed JSON. CI does not contact a real Slack workspace.
