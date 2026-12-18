# Slack thread reply structural evidence capture

This is a **read-only** capture to identify the Send control inside a test thread's reply composer. It is not a message-send test and it does not change Slack state.

The inventory exports structural DOM metadata only:
- element tag, role, safe `data-qa` token and parent index;
- allowlisted identity attributes such as `data-channel-id` and `data-thread-ts`;
- `aria-disabled` and native `disabled` as booleans/enums;
- a bounded label category such as `send-message`, never the raw label or title.

It does **not** export message bodies, draft text, user-facing names, form values, screenshots, cookies, browser storage, or network traffic. Do not share the browser profile.

## Capture

Run from the Sphinx checkout in WSL/Linux:

```bash
./gradlew :connectors:slack:captureSlackUiInventory \
  -PslackWorkspaceUrl=https://sphinx-lab.slack.com \
  -PslackWorkspaceId=T0CJ373PAR1 \
  -PslackInventoryProfile="$HOME/.local/share/sphinx/slack-ui-inventory-profile" \
  -PslackInventoryOutput="$HOME/.local/share/sphinx/slack-thread-reply-evidence"
```

The task opens a dedicated headed Chromium profile and asks for interactive sign-in if needed. After the workspace is loaded, manually open the global Threads view so the intended synthetic/test thread's reply composer is visible. Leave the editor empty. Do not type a draft and do not click Send. At the `CAPTURE` prompt, capture the unchanged visible DOM.

The output directory contains a manifest and one structural inventory JSON file. Review it locally before sharing; it can contain workspace identifiers and root timestamps, though it does not contain message text.

## What to inspect

Find the node with `dataQa = "texty_send_button"`. Follow its `parentIndex` chain and confirm that it is inside the same `reply_container` that contains the `message_input` with the expected channel/root identity. Check `ariaDisabled` and `disabled` without changing the composer. The distinct `texty_send_options_button` is a menu control and must not be mistaken for Send.

A passive capture of an empty composer is expected to show Send disabled. It establishes structure/ownership only; it does not prove that the control becomes enabled after text entry or that a sent message is rendered under the exact root.

## Current safety boundary

Sphinx continues returning `THREAD_SEND_NOT_SUPPORTED` for every non-null thread target. Do not use this capture to enable sending. The remaining live acceptance requires an explicitly authorized test reply in the synthetic Sphinx Lab workspace and a fresh post-send structural capture proving the exact body, operator author and new reply under the intended root. Ambiguous outcomes must not be retried.
