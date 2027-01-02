# Slack user directory and people search

Sphinx maintains a local SQLite user directory in the existing `inbox.db`. Entries are scoped by the exact Slack workspace ID and canonical Slack user ID. Slack user IDs may start with `U` or `W`; Sphinx preserves both forms because Enterprise Grid uses `W`-prefixed global user IDs.

## What gets indexed

During background watcher scans and on-demand reads, Sphinx indexes:
- message authors and their observed display name/username;
- user IDs present in observed mentions;
- exact individual peers from visible 1:1 DM sidebar rows, but only when `directMessageSidebarPeerSelector` and its ID attribute are configured and identify exactly one member ID;
- the configured current operator.

Group-DM rows are deliberately excluded from individual user indexing. Partial observations merge into existing records and do not erase previously known names. The directory survives Sphinx restarts.

## MCP tools

- `sphinx_search_users` searches by exact Slack user ID, display name, real name or username. Matching is case-insensitive for names and returns all matching candidates plus match metadata.
- `sphinx_resolve_destination` uses the same user directory before preparing a DM destination. Ambiguous results remain ambiguous; Sphinx never chooses a person based only on a partial name.
- With `refresh=true` (default), a configured live People-search UI profile is queried through Playwright when resolving users. Results are merged into the local directory.
- If the People suggestion does not expose a canonical member ID in its DOM, Sphinx may click exactly one result whose visible label exactly matches the requested username/display name (or the sole result for a canonical U.../W... query), then reads the canonical ID from the resulting 1:1 DM header. The name is only a navigation hint; the DM header ID is the identity proof. The DM is left open so a subsequent send can use it without a second navigation.
- `refresh=false` searches only the local directory.

## Enabling live people search

The preferred lookup flow is the Slack recipient picker:

1. Click the **+** beside **Direct messages** (or Slack's equivalent New message/compose action).
2. Type the username or display name into the **To** field.
3. Read the contextual recipient suggestions while typing and select the exact person row.

This To-field directory is the primary source for users who have never sent a message to the operator. Sphinx reads the canonical `data-member-id` (`U...` or `W...`) from the exact recipient suggestion and never presses Enter to submit the query. The repository-owned selectors live under `slack.selectors.userSearch` in `connectors/slack/src/main/resources/slack/slack-implementation.json`; they include `newMessageButtonSelector`, `newMessageRecipientInputSelector`, `newMessageRecipientResultItemsSelector` and `newMessageRecipientUserIdAttribute`.

The global top-bar search is a secondary route. Sphinx types the query and reads the person from the contextual dropdown before submission. It must not press Enter: Enter submits a general Slack search for messages, files and channels, which is not an authoritative directory of all workspace members and can omit people with no prior message interaction. The global `userResultItemsSelector` must therefore target the person suggestions in that pre-submit dropdown, not submitted search results and not the surrounding mixed menu sections such as `Unreads & drafts` or recent places.

Both routes require unique, visible person rows and a canonical provider ID. When a result row omits its ID, Sphinx may use a single unambiguous contextual suggestion as a navigation-only candidate; it must then verify that the opened 1:1 DM header contains the requested peer ID, the workspace route is correct, the conversation is READ and the composer is bound to that DM before continuing. A visible name is never identity proof. Multiple candidates, missing peer evidence or a route mismatch fail closed. All browser access is serialized through the shared Playwright profile mutex. A failed live lookup returns a typed `SLACK_USER_SEARCH_FAILED` error with a safe diagnostic reason rather than silently presenting an empty cache result as authoritative.

To send to a user whose DM is not already open, Sphinx can receive the canonical peer ID in `destinationId` and an optional exact handle/display name in `recipientQuery`. The latter is a search hint only; the canonical ID remains authoritative. Both directory resolution and the sender's DM-opening path use the New message `To` recipient menu first and the pre-submit global contextual user suggestions second. Neither path presses Enter to submit a general Slack search. It reads the ID from the result node, its containing result ancestors or a unique nested ID. If Slack omits that ID from the recipient result DOM, Sphinx clicks only a single unambiguous suggestion and accepts it only after the opened 1:1 DM header proves the requested peer ID. The visible name is never identity proof. Sphinx verifies the resulting workspace route, 1:1 DM kind, exact peer ID, READ state and composer binding before the normal allowlist/audit/final-send checks. If the route or peer cannot be proven, the send remains blocked. The conversation ID is obtained from the resulting Slack UI route; it is never derived from the user ID.

## Outbound safety

Finding a user is not authorization to message them. A resolved user ID still passes through the existing canonical allowlist, exact 1:1 DM peer verification, manual Sphinx confirmation, audit and final pre-click policy recheck. Group-DM identity is never treated as an individual user.
