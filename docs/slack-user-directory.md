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
- With `refresh=true` (default), a configured live people-search UI profile is queried through Playwright when resolving users. Results are merged into the local directory.
- `refresh=false` searches only the local directory.

## Enabling live people search

The production repository profile includes the global Slack autocomplete people-search selectors under `slack.selectors.userSearch`. Keep these implementation selectors in `connectors/slack/src/main/resources/slack/slack-implementation.json`; do not move them into the workspace-specific `sphinx.json`. The profile targets the captured top navigation search trigger, contenteditable query input and member-name suggestions:

```json
{
  "slack": {
    "selectors": {
      "userSearch": {
        "searchTriggerSelector": "[data-qa='top_nav_search']",
        "searchInputSelector": "[data-qa='texty_input']",
        "userResultItemsSelector": "#c-search_autocomplete__suggestion_list [data-qa='member_name']",
        "userIdAttribute": "data-member-id",
        "displayNameSelector": "xpath=."
      }
    }
  }
}
```

The four required fields must be configured together. At least one name-field selector is required. The selector targets the member-name node in Slack's autocomplete People suggestions, not channel or message results. Slack places the stable `data-member-id` on a containing suggestion element rather than necessarily on the name node, so Playwright walks the name node and up to ten ancestors to find the nearest valid `U...` or `W...` ID. It never derives an ID from visible text. The source checks that the current workspace route is unchanged, closes the search overlay with Escape, and serializes all access through the shared Playwright profile mutex. If the profile is absent or invalid, Sphinx still exposes the MCP search tool, but reports `liveSearchAvailable=false`. It searches the local index; when a refresh finds no indexed match and live selectors are missing, it returns `USER_SEARCH_NOT_CONFIGURED` instead of presenting an empty result as authoritative.

To allow sending to a user whose DM is not already open, capture and add `openDirectMessageSelector` inside the people-result row. This selector must identify the exact UI action that opens a DM with that person (not merely open a profile). The sender searches using the requested name when available, filters results by the canonical requested Slack User ID, requires exactly one matching result and one visible/enabled action, clicks once, then verifies the resulting workspace route, 1:1 DM kind, exact peer ID from the DM header, READ state and composer binding before the normal allowlist/audit/final-send checks. The conversation ID is obtained from the resulting Slack UI route; it is never derived from the user ID. Without this captured action selector, unopened-DM sending remains unavailable and fails closed.

## Outbound safety

Finding a user is not authorization to message them. A resolved user ID still passes through the existing canonical allowlist, exact 1:1 DM peer verification, manual Sphinx confirmation, audit and final pre-click policy recheck. Group-DM identity is never treated as an individual user.
