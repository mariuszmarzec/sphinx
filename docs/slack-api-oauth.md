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

## API mutation opt-in

Slack Web API message writes and reactions use the same Sphinx outbound authorization policy
and durable SQLite audit/denial store as the Playwright backend. They are separate explicit
opt-ins in the local `sphinx.json`:

```json
{
  "slackApi": {
    "mutations": {
      "sendEnabled": false,
      "reactionsEnabled": false
    }
  }
}
```

Both switches default to `false`. Enabling a switch exposes the corresponding API backend
capability; it does not authorize an operation by itself. A valid, non-empty
`workspace.security.outboundAllowlistRegex` or the supported typed Slack name allowlist
must still match the exact canonical destination. Missing/invalid allowlist, unavailable
durable audit/denial storage, workspace mismatch, stale/ambiguous destination identity or a
missing required OAuth scope blocks the operation before the Slack mutation.

For sends, Sphinx resolves the exact channel, 1:1 DM peer or Group DM from the selected
workspace directory before calling `chat.postMessage`. Thread replies bind the exact
conversation and root timestamp. The request ID is converted into a stable Slack
`client_msg_id` for duplicate-delivery protection. Mutating Web API requests are marked
`MUTATING` in the transport and are never automatically retried after an ambiguous response;
an unknown result must be reconciled, not blindly resent with a new request ID.

Reactions use the durable, single-use `EmojiReactionProposalService` claim/CAS path, the same
outbound allowlist and durable audit/denial store, and a fresh exact conversation identity
check. Direct-message policy is evaluated against the canonical peer user ID rather than the
`D...` conversation ID. The reaction switch remains off by default.

The low-level `conversations.mark` transport exists, but this does not yet expose a public
MCP read-state mutation. That operation stays unavailable until it is integrated into the
same guarded application path and exact-message confirmation contract.

## Current implementation boundary

OAuth, secure credential storage and CLI account management are implemented in #418.
The standalone Kotlin Web API transport is implemented in #419: it provides Bearer
authentication through the selected OAuth account, typed Slack/HTTP failure mapping,
scope and request-ID metadata, conservative retry handling, cursor pagination and a
workspace-isolated TTL cache. See [Slack Web API client](slack-api-client.md).

The API backend now wires directory resolution, conversation history/threads, message
search, and opt-in guarded message/reaction mutations into the shared MCP application
contract. Recent-message intake and unread-state reads remain unavailable until their
dedicated API adapters are implemented. The low-level `conversations.mark` transport is
not exposed as a public MCP operation yet. Unsupported operations stay visible in the
shared MCP catalogue as typed failures; API mode never falls back to Playwright.
