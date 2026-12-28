# Section 6: the write-ahead log

Purpose: what Section 6 built, how it was checked, what was measured, and what is missing. Written at the end of the section (2026-12-24).

Strata now keeps its data when the process dies. Every change is written to a log before it is answered, and the server recovers from the log when it starts. What exactly holds, and after which failure, is in
[guarantees.md](guarantees.md); this page is not a second list of promises. **A power failure is not claimed yet**: Section 7 tests it.

Numbers come only from the [results log](../results/results-log.md), rows of 2026-12-24 for 64e5380 and b781e48 unless another commit is named. All were taken on one 8-core Mac, with the client on the same machine.

## What was built

The design is [ADR-004](adr/004-write-ahead-log.md).

| Part | What exists now |
|---|---|
| The log's files | One record per command, with a sequence number, a checksum and a keyed tag; files of 64 MiB; a secret log id; a lock against a second server |
| `--durability always` (the default) | A write is answered after its record is synced. Writes that arrive during a sync share the next one |
| `--durability everysec` | A write is answered after its record is written; a second thread syncs about once a second. At most 32 MiB of acknowledged log records are not synced. A warning after 2 s, no new acknowledgement from 10 s on until the disk has caught up |
| `--durability none` | Nothing is saved, as before this section |
| Failure | The first failed write or sync is final: the writes from there on get `-UNCERTAIN`, and the server is read-only until it is restarted |
| Recovery | An interrupted last write is cut and reported. Damage to records known to be synced stops the start |
| Stopping on a stalled disk | The log waits 8 s of the 10 s a shutdown may take. Then the waiting clients get `-UNCERTAIN` and the server's log says what is at risk |

## How it was checked

| Check | Result | Commit |
|---|---|---|
| Crash cycles (`scripts/crash.sh`): `kill -9` while 8 clients write, a new start, and every reply and everything read afterwards must fit one order of the writes | 2,000 of 2,000 kills explained, 1,000 at each level. All 330,731 acknowledged writes were kept. 820 kills came while a new log file had no record yet | b781e48 |
| Planted bugs (`scripts/planted.sh`) | 119 of 119 caught, each by its named test; the unmodified code passed first. 23 of them are bugs of the log | 64e5380 |
| Comparison with redis-server 8.12.2 (`scripts/compat.sh`), at `always` and at `everysec` | 177 cases: 151 the same, 26 different, all listed with a reason; the same on both servers and at both levels | 64e5380 |
| redis-py's own tests (`scripts/clients.sh --upstream`) | 79 on each server: 59 pass, 20 differ as listed | 64e5380 |
| A real file system frozen for 14 s, at `everysec` | Longest age of an acknowledged write that was not synced: 14.06 to 14.07 s. Warning after 2 s; reads went on | 0de3793 |

`kill -9` cannot show a missing sync, because the system still has every written byte. The order of writes and syncs is tested with test disks instead. No check here proves that there is no bug.

## What was measured

**`SET` with 100-byte values, per second** (64e5380; medians of the 5 to 9 rounds that no other process disturbed; redis-server with its append-only file on).

| Server | 1 client | 50 clients | 500 clients |
|---|---|---|---|
| Event loop, `none` | 21,972 | 139,276 | 143,870 |
| Event loop, `everysec` | 19,743 | 135,306 | 143,164 |
| Virtual threads, `none` | 20,256 | 99,857 | 105,168 |
| Virtual threads, `everysec` | 17,933 | 100,107 | 106,045 |
| redis-server, `everysec` | 30,315 | 143,944 | 143,208 |
| Event loop, `always` | 325 | 8,396 | 83,619 |
| Virtual threads, `always` | 323 | 8,355 | 81,633 |
| redis-server, `always` | 331 | 6,588 | 40,290 |

**p99, ms**

| Server | 1 client | 50 clients | 500 clients |
|---|---|---|---|
| Event loop, `none` | 0.06 | 0.46 | 2.49 |
| Event loop, `everysec` | 0.06 | 0.53 | 5.23 |
| Virtual threads, `none` | 0.06 | 0.53 | 4.62 |
| Virtual threads, `everysec` | 0.07 | 0.56 | 5.61 |
| redis-server, `everysec` | 0.04 | 0.26 | 1.93 |
| Event loop, `always` | 4.03 | 6.91 | 8.43 |
| Virtual threads, `always` | 4.04 | 7.26 | 8.50 |
| redis-server, `always` | 3.99 | 8.60 | 17.49 |

- **`always`:** one client waits for one sync of about 3 ms per write, in Strata as in Redis. With 500 clients the event loop did about twice as many writes as redis-server.
- **`everysec`:** redis-server is faster with one client and has the lower p99 in every column. With 500 clients the event loop's p99 is about twice as high as without a log.
- About 143,000 a second is probably the load generator's limit, so equal numbers there do not show equal servers.

**With the log off** (2581e06, before this section, against 64e5380 with `--durability none`): in runs that nothing disturbed, no median of eight cases differed by more than 1.6%, less than the spread between runs. For
virtual threads only 1 of 4 runs of the new code was undisturbed, so that half is weaker.

**Starting with 1 GiB of log** (medians of 4 or 5 starts)

| Values | Records | Log in the file cache | Log not in the file cache |
|---|---|---|---|
| 100 bytes | 6.03 million | 3.50 s | 3.57 s |
| 1 KiB | 0.97 million | 1.20 s | 1.29 s |

The number of records decides the time, not reading the disk.

## Decisions, and where they are explained

| Decision | Why, in one sentence |
|---|---|
| `always` is the default | The safe choice should be the one you get by doing nothing |
| A failed sync is never tried again | After a failure the system may have dropped the data, and a second sync can still say "done" |
| New writes wait while the disk stalls | Everything goes on by itself when the disk recovers |
| A keyed tag in every record | A client must not be able to store a value that looks like a record; it costs about 4% with pipelined writes |
| Damage to synced records stops the start | Going on would silently lose acknowledged writes |
| The last file is written again at every start | After a failed sync, records can be readable and still not be on the disk |

All are in [ADR-004](adr/004-write-ahead-log.md); smaller ones are in the [decision log](decision-log.md).

## Known to be missing or limited

- **Power failure and crashes of the operating system** are not tested and not claimed.
- **The log is never shortened.** It ends at 8 GiB (`--max-log-bytes`, since step 8.6 `--max-disk-bytes`), then the server is read-only. Every start reads all of it. Section 8 changes both.
- **All data must fit in memory**, as before.
- **After any disk error the server needs a restart** before it accepts writes.
- **Only one Mac, only APFS.** Nothing was run on Linux. Network volumes are refused.
- **Records per sync are not measured**, because the server does not count its syncs.

## Real bugs and surprises

Each has an entry in the [journal](journal.md). Planted bugs are not listed.

| Step | What | Found by |
|---|---|---|
| 6.1 | On a network volume Java can answer a failed full sync with a plain one, out of sight | reading the JDK's source |
| 6.2 | The search for a later record could have made a start take hours | working out its cost, before any code |
| 6.3 | The tag cost 4% of pipelined writes, not the 0.6% a tight loop predicted | a measurement |
| 6.4 | The crash harness never killed the server while it created a file | counting such kills |
| 6.5 | Stopping on a stalled disk was logged as an internal error, and waiting clients got a closed connection and no answer | a test for this case |

The journal also has three mistakes in tests and one in a planted bug.

## What comes next

Section 7 simulates a power failure and adds a history checker that knows what each client was told.
