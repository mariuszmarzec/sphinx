# Changelog

All notable changes to Sphinx are documented here. This file begins with the 1.0.0 release candidate history; the release date and final commit will be recorded when the tag is published.

## [1.0.0] — Unreleased

### Added
- Local-first Slack triage through a dedicated Playwright Chromium profile and configurable DOM selectors.
- Durable per-conversation cursor, SQLite Inbox, JSONL recovery log, and Manul/Todo Local handoff.
- Loopback-only authenticated Streamable HTTP MCP host embedded in the Desktop process.
- Desktop Inbox, provider health, operator confirmation surface, lifecycle diagnostics, recovery markers and support export.
- `sphinx` launcher commands for run, doctor, install and guarded fast-forward update.
- Sanitized 110-state captured Slack DOM corpus and offline production-parser regression coverage.

### Safety and limitations
- Outbound manual and automatic send capabilities remain disabled by default; the checked-in allowlist is empty. No live send is part of release acceptance.
- Full live Slack crawl and Threads confirmation are waived by the operator for 1.0.0. Live coverage is NOT VERIFIED, not PASS; follow-up validation may happen after release.
- SQLite Inbox and detailed intake JSONL contain plaintext message content; encryption at rest and automatic retention/deletion are not implemented. Operator accepts this for 1.0.0 only with non-sensitive data; do not collect confidential, regulated, personal, customer or otherwise sensitive workplace content.
- Slack reaction execution is deferred beyond 1.0.0.
- The historical Desktop exit-code-1 incident remains root-cause unknown; lifecycle diagnostics and regression coverage do not retroactively identify its cause.

### Verification baseline
- Exact-main Build #1726 on `762d53e52ba19ef45bb1ebb32633404cb577387f`: installer, Playwright Chromium setup, Gradle `check assemble`, native packaged Desktop smoke all passed.
- JUnit artifact: 67 XML files, 464 tests, 0 failures, 0 errors, 0 skipped.
- This is a pre-release baseline, not a final release-tag verification. The final candidate SHA must be tested again after all release changes.
