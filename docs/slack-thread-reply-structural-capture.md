# Slack thread reply structural evidence capture

The inventory has two passive capture purposes. Neither clicks Send or changes a Slack message.

## Empty-composer structural capture

Run from the Sphinx checkout in WSL/Linux:

```bash
./gradlew :connectors:slack:captureSlackUiInventory \
  -PslackWorkspaceUrl=https://sphinx-lab.slack.com \
  -PslackWorkspaceId=T0CJ373PAR1 \
  -PslackInventoryProfile="$HOME/.local/share/sphinx/slack-ui-inventory-profile" \
  -PslackInventoryOutput="$HOME/.local/share/sphinx/slack-thread-reply-evidence" \
  -PslackInventoryTargetConversationId=C0CK3QVB8AC \
  -PslackInventoryTargetRootTimestamp=1794935682.674949
```

Open the global Threads view and show the exact target test thread's reply composer empty. Do not type a draft or click Send. The capture fails closed unless the live DOM reader proves an AVAILABLE global Threads content view, exactly one observation of the requested root, exactly one corresponding snapshot entry, and at least one visible matching empty composer. A workspace-shell-only snapshot is rejected and is never labeled as thread-pane evidence.

## Non-empty draft-state capture (never sends)

Use this mode only on a synthetic/test thread. It validates the exact channel/root pair and every visible rendering of the matching composer. Slack can mirror the same composer in the Threads card and the right-hand detail pane; the capture accepts these as one logical thread only when each has its own `reply_container` and Send control and all renderings agree on draft presence and Send state. Draft text is read transiently only to compute a boolean; it is never serialized.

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

The task prints and records `aria-disabled`, native `disabled`, Playwright's enabled state, and the number of synchronized composer renderings. It then asks you to delete the draft text and type `CLEARED`; it verifies that the composer renderings are empty before it exits. This avoids leaving an accidental unsent draft behind. Do not send the draft.

## Privacy and safety

The inventory does not export message bodies, draft text, user-facing names, form values, screenshots, cookies, browser storage, or network traffic. It records only structural DOM metadata, allowlisted channel/root identifiers, a boolean draft-presence signal, and Send enabled/disabled metadata. Do not share the browser profile.

A failed initial composer check now returns a specific, content-free reason code instead of the former combined `THREAD_COMPOSER_NOT_EMPTY_OR_UNSYNCHRONIZED`: `THREAD_REPLY_COMPOSER_NOT_EMPTY`, `THREAD_REPLY_COMPOSER_DRAFT_MISMATCH`, `THREAD_REPLY_COMPOSER_MIRRORED_DRAFT_MISMATCH`, `THREAD_REPLY_COMPOSER_EDITOR_VALUE_UNAVAILABLE`, `THREAD_REPLY_COMPOSER_RENDERINGS_INVALID`, `THREAD_REPLY_SEND_CONTROL_STATE_UNREADABLE`, `THREAD_REPLY_SEND_CONTROL_STATE_MISMATCH`, `THREAD_REPLY_SEND_READINESS_MISMATCH`, `THREAD_REPLY_SEND_READY_WITH_EMPTY_COMPOSER`, or `THREAD_REPLY_SEND_DISABLED_AFTER_DRAFT`. The checker compares editor text transiently in memory and never returns or logs draft contents. These outcomes occur before editor fill and before Send; they are diagnostic preflight failures, not evidence that a provider mutation occurred.

Thread-reply sending is implemented behind the separate `slack.threadRepliesEnabled` setting, which defaults to `false`; absent explicit opt-in, the connector continues returning `THREAD_SEND_NOT_SUPPORTED`. The current sender supports channel threads only and requires a known baseline latest-reply timestamp. It clicks only the composer inside the canonical global Threads card, after checking that the detail-pane rendering has the same draft and Send state. Success is returned only after a fresh Threads snapshot proves the exact new reply, author and root. Click or verification ambiguity is terminal and must never be retried. A passive draft-state capture is not authorization: live acceptance still requires an explicitly authorized test reply in the synthetic workspace and before/after evidence. Keep the setting disabled until that separate acceptance is complete.
