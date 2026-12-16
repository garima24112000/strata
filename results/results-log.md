# Results log

Purpose: every measured number, with enough context to reproduce it. A number used anywhere else must have a row here.

| Date | Commit | Hardware | Configuration | Metric | Value | Baseline |
|---|---|---|---|---|---|---|
| 2026-12-16 | f69495b | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache` | CI Gradle build time (step 1.1 baseline) | 15 s | — |
| 2026-12-16 | 85ed1d5 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache`; load average ~17–20 before the run, swap 93% used | CI Gradle build time | 3 m 18 s | 15 s (f69495b) |
| 2026-12-16 | 85ed1d5 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache`; same commit rerun, load average 16.6 before, 33.6 after | CI Gradle build time | 3 m 9 s | 15 s (f69495b) |
| 2026-12-16 | 9435c5c | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache`; load average 44.7 before, 31.0 after; swap 93–95% used | CI Gradle build time | 2 m 50 s | 15 s (f69495b) |
| 2026-12-16 | 9435c5c | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache`; same run | Sum of protocol test-suite times (JUnit XML `time`) | 5.4 s | — |
| 2026-12-16 | a60f8a6 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache`; run on a commit with the same build inputs that is no longer in the history | CI Gradle build time (end of step 1.1) | 12 s | — |
