# Section 7: power loss and the history checker

Purpose: what Section 7 built, how it was checked, what it found, and what is missing. Written at the end of the section (2026-12-25).

`kill -9` cannot show a missing sync, because the operating system still has every written byte. This section lets the power fail instead, on a simulated disk, and judges what the restarted server shows by what each client had been told.
What exactly holds, and under which conditions, is in [guarantees.md](guarantees.md); this page is not a second list of promises. **Everything here is simulated: no real power was cut.** LazyFS, the second opinion, was not run in this section; it was in step 8.8.

Numbers come only from the [results log](../results/results-log.md), rows of 2026-12-24 and 2026-12-25, and for LazyFS of 2026-12-27. All were taken on one 8-core Mac.

## What was built

The design is [ADR-005](adr/005-power-loss-history-checker.md).

| Part | What exists now |
|---|---|
| The simulated disk (`PowerLossDisk`) | Records every call of a run. Afterwards it builds the states that a power failure at any of these calls can leave: writes missing or torn, in 512-byte sectors; names and sizes on their own; garbage; blocks of deleted files |
| A history | One line of text for each command: what was sent and answered, its seq, its place and time, and which start of the server it belongs to. Several starts fit into one file |
| The checker (`HistoryChecker`) | Seven rules. The state found must be exactly the one after all writes up to some seq, and that seq must cover everything any client was told. Under `everysec` at most 32 MiB of log may be missing |
| The runs (`PowerLossTest`, `PowerLossRestartTest`) | The real server with 8 clients on the simulated disk; both levels, both connection layers; also several starts with process crashes, power failures and a failed sync between them |
| `scripts/power-loss.sh` | As many of these runs as asked for. A failure keeps the history, the disk's files and an explanation |
| `scripts/lazyfs.sh` | The crash harness on LazyFS, in a container. Not run in this section; run in step 8.8 |
| The log's files | Each has a random value of its own that every record's tag covers, so a record in a reused disk block is never taken for a new one |

### Why "every acknowledged key exists" is not enough

`a` is set to 1 and then to 2, `b` is set and deleted, and all of it is acknowledged. A start that finds `a = 1` and `b` has every key that was ever acknowledged, and yet it lost two acknowledged writes. What must survive is the order of writes up to a
point, not a set of keys. The example is ADR-005, section 4, and `HistoryRulesTest.r3EveryAcknowledgedKeyExistsIsNotEnough`.

## How it was checked

| Check | Result | Commit |
|---|---|---|
| Simulated power failures (`scripts/power-loss.sh`), 1,000 runs at each level | No wrong state. `always`: 280,144 power failures, 2,847,617 states, 0 committed bytes lost. `everysec`: 240,246 and 6,248,402, at most 20,000 bytes lost, the limit set in these runs | a944627 |
| Crash cycles (`scripts/crash.sh`): `kill -9` while 8 clients write | 1,000 of 1,000 kills explained at each level; 327,495 acknowledged writes, all kept | a944627 |
| Planted bugs (`scripts/planted.sh`) | 144 of 144 caught; the unmodified code passes | a944627 |
| Comparison with redis-server 8.12.2 (`scripts/compat.sh`) | 151 of 177 cases the same, 26 known differences, none new; the same on both layers and at both levels | a944627 |
| redis-py's own tests (`scripts/clients.sh --upstream`) | 59 of 79 pass, 20 fail for listed reasons, 0 unexpected, on each layer | a944627 |
| LazyFS (`scripts/lazyfs.sh`) | **Not run in this section**: Docker was not running. Run in step 8.8, with tables: 100 of 100 kills explained at each level, two planted missing syncs found | 956f0cd |

- The checker is checked too: wrong histories made by hand for each rule, and 16 planted bugs that must be caught through what clients were told, among them the four of the plan: a skipped sync, a record applied twice, half an `MSET`, and an early reply.
- The simulated disk is compared with a second, slower version of its model in random runs.
- No check here proves that there is no bug. The disk model is written from documentation, and its assumptions are listed in ADR-005, section 1.

## What was measured

| What | Result | Commit |
|---|---|---|
| Cost of the value for each file, pipelined `SET` at `always` | Event loop +0.3%, virtual threads -1.4%, within the spread of the rounds | 6eb8ea1 against 819b4c3 |
| Checking a history of 100,096 commands on 1,000 keys (prototype) | 88 ms | 468f27b |
| CI build time, before and after the runs were added | 2 m 46 s and 3 m 9 s, both on a machine whose load was high or not recorded | b36201f, 991636f |

## Decisions, and where they are explained

| Decision | Why, in one sentence |
|---|---|
| The states are built after a run, not by cutting runs short | One run gives a power failure at every call |
| Pieces of 512 bytes, each lost or kept on its own | The smallest unit in use; larger ones are made of it |
| Synced bytes that a drive destroys are simulated, but no guarantee covers them | The server cannot undo that, only refuse or say so |
| A value for each log file in every tag | On some file systems a freed block can show up in a new file, with genuine old records in it |
| The state is computed from the clients' commands, not from the log | A mistake in the log's encoding cannot hide itself |
| Guarantees from simulation only | The entries say "simulated" and "if the disk honours fsync" |

All are in [ADR-005](adr/005-power-loss-history-checker.md); smaller ones are in the [decision log](decision-log.md).

## Known to be missing or limited

- **LazyFS was missing at the end of this section; it ran in step 8.8** and found no fault of the server. Still missing: it does not test the sync of a directory, does not tear sectors, and ran on Linux in a container ([guarantees.md](guarantees.md)).
- **No real power failure**, and no drive that ignores a flush.
- **Only macOS and APFS.** Nothing was run on Linux in this section; since step 8.8 only the runs on LazyFS.
- **At most 32 MiB of acknowledged writes can be lost at `everysec`**, with no limit in time. That is the level's design.
- **Logs written before step 7.2 are refused.** Nothing had been released.
- **The log is never shortened**, and all data must fit in memory, as before. Section 8 changes the first.

## Real bugs and surprises

All but the first have an entry in the [journal](journal.md); the first is in ADR-005, section 1. Planted bugs are not listed.

| Step | What | Found by |
|---|---|---|
| 7.1 | An old record in a reused disk block could stop a start or bring back a write that was cut | a log made for it, while designing |
| 7.2 | A header from a deleted log file in an unfinished new one stopped the start | designing the fix for the one above |
| 7.2 | Garbage in the header of an unfinished log file stopped the start | the first random runs on the simulated disk |
| 7.3 | The crash harness no longer counted kills during the creation of a file | reading its output |
| 7.3 | The simulated disk could fill the heap of the tests | two planted bugs that seemed to be missed |

The first three were bugs of the server, all fixed in step 7.2; the runs of steps 7.3 and 7.4 found none. The last two were in the test tools.

## What comes next

Section 8 stores data in files of its own and shortens the log. The simulated disk and the checker are used for its crash points.
