# Results log

Purpose: every measured number, with enough context to reproduce it. A number used anywhere else must have a row here.

A number taken while the machine was heavily loaded (load average well above the 8 cores, swap
nearly full) is kept for the record but is **not usable as a baseline**: it measures the machine's
other work as much as Strata. The Note column says so.

| Date | Commit | Hardware | Configuration | Metric | Value | Baseline | Note |
|---|---|---|---|---|---|---|---|
| 2026-12-16 | f69495b | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache` | CI Gradle build time (step 1.1 baseline) | 15 s | — | — |
| 2026-12-16 | 85ed1d5 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache`; load average ~17–20 before the run, swap 93% used | CI Gradle build time | 3 m 18 s | 15 s (f69495b) | Heavy load: not usable as a baseline. |
| 2026-12-16 | 85ed1d5 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache`; same commit rerun, load average 16.6 before, 33.6 after | CI Gradle build time | 3 m 9 s | 15 s (f69495b) | Heavy load: not usable as a baseline. |
| 2026-12-16 | 9435c5c | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache`; load average 44.7 before, 31.0 after; swap 93–95% used | CI Gradle build time | 2 m 50 s | 15 s (f69495b) | Heavy load: not usable as a baseline. |
| 2026-12-16 | 9435c5c | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache`; same run | Sum of protocol test-suite times (JUnit XML `time`) | 5.4 s | — | Heavy load: not usable as a baseline. |
| 2026-12-16 | a60f8a6 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache`; run on a commit with the same build inputs that is no longer in the history | CI Gradle build time (end of step 1.1) | 12 s | — | — |
| 2026-12-16 | 07b2b66 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/planted.sh`: baseline plus 10 planted bugs, each `:protocol:test --rerun --no-daemon --no-build-cache` in a temporary worktree; load average 15.3 / 74.4 / 97.2 (1, 5, 15 min) at the start | planted-bug check wall time (start to table) | 39 m | — | Heavy load: not usable as a baseline. |
| 2026-12-16 | 07b2b66 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | same run, baseline (unpatched) `:protocol:test` | Gradle build time | 4 m 8 s | — | Heavy load: not usable as a baseline. |
| 2026-12-16 | 07b2b66 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | same run, baseline; Open Test Reporting start and finish times; 10,000 tries each | time per jqwik property (7 properties) | 15 s to 35 s | — | Heavy load: not usable as a baseline. |
| 2026-12-16 | 07b2b66 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | same run, baseline; Open Test Reporting start and finish times | slowest JUnit Jupiter test (`EncoderTest.deeplyNestedValuesEncodeAndParseWithoutRecursion`) | 0.76 s | — | Heavy load: not usable as a baseline. |
| 2026-12-16 | f9d8481 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/planted.sh`, same settings as the 07b2b66 run; load average 25.3 / 49.3 / 53.6 (1, 5, 15 min) at the start | planted-bug check wall time (start to table) | 21 m | — | Heavy load: not usable as a baseline. |
| 2026-12-16 | d2ea264 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.2.0 | `scripts/ci.sh --publish`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache`; load average not recorded | CI Gradle build time (end of step 1.3) | 1 m 11 s | 12 s (a60f8a6, end of step 1.1; fewer tests) | Load not recorded, so not usable as a baseline. Recorded in step 2.1, because adding a row needs a commit after the run. |
| 2026-12-17 | 79459f4 | Owner's Mac, 8 cores, 16 GiB RAM, Darwin 27.3.0 | `scripts/ci.sh --publish`: clean build in a temporary worktree, `--no-daemon`, `--no-build-cache`; load average 3.17 / 3.63 / 3.70 (1, 5, 15 min) before the run | CI Gradle build time (end of step 2.1; same tests as d2ea264) | 30 s | 1 m 11 s (d2ea264, load not recorded) | Recorded in step 2.2, because adding a row needs a commit after the run. |
