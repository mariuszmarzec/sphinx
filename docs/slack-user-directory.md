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

The production repository profile includes the global Slack search and People-result selectors under `slack.selectors.userSearch`. Keep these implementation selectors in `connectors/slack/src/main/resources/slack/slack-implementation.json`; do not move them into the workspace-specific `sphinx.json`. The profile targets the top navigation search trigger, query input and submitted People-result rows:

```json
{
  "slack": {
    "selectors": {
      "userSearch": {
        "searchTriggerSelector": "[data-qa='top_nav_search']",
        "searchInputSelector": "[data-qa='texty_input']",
        "userResultItemsSelector": "[data-qa='member_name']",
        "userIdAttribute": "data-member-id",
        "displayNameSelector": "xpath=."
      }
    }
  }
}
```

The runtime does not treat Slack's mixed autocomplete as a people directory. It fills the global search input, verifies the query, submits it with Enter, selects the exact `People` result-type filter and only then reads the configured People rows. This prevents entries under `Unreads & drafts`, recent places, channels or messages from being mistaken for user records. The selector must target rows on the submitted People results view, not `#c-search_autocomplete__suggestion_list`. The four required fields must be configured together. At least one name-field selector is required. Slack may place the stable `data-member-id` on the name node, a nested identity node or a containing suggestion element, so Playwright accepts only one unique valid `U...` or `W...` ID in the smallest result subtree/ancestor scope; it never derives an ID from visible text. When the result carries an ID, Sphinx closes the search overlay and confirms that the current conversation route stayed unchanged. When a People result omits the ID, Sphinx may navigate only through one unique result after the People filter has been applied (or the sole result for a canonical user-ID query), then must verify the resulting 1:1 DM header contains the canonical peer ID and that the conversation is READ; it leaves the verified DM open for the subsequent send. Multiple results, route mismatch or missing peer evidence fail closed. All access is serialized through the shared Playwright profile mutex. If the profile is absent or invalid, Sphinx still exposes the MCP search tool, but reports `liveSearchAvailable=false`. When live search succeeds, those returned People rows are treated as the authoritative filtered result set for that request even if Slack rendered a display name different from the queried username. When live search fails, it reports a typed `SLACK_USER_SEARCH_FAILED` error with a sanitized diagnostic reason rather than silently converting the failure into an empty candidate list.

To send to a user whose DM is not already open, Sphinx can receive the canonical peer ID in `destinationId` and an optional exact handle/display name in `recipientQuery`. The latter is a search hint only; the canonical ID remains authoritative. Both directory resolution and the sender's DM-opening path submit global Slack search with Enter and explicitly select `People` before reading candidate rows; the sender must not fall back to mixed autocomplete. Sphinx runs global People search itself, rather than requiring the operator to open the DM or requiring a pre-existing SQLite directory entry. It reads the ID from the result node, its containing result ancestors or a unique nested ID. If Slack omits that ID from the People result DOM, Sphinx clicks only a single exact-name People result (or the sole result for a canonical ID query) and accepts it only after the opened 1:1 DM header proves the requested peer ID. The visible name is never identity proof. The DM is left open for the send. Sphinx verifies the resulting workspace route, 1:1 DM kind, exact peer ID, READ state and composer binding before the normal allowlist/audit/final-send checks. If the route or peer cannot be proven, the send remains blocked. The conversation ID is obtained from the resulting Slack UI route; it is never derived from the user ID.

## Outbound safety

Finding a user is not authorization to message them. A resolved user ID still passes through the existing canonical allowlist, exact 1:1 DM peer verification, manual Sphinx confirmation, audit and final pre-click policy recheck. Group-DM identity is never treated as an individual user.
