# Slack global user-search DOM capture

Use this when Slack's global people search visibly finds a person but Sphinx's
Playwright user resolver cannot resolve that person. The capture is read-only:
it never opens a result, opens a DM, or sends a message.

From the repository root:

```bash
./gradlew :connectors:slack:captureSlackUserSearch \
  -PslackUserSearchWorkspaceUrl=https://app.slack.com/client/T0CJ373PAR1 \
  -PslackUserSearchWorkspaceId=T0CJ373PAR1 \
  -PslackUserSearchQuery=mmawsff02 \
  -PslackUserSearchProfile="$HOME/.local/share/sphinx/slack-browser-profile" \
  -PslackUserSearchOutput="$HOME/.local/share/sphinx/slack-user-search-capture/mmawsff02.json"
```

A visible Chromium window opens using the same persistent profile as Sphinx
(`~/.local/share/sphinx/slack-browser-profile`). This reuses the existing Slack
session; do not create a separate profile or sign in again. Use Slack's global
search to search for the requested query, and expose the People results. Return
to the terminal and type `CAPTURE`.

The output records visible matching DOM nodes, their relevant structural
attributes (`data-qa`, `data-item-key`, member/user IDs, role, href and ARIA
labels), short visible text, and a bounded ancestor/outerHTML sample. It does
not save browser storage, cookies, network traffic, screenshots, traces, or
unrelated conversation content.

The output may still contain names and Slack identifiers. Review it locally
before sharing. Never commit a live capture or the browser profile.
