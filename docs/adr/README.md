# Architecture decision records

Purpose: one record per significant design decision, with its options, failure modes and tests.

New ADRs start from [template.md](template.md). Status is one of: Not started, Proposed, Accepted, Superseded.
Accepted ADRs take precedence over the plan.

Backlog issues are named B1 to B8 (the plan's numbering); GitHub issue numbers differ.

| ADR | Title | Plan days | Status | Issues |
|---|---|---|---|---|
| [ADR-001](001-server.md) | Server (connection handling: virtual threads or event loop) | Day 3 | Accepted | None |
| [ADR-002](002-io-model.md) | I/O model | Day 2 | Accepted | None |
| [ADR-003](003-ordering-visibility-commit.md) | Ordering, visibility, commit | Days 2–6 | Accepted | [B1 (#2)](https://github.com/garima24112000/strata/issues/2), [B2 (#3)](https://github.com/garima24112000/strata/issues/3) |
| [ADR-004](004-write-ahead-log.md) | Write-ahead log, durability limits and checkpoint | Days 6, 8 | Accepted | [B3 (#4)](https://github.com/garima24112000/strata/issues/4), [B4 (#5)](https://github.com/garima24112000/strata/issues/5) |
| [ADR-005](005-power-loss-history-checker.md) | Power loss and the history checker | Day 7, extended Days 8, 10, 11, 17, 18 | Accepted | [B5 (#6)](https://github.com/garima24112000/strata/issues/6) |
| ADR-006 | Fencing and leases | Day 18 | Not started | [B6 (#7)](https://github.com/garima24112000/strata/issues/7), [B7 (#8)](https://github.com/garima24112000/strata/issues/8) |
| ADR-007 | Catch-up limits | Day 17 | Not started | [B8 (#9)](https://github.com/garima24112000/strata/issues/9) |
| [ADR-008](008-resp2-parser.md) | RESP2 parser and encoder | Day 1 | Accepted | None |
| [ADR-009](009-expiry-counters-mset.md) | Expiry, counters and atomic multi-key writes | Day 4 (MSET's record: Day 6) | Accepted | None |
| [ADR-010](010-lists-hashes.md) | Lists, hashes and the storage interface | Day 5 (storage: Days 6, 8, 11) | Accepted | None |
| [ADR-011](011-flush-manifest-checkpoint.md) | Flush, manifest and checkpoint | Day 8 | Accepted | [B4 (#5)](https://github.com/garima24112000/strata/issues/5) |
