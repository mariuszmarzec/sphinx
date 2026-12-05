# Slack READ/UNREAD evidence capture

This utility captures the **currently visible global Threads view** in a real Slack workspace. The evidence now includes the visible conversation content so the operator and Sphinx maintainers can inspect actual thread context instead of trying to infer it from DOM row counts.

## What is exported

Schema version 3 contains two complementary views:

- `rows`: structural DOM diagnostics. A row is a rendered virtual-list item, not necessarily a thread or a message.
- `threads`: visible thread groups, each starting at a recognized Threads root heading and containing the visible messages up to the next root heading.

Each visible message may include:

- message body text, excluding sender/time headers, attachment-name labels, and reaction controls;
- sender display name;
- Slack message timestamp and visible timestamp label;
- channel identifier;
- links rendered inside message content;
- attachment file names;
- image alt/title text when present;
- reaction text, accessible label, and title when present.

Thread records include the visible root-heading text, root permalink, the root row index, the grouped messages, the correlated unread-marker result, and the operator's independent READ/UNREAD annotation.

The content fields are collected from visible DOM nodes. This is not a full workspace export: virtualized rows outside the viewport, collapsed content, and messages not currently rendered are not included. The utility does not scroll to fetch more rows.

## Run

Install the Playwright browser once if needed:

```bash
gradle :connectors:slack:installSlackBrowser
```

From the repository root, update to the latest `main` first and run:

```bash
git pull --ff-only origin main

gradle :connectors:slack:captureSlackReadStateEvidence \
  -PslackWorkspaceUrl=https://sphinx-lab.slack.com \
  -PslackWorkspaceId=T0CJ373PAR1
```

The task opens a dedicated persistent Chromium profile. Sign in interactively if needed, then:

1. Type `READY` in the terminal once the expected workspace is visible.
2. In the browser, manually select the global **Threads** view.
3. Keep the desired threads visible. Do not open a thread, click a row, hover, or scroll.
4. Return to the terminal and type `CAPTURE`.
5. The utility reports separate counts for thread groups, messages, and raw DOM rows.
6. For each thread heading, enter `R` only if you independently know it is READ, `U` only if you independently know it is UNREAD, or `?` if unknown. Pressing Enter records UNKNOWN.

The terminal prompts identify each thread by its root heading and previews of the **first and last visible messages**, including sender, visible timestamp, message text, and up to two attachment names. For example, the first sample conversation appears as `Thread #1` with `MarcuTester · 6:15 PM: obadajcie kota (edited) [obraz.png]` and `Sphinx Tester · 6:34 PM: piekny kot`; the second appears as `Thread #2` with `MarcuTester · 6:14 PM: @Sphinx Tester co u ciebie?` and `Sphinx Tester · 6:14 PM: wale w chuja`. If more than two messages are visible, the prompt shows the first and most recent visible message. This distinguishes threads sharing the same channel; the virtual-list row number is not used as the only identifier. Do not infer a state from boldness, color, a generic badge, or the capture's own unread-marker output.

## Output

Linux/WSL default:

- Evidence: `~/.local/share/sphinx/slack-read-state-evidence/read-state-evidence.json`
- Dedicated browser profile: `~/.local/share/sphinx/slack-read-state-profile`

Windows default:

- Evidence: `%LOCALAPPDATA%\\Sphinx\\slack-read-state-evidence\\read-state-evidence.json`
- Dedicated browser profile: `%LOCALAPPDATA%\\Sphinx\\slack-read-state-profile`

Optional overrides:

- `-PslackReadStateEvidenceOutput=/path/to/output`
- `-PslackReadStateEvidenceProfile=/path/to/profile`

Before sharing a capture, verify that it has `schemaVersion: 3`, `messageTextExported: true`, and a populated top-level `threads` array. Share only `read-state-evidence.json`, never the browser profile.

## Content and privacy warning

The evidence intentionally contains private workspace content: message bodies, display names, channel/thread labels, timestamps, message links, attachment names, and reaction details. Only run it in a workspace where you are authorized to inspect and export that content. Review the JSON and its destination before sharing it with another person or service.

The utility does not export passwords, one-time codes, cookies, browser storage, authentication tokens, or network traffic. It does not capture screenshots.

## Safety boundary

The task reads the already-visible global Threads DOM only. It never clicks, hovers, scrolls, opens a thread, marks a message read, advances Sphinx's watcher cursor, invokes Manul, or sends a message. The READ/UNREAD operator annotation is independent evidence, not a DOM-derived conclusion. If there is no independently known pair of READ and UNREAD examples, leave unknown states as UNKNOWN and keep production state fail-closed.
