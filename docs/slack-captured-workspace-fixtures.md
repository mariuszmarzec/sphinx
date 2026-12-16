# Captured Slack workspace fixtures (110 states)

The Slack connector has two complementary offline fixture layers:

- `mock-workspace.html` remains the deterministic, interactive Playwright harness for message parsing and UI behavior.
- `captured-workspace-fixtures.tar.xz` is the original 53-state sanitized structural baseline.
- `captured-workspace-fixtures-110.tar.xz` adds 110 sanitized DOM snapshots captured from the real Sphinx Lab workspace, with a redacted capture map and view graph.

The 110-state archive contains 110 HTML snapshots, `manifest.json`, `capture-map.json`, `index.html`, and `CAPTURE-PROVENANCE.txt`. The map connects each sanitized scenario to a coarse surface and normalized route and records the redacted navigation graph (36 nodes, 142 edges). The canonical XZ archive (39,068 bytes) is stored as five ordered binary resource segments (`captured-workspace-fixtures-110.tar.xz.part-00` through `part-04`) and is reassembled in memory by the test. The test verifies the SHA-256 checksum before extraction.

## Privacy and scope

The corpus preserves structural DOM hooks for selector and parser regression tests. It does not preserve message text, names, dynamic IDs, visual styling, scripts, screenshots, traces, network events, or the authenticated browser profile. It is not a visually faithful or interactive Slack clone; use the existing synthetic mock for interaction tests.

The parser coverage test inspects all 110 states and finds 30 message-bearing snapshots: 21 `conversation-or-entity`, 5 `direct-messages`, and 4 `workspace-shell` states. Across those snapshots it identifies 85 message containers retaining both the real `data-qa` message-text and sender hooks. It clones those message nodes into one offline fixture, adds synthetic conversation rows plus synthetic message IDs, channel IDs, sender IDs, timestamps, and text, then passes the combined fixture through the production `PlaywrightSlackMessageSource` in `MOCK` mode. The test asserts that all 85 synthetic messages are read from all 30 captured states. The synthetic values are test scaffolding, not data recovered from Slack; original message text, names, and dynamic IDs remain redacted.

The source crawl captured 110 states and attempted 142 interactions without interaction failures. It visited 34 of 36 discovered view nodes; 2 remained unvisited. The archive deliberately records `coverageComplete=false` and `workspaceCoverageComplete=false`. Do not describe this capture as a complete workspace crawl.

## Verification

Run the captured structural corpus test with local Chromium installed:

```bash
gradle :connectors:slack:test \
  --tests 'dev.mariusz.sphinx.connectors.slack.PlaywrightSlackCapturedWorkspace110ArchiveTest' \
  --no-daemon --stacktrace
```

The test reassembles the five archive segments and checks the archive SHA-256, then validates archive entries and paths, manifest-to-map state correspondence, view-graph references, explicit incomplete coverage, privacy redaction, and offline Playwright loading of all 110 HTML snapshots without network requests. A second test in the same class combines the retained message nodes from all 30 message-bearing snapshots and asserts that the production `PlaywrightSlackMessageSource` parses all 85 synthetic messages offline.

Run the full Slack connector test suite:

```bash
gradle :connectors:slack:test --no-daemon --stacktrace
```
