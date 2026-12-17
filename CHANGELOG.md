# Changelog

## [Unreleased]

### Added
- Post-1.0 Slack emoji reaction ADD/REMOVE proposals for exact messages, with a prepare-only MCP tool and a durable single-use Desktop confirmation. Provider execution is fail-closed, revalidates the outbound allowlist and requires complete captured selectors plus positive READ evidence. Offline tests pass; live Slack mutation remains NOT RUN / NOT VERIFIED.


All notable changes to Sphinx are documented here. This file records the Sphinx 1.0.0 release contents, validation baseline and accepted limitations.

## [1.0.0] — 2026-12-17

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
- The release workflow repeats installer, Chromium, full Gradle test, native package and process-smoke verification on the exact commit before creating the annotated `v1.0.0` tag and publishing assets. Consult the linked release workflow run for the final commit, test counts and publication result.
