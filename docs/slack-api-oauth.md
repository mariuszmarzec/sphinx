# Slack API user OAuth

Sphinx API mode authenticates as the signed-in Slack user. It does not request bot scopes,
does not reuse the Playwright browser profile, and does not scrape browser storage.

## One-time Slack app setup

1. Create or select the Slack app used by this Sphinx installation.
2. In **OAuth & Permissions**, enable **PKCE**. Slack marks an app as a public client when
   this is enabled; Slack documents this as a one-way setting that cannot be disabled
   without contacting Slack Support.
3. Add this exact redirect URL to **Redirect URLs**:

   `http://localhost:8765/slack/oauth/callback`

4. Copy the app's **Client ID** (not the Client Secret).
5. Put the Client ID and callback port into the local `sphinx.json`:

   ```json
   {
     "slackApi": {
       "oauth": {
         "clientId": "1234567890.1234567890123",
         "redirectPort": 8765
       }
     }
   }
   ```

   The installer copies `config/sphinx.example.json` as a starting point. Do not add a
   `client_secret`; the desktop public-client flow must not contain one.

## Login and account management

Run:

- `sphinx api login` — open Slack consent in the system browser and wait for the local callback.
- `sphinx api accounts` — list connected workspace/user identities and granted scope counts.
- `sphinx api logout T0123456789:U0123456789` — revoke and remove the selected account.
- `sphinx api` — launch the API-mode Sphinx process.

The callback listener binds only to localhost. The OAuth state is random and compared in
constant time. The PKCE verifier is created per login, kept in memory, and sent only to
Slack's token endpoint. The browser receives a URL using the user-centric
`/oauth/v2_user/authorize` flow; the callback code is exchanged using
`oauth.v2.user.access`. No Slack bot token is requested.

## Requested user scopes

The versioned scope matrix is in
`connectors/slack-api/.../SlackOAuthScopeMatrix.kt`. It includes:

- Conversation listing and message/thread history for public/private channels, 1:1 DMs,
  and group DMs.
- User directory and email lookup.
- Sending messages and opening direct/group conversations.
- Reading and writing reactions.
- User message search.

These are user scopes; no `scope=` bot permissions are requested. Additional API features
must add their exact documented scope through a reviewed change rather than silently
expanding the consent list.

## Credential handling

Tokens and the account registry are stored as records in the current OS user's native
credential store:

- Windows Credential Manager.
- macOS Keychain.
- Linux Secret Service through `secret-tool`.

There is no plaintext file fallback. On Linux, a Secret Service implementation (for example
GNOME Keyring or KWallet with Secret Service support) must be installed and unlocked.
Secrets are not placed in process arguments, application JSON, fixtures, stdout/stderr,
or diagnostic bundles. Unsupported OS credential stores fail closed.

The credential vault supports multiple workspace/user accounts. `sphinx api accounts`
lists identities but never prints access or refresh tokens. Logout revokes the access token
through Slack before removing the local credential.

## Token lifetime

The user-centric OAuth response is stored with whatever expiry and refresh fields Slack
actually returns. If the response includes a refresh token and expiry, the client can refresh
through `oauth.v2.access` and persist the replacement refresh token. Refresh tokens are
single-use: Sphinx does not blindly retry a refresh after an ambiguous network outcome.
If the user-access response does not provide refresh metadata, Sphinx treats the token as
non-expiring until Slack rejects it and the account must be reconnected.

## Current implementation boundary

OAuth, secure credential storage and CLI account management are implemented in #418.
The standalone Kotlin Web API transport is implemented in #419: it provides Bearer
authentication through the selected OAuth account, typed Slack/HTTP failure mapping,
scope and request-ID metadata, conservative retry handling, cursor pagination and a
workspace-isolated TTL cache. See [Slack Web API client](slack-api-client.md).

The API backend is wired into the shared MCP application contract for directory/user and
conversation resolution (#420), conversation history and thread replies (#421), message
search and permalink resolution (#422), and opt-in guarded message sends, thread replies
and reactions (#423). The MCP facade and public tool catalogue remain shared with the
Playwright backend; backend selection is fixed at process startup and there is no implicit
fallback between implementations.

API send and reaction capabilities remain disabled by default and require explicit local
configuration opt-in. Enabling them does not bypass the shared outbound allowlist,
authorization, durable audit and denial handling. Mutating Web API requests are not
automatically retried after ambiguous outcomes.

Recent-message intake, unread-state retrieval and the public guarded mark-as-read operation
remain unavailable in API mode. A low-level `conversations.mark` transport call is not a
public application/MCP capability. Saved items and user-group operations are also not
implemented. Unsupported operations remain visible through the common MCP catalogue and
return typed capability/scope errors; API mode never falls back to Playwright.
## Current implementation boundary

OAuth, secure credential storage and CLI account management are implemented in #418.
The standalone Kotlin Web API transport is implemented in #419: it provides Bearer
authentication through the selected OAuth account, typed Slack/HTTP failure mapping,
scope and request-ID metadata, conservative retry handling, cursor pagination and a
workspace-isolated TTL cache. See [Slack Web API client](slack-api-client.md).

The API backend is wired into the shared MCP application contract for directory/user and
conversation resolution (#420), conversation history and thread replies (#421), message
search and permalink resolution (#422), and opt-in guarded message sends, thread replies
and reactions (#423). The MCP facade and public tool catalogue remain shared with the
Playwright backend; backend selection is fixed at process startup and there is no implicit
fallback between implementations.

API send and reaction capabilities remain disabled by default and require explicit local
configuration opt-in. Enabling them does not bypass the shared outbound allowlist,
authorization, durable audit and denial handling. Mutating Web API requests are not
automatically retried after ambiguous outcomes.

Recent-message intake, unread-state retrieval and the public guarded mark-as-read operation
remain unavailable in API mode. A low-level `conversations.mark` transport call is not a
public application/MCP capability. Saved items and user-group operations are also not
implemented. Unsupported operations remain visible through the common MCP catalogue and
return typed capability/scope errors; API mode never falls back to Playwright.
