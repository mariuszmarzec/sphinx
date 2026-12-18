# Slack thread reply structural evidence capture

The inventory has two passive capture purposes. Neither clicks Send or changes a Slack message.

## Empty-composer structural capture

Run from the Sphinx checkout in WSL/Linux:

```bash
./gradlew :connectors:slack:captureSlackUiInventory \
  -PslackWorkspaceUrl=https://sphinx-lab.slack.com \
  -PslackWorkspaceId=T0CJ373PAR1 \
  -PslackInventoryProfile="$HOME/.local/share/sphinx/slack-ui-inventory-profile" \
  -PslackInventoryOutput="$HOME/.local/share/sphinx/slack-thread-reply-evidence"
```

Open the global Threads view and show the intended test thread's reply composer empty. Do not type a draft or click Send. This confirms selector ownership and the empty-composer state only.

## Non-empty draft-state capture (never sends)

Use this mode only on a synthetic/test thread. It validates the exact channel/root pair, requires exactly one visible composer and exactly one Send control inside its owning `reply_container`, and records only draft presence plus Send state. Draft text is read transiently only to compute a boolean; it is never serialized.

For the currently captured unambiguous target:

- Workspace: `T0CJ373PAR1`
- Channel: `C0CK3QVB8AC`
- Root timestamp: `1794935682.674949`

Run:

```bash
./gradlew :connectors:slack:captureSlackUiInventory \
  -PslackWorkspaceUrl=https://sphinx-lab.slack.com \
  -PslackWorkspaceId=T0CJ373PAR1 \
  -PslackInventoryProfile="$HOME/.local/share/sphinx/slack-ui-inventory-profile" \
  -PslackInventoryOutput="$HOME/.local/share/sphinx/slack-thread-reply-draft-state" \
  -PslackInventoryCapturePurpose=thread-reply-draft-state \
  -PslackInventoryTargetConversationId=C0CK3QVB8AC \
  -PslackInventoryTargetRootTimestamp=1794935682.674949
```

When prompted, manually open that exact root in the global Threads view and type a harmless marker such as `Sphinx draft-state check` into its reply composer. **Do not click Send.** Type `CAPTURE` only after the text is present. The task aborts unless the exact root occurs once, the exact composer occurs once, the editor contains a non-empty draft, and there is exactly one visible `texty_send_button` in the same `reply_container`.

The task prints and records `aria-disabled`, native `disabled`, and Playwright's enabled state. It then asks you to delete the draft text and type `CLEARED`; it verifies that the same composer is empty before it exits. This avoids leaving an accidental unsent draft behind. Do not send the draft.

## Privacy and safety

The inventory does not export message bodies, draft text, user-facing names, form values, screenshots, cookies, browser storage, or network traffic. It records only structural DOM metadata, allowlisted channel/root identifiers, a boolean draft-presence signal, and Send enabled/disabled metadata. Do not share the browser profile.

Sphinx continues returning `THREAD_SEND_NOT_SUPPORTED` for every non-null thread target. A draft-state capture does not authorize or enable sending. The final acceptance still requires a separately authorized test reply in the synthetic workspace and a fresh post-send structural capture proving the exact body, operator author and exact root. Ambiguous outcomes must not be retried.
