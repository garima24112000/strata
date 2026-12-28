# Section 8: flush, manifest and checkpoint

Purpose: what Section 8 built, how it was checked, what it found, and what is missing. Written at the end of the section (2026-12-27).

Until now the log was the only copy of the data on disk, and nothing in it was ever deleted. This section writes committed data into sorted table files in the background, lists them in a manifest, and deletes the log files that they cover.
What exactly holds, and under which conditions, is in [guarantees.md](guarantees.md); this page is not a second list of promises. **All data still has to fit in memory, and tables are not merged yet.**

Numbers come only from the [results log](../results/results-log.md), rows of 2026-12-26 and 2026-12-27. All were taken on one 8-core Mac.

## What was built

The design is [ADR-011](adr/011-flush-manifest-checkpoint.md).

| Part | What exists now |
|---|---|
| Memtable | The changes since the last freeze, beside the in-memory map. A write enters it when it commits, never when it executes. It is frozen at 64 MiB of charge or 256 MiB of log |
| Table | A sorted file with one entry for each key, list element or hash field, each with its seq. Every block has a checksum that also covers a random value of the file |
| Manifest | One small file with the list of tables, the checkpoint K and a clock floor. It is always replaced as a whole |
| Checkpoint K | Every write up to K is in the tables, and safe there. Flushes may finish in any order; they are installed in the order of their seqs, so K never passes a gap |
| Log deletion | When the manifest is safe, log files with nothing above K are deleted, oldest first |
| The start | Reads the manifest and all its tables, then only the log files from K + 1 on. It removes what an interrupted flush or deletion left |
| The gate | While two frozen memtables wait and the third is full, the log writes nothing more. Reads go on |
| Limits and errors | `--max-disk-bytes` counts log files and tables. The first failed call of a flush, an install or a deletion makes the server read-only until a restart |

### Why the order of the syncs matters

A table is synced before the manifest names it, and the manifest is safe before a log file goes. Each of these steps can be interrupted. At every such point either the old manifest with the whole log, or the new one with its tables, gives the same
state. ADR-011, section 6, has the list; `FlushScenariosTest` lets the process and the power fail at every one of its calls.

## How it was checked

| Check | Result | Commit |
|---|---|---|
| Simulated power failures (`scripts/power-loss.sh`), 1,000 runs at each level | No wrong state. `always`: 392,843 power failures, 8,942,624 states, 0 committed bytes lost. `everysec`: 352,132 and 16,170,868, at most 20,000 bytes lost, the limit set in these runs. 145,228 and 199,077 states had a torn sector | 9ce7483 |
| The same with the real limit of 32 MiB, 50 runs | At most 33,504,489 of 33,554,432 bytes lost | 9ce7483 |
| Crash cycles (`scripts/crash.sh`): `kill -9` while 8 clients write | 1,000 of 1,000 kills explained at each level; 337,183 acknowledged writes, all kept; 5,177 tables written, 52,489 log files deleted | 9ce7483 |
| LazyFS (`scripts/lazyfs.sh`) | 100 of 100 kills explained at each level, and 20 of 20 with a torn write; two planted missing syncs found | 9ce7483 |
| Planted bugs (`scripts/planted.sh`) | 175 of 175 caught, each by its named test and in the expected way | 9ce7483 |
| Comparison with redis-server 8.12.2 (`scripts/compat.sh`) | 151 of 177 cases the same, 26 known differences, none new; the same on both layers and at both levels. Two runs on a loaded machine failed first ([journal](journal.md)) | 9ce7483 |
| redis-py's own tests (`scripts/clients.sh --upstream`) | 59 of 79 pass, 20 fail for listed reasons, 0 unexpected, on each layer | 9ce7483 |

- **A new rule, R8:** at every crash the tables, read *without the log*, must be the state after exactly the writes 1 to K. Without it the log would hide a wrong table until it is deleted.
- **The log's records are compared with what clients sent** (step 8.9). After a kill nobody knows which of the last commands were written. The record must be exactly what one of the commands sent makes.
- The simulated runs use small memtables and log files, so that every run flushes and deletes many times. Some runs have the shipped sizes and write no table.
- No check here proves that there is no bug, and no real power was cut.

## What was measured

| What | Result | Commit |
|---|---|---|
| Cost of the memtables, whole server at `everysec`, pipelined (`HSET` was the closest to the limit of 10%) | `SET` -5.1%, `RPUSH` -4.3%, `HSET` -8.7%, on battery with a browser open | e3b6b8a |
| `HSET` again on a quiet machine | Not measured: the machine was not quiet (swap 2,714 MB, limit 512 MB; Low Power Mode on). The -8.7% above is still the latest figure | 9ce7483 |
| A start with a full disk (8 GiB) | 146 tables of 1,000-byte values: 15 to 20 s, at most 2.0 GiB of heap. 606 tables of 3-byte values: 71 to 77 s, at most 1.1 GiB | 9ce7483 |
| A start with about 100 tables | 10 to 15 s, at most 2.2 GiB of heap | 9ce7483 |
| A start with 1,000 tables and a higher limit | 107 to 112 s, at most 1.0 GiB of heap | 9ce7483 |
| Writing as fast as possible | At most one memtable waiting in every sample; the gate never closed | 9ce7483 |

The start times are a check, not a benchmark: the Mac was in Low Power Mode and partly busy.

## Decisions, and where they are explained

| Decision | Why, in one sentence |
|---|---|
| All data stays in the in-memory map, and tables are read only at a start | Flush and recovery can be tested against a map that is known to be right; reads from disk are Section 9 |
| The memtable is a hash map beside that map, sorted at the flush | The cost for the whole server stays under 10% |
| A table is begun only when its writes are synced in the log | A table can then never hold a write that a power failure takes from the log |
| Tables are installed in the order of their seqs | K is always the end of a range without gaps |
| A start replaces the manifest before it deletes anything | The rename of the old one may not have been safe |
| The manifest stores a clock floor | A flush that dropped an expired key must not see it live again when the clock is earlier after a restart |
| Any failed call of a flush makes the server read-only | One rule for every disk error; a second try can report a success that is not true |

All are in [ADR-011](adr/011-flush-manifest-checkpoint.md); smaller ones are in the [decision log](decision-log.md).

## Known to be missing or limited

- **Tables are never merged.** A server that keeps overwriting the same keys reaches `--max-disk-bytes` and becomes read-only (Section 11).
- **All data must fit in memory,** and a start reads every table. So a start gets slower with every table: over a minute with a full disk of tiny values (Section 9).
- **A flush at the shipped size of 64 MiB was never interrupted by a simulated power failure.** The simulated runs flush small memtables.
- **No real power failure**, and LazyFS says little about the manifest: few kills hit it before its sync.
- **A file system that does not report its free space:** the server does not start there a second time ([guarantees.md](guarantees.md)).
- **A client that writes at once after each start** can keep a server at its disk limit read-only, although a flush would make room (ADR-011, section 9).
- **The executor alone loses about 20% for `SET`** through the second map. The network hides it today (Section 15).

## Real bugs and surprises

All have an entry in the [journal](journal.md). Planted bugs are not listed.

| Step | What | Found by |
|---|---|---|
| 8.4 | After a failed directory sync of a flush, the log could start a file whose name was not safe, and acknowledge writes in it. Fixed in 8.5 | thinking through the errors of the deletion |
| 8.6 | `INFO` counted deleted log files until the next write, so a full server never showed that it had room again. Fixed in 8.7 | a new test |
| 8.8 | On LazyFS every start was refused, because it reports a disk of size 0 | the first run there |

The first two were bugs of the server. The others in the journal were in tests or scripts: tests that depended on timing, a planted bug caught for the wrong reason, patches that no longer applied, and the crash harness that guessed which of two
commands had been written (8.8, fixed in 8.9).

## What Section 9 must do

- **Drop data from memory once it is in a table,** and read it back without the executor waiting for the disk: pinned versions of the list of tables, a read pool, and replies that wait for it.
- **Settle three questions that ADR-011 left open:** how `DBSIZE` counts when a lookup can be a disk read; where the value comes from when an `EXPIRE` changes a string that is only on disk; and the block size and the bloom filter's format.
- **Decide how writes that need old data work** (`SET NX`, `INCR`, pushes, `HSET`), because the executor must not read the disk.
- **Start without reading every table.**
- Keep R8 and the crash runs. They judge the tables against what clients were told, and will also cover reads from tables.
