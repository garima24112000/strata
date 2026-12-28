# ADR-004: Write-ahead log, durability limits and checkpoint

Purpose: how a write reaches the disk, when its reply may leave, how much can be lost and when, and how a
restart rebuilds the state.

- Status: Accepted (2026-12-23, approved by the owner with one change: the log id in every record's checksum, sections 1 and 8; the
  keyed tag was added the same day by the owner's decision). Changed on 2026-12-24 by the owner's decision (step 7.2): a random value for each file in every tag.
  Amended on 2026-12-26 (step 8.4) where [ADR-011](011-flush-manifest-checkpoint.md) changes it: sections 2, 8 and 9
- Date: 2026-12-23
- Step: 6.1 (design); 6.2 (log id in the checksum, accepted); 6.3 (keyed tag in every record); 6.4 (threads of `everysec`, section 6; four points accepted by the owner, step 6.5); 7.2 (a value for each file in its header and in every tag, sections 1 and 8); built in steps 6.2 to 6.5. The flush checkpoint (B4) is in ADR-011, not here
- Issues: B3 (byte limit and time target). Builds on B2 (ADR-003). B4 is ADR-011's

## Context

Until now a restart loses everything. This ADR puts a log behind the `CommitStage` interface of ADR-003. Every write is
appended to the log, and its reply waits until the log has reached the level the server runs at.

What earlier decisions fix:

- **ADR-002.** The executor never does disk I/O and never waits. Pending-write credit (256 MiB) bounds writes that are not
  yet committed.
- **ADR-003.** The commit stage reports "committed through S", then at most one "failed from F". `always` commits when a record
  is synced, `everysec` when it is written. A failure is final until a restart.
- **ADR-009.** Every record carries its command's time, never decreasing along the log, across restarts too (E-4).
  Replay never reads the clock (E-1) and removes nothing (section 3a). `MSET` is one record.
- **ADR-010.** Two more effects, `ListWrite` and `HashWrite`. All effects hold results, not changes. `storage` sees only bytes.

Words used below:

| Term | Meaning |
|---|---|
| written | `write` returned: the record is in the operating system's memory. It survives `kill -9`, not a power failure. |
| synced | `FileChannel.force` returned after the record was written. |
| C, D | The commit point (ADR-003), and the durable point: every record with seq ≤ D is synced. Under `always`, C ≤ D. Under `everysec`, D ≤ C. |
| U | Unsynced acknowledged bytes: the log bytes of the records in (D, C]. |

All measurements are from the development Mac (Apple M3, APFS, Java 21.0.13.1) on 2026-12-23, with throwaway prototypes that
are not Strata code. They are in the [results log](../../results/results-log.md).

## 1. Record format

### Options

- **What a record is.** (a) One record per command (chosen): one checksum covers a whole `MSET`, so it is there or it is not.
  (b) One record per key with begin and end markers: recovery must then find and undo half a batch.
- **Integers.** (a) Fixed width (chosen): simple, and easy to check by hand. (b) Variable width: saves about 25 of the 62 bytes a
  `SET` adds. Worth another look only if log volume becomes a problem.
- **Where the checksum goes.** (a) After the body (chosen): a 128 MiB record is encoded, summed and written in one pass.
  (b) In front: a large record needs a pass for the sum and another to write.

### Format, version 1

All integers are big-endian. A segment file is one header, then records with nothing between them.

**Segment header, 72 bytes**

| Field | Bytes | Meaning |
|---|---|---|
| magic | 8 | `STRATAWL` |
| format version | 4 | 1 |
| header size | 4 | 72 |
| first seq | 8 | seq of the first record this file will hold |
| time floor | 8 | highest record time before this file, 0 if none |
| log id | 8 | random (`SecureRandom`), chosen when the directory is created; the same in every file. Never shown, see below |
| secret | 16 | random, chosen with the log id: the key of every record's tag. **Never shown**, see below |
| file value | 8 | random (`SecureRandom`), new for **every file that is created**, also for the copy that a start makes of the last file. In every tag of this file, see below |
| reserved | 4 | 0 |
| CRC32C | 4 | of the 68 bytes before it |

**Record**

| Field | Bytes | Meaning |
|---|---|---|
| length | 4 | bytes of the body |
| body: type | 1 | 1 = a write |
| body: seq | 8 | exactly the previous record's plus 1 |
| body: time | 8 | the command's executor time; never less than the previous record's |
| body: synced | 8 | D when this record was encoded (used in section 8) |
| body: count | 4 | number of effects, at least 1 |
| body: effects | | see below |
| CRC32C | 4 | of the log id, the length and the body, in that order. The log id is not stored in the record |
| tag | 8 | SipHash-2-4 with the secret as its key, over the file value of this file's header, then the length, type, seq, time, synced, count and CRC32C, as they stand in the files (45 bytes). Its 8 bytes are in the order the paper gives, lowest first |

**Effects.** `bytes` is a 4-byte length and the bytes. `at` is 8 bytes; "no expiry" is −2^63, as in memory.

| Kind | Effect | Holds |
|---|---|---|
| 1 | `Put` | key bytes, `at`, value bytes |
| 2 | `Delete` | key bytes |
| 3 | `Expire` | key bytes, `at` |
| 4 | `ListWrite` | key bytes; generation, head, tail, `at`; first index; count; that many element bytes |
| 5 | `HashWrite` | key bytes; generation, field count, `at`; count of puts, each field bytes and value bytes; count of removed, each field bytes |

- **The checksum covers the length**, so a damaged length cannot pass. A block of zeros is not a valid record either.
- **The checksum finds damage; the tag proves who wrote the record.** Section 8 depends on the tag: a client chooses the bytes of its values, and could otherwise
  store a value that contains a valid record. Through the CRC32C the tag stands for the effects too.
- **Why SipHash-2-4.** It is a keyed hash made for short inputs, with a published analysis ([paper](https://www.aumasson.jp/siphash/siphash.pdf)). A CRC cannot do this work even with a secret in it: it is linear, and keeps only 32 bits. HMAC-SHA-256 would
  do, but costs far more per record. The JDK offers no SipHash to applications and the build has no library for it, so Strata has its own, about 50 lines
  written from the paper. It is tested against the paper's example and all 64 vectors of the authors' reference code.
- **Where the secret is.** Only in the header of each log file, in plain form, and in the server's memory. A file of its own would add a way to lose the log: without the
  secret no record can be checked. Every file having it, a copied directory is complete.
- **A client can never read it.** No command reads a file, the header is never decoded into anything that reaches a reply, and the class that holds the log id and the
  secret prints neither. They appear in no `INFO` field, reply, log line or error message, not even when two files disagree about them. Tests look for both, as
  bytes, hexadecimal and decimal, in all of these. Whoever can read the log files knows them, and has all the data anyway.
- **The file value ties a record to its file** (step 7.2). A start copies the last file and frees the blocks of the original, and Section 8 will delete whole files. Some file systems can show such a freed
  block inside a new file after a power failure ([ADR-005](005-power-loss-history-checker.md), section 1). Its records are genuine: right log id, right secret, right checksum. Only the file value gives them away, so
  they fail the tag and are junk like any other bytes. Therefore a start gives each record it copies a new tag. The value is not a secret; without the secret it helps nobody.
  *Not chosen:* a random value for each start instead of each file: two files of one start would share it, and Section 8 deletes files while the server runs. The 4 reserved bytes of the old header: 32 bits are few
  when every start adds a file.
- **The format is still version 1,** although the header and the tag changed in step 7.2: no release has written the earlier form. A log written before that step is refused as damaged.
- **The log id** is also in every checksum, so a record of another log is bad for two reasons. It is not a name for the server: replication (Section 16) needs an identifier of its own.
- A `SET` costs 62 bytes besides its key and value. An `LPUSH` of 100 bytes to a 10-byte key takes 208 bytes, whatever the
  length of the list (ADR-010's prototype estimated 180).

### Versions

| Situation | What the server does |
|---|---|
| A file has a newer version than the server knows | Refuses to start, names the file and both versions, changes nothing. In a last file without records, whose header may be torn, this needs a header size that fits into the file; otherwise it is an unfinished file (step 7.2). |
| A file has an older version | Reads it with that version's rules. New files are written in the current version. |
| An unknown record type or effect kind in a record whose checksum and tag are right | Refuses to start. It is never skipped: skipping would lose a write. |

Any change to a byte of the format gives it a new version number.

### The largest record

A request is at most 128 MiB **counting its framing**, and at most 1,048,576 elements (ADR-008). Per element, the log adds at most 5
bytes more than the shortest RESP framing does, for each of the 524,287 pairs of an `MSET` (17 bytes against 12); for `DEL`, pushes and
`HSET` it adds less than RESP does. So the largest record is below 128 MiB + 2.6 MiB.

- **Limit: 136 MiB.** A length above it is damage, found before any memory is allocated for it. Writing one is a bug and stops the server.
- **How it is written.** Records are encoded into one reused 4 MiB buffer. A larger record goes through the same buffer in pieces, with a running
  checksum, so no buffer is ever sized by a record. Its seq is reported only after its last byte is written.
- A record is never split over two files. A file can therefore be as large as the 64 MiB target plus one record.

## 2. Files

| Question | Decision | Why, and what else was considered |
|---|---|---|
| Directory | `--dir PATH`, default `strata-data` in the working directory; printed at start | It must be easy to find. Created if missing, and its parent is then synced. |
| Name | `wal-<first seq, 19 digits>.log` | Sorting by name is sorting by seq. A counter would need the header to order files. |
| Size | A new file starts when the next record would pass **64 MiB** | Section 8 deletes whole files, so smaller files free space sooner. 16 MiB would mean more than one new file a second at the highest rate measured. |
| Preallocation | **None** | Measured: a sync after an append to a growing file takes 2.93 ms, and to a zero-filled one 2.97 ms, so here it gains nothing. The end of the file is then the end of the log. On Linux it may help; measure there first. |
| One server per directory | A lock on the file `LOCK`, which also holds the process id | Two servers on one log would destroy it. The system frees the lock when the process dies, also by `kill -9`. |
| Network volumes | Refused (NFS, SMB, WebDAV and similar); an unknown type gets a warning | Section 3. |

**Creating a file.** Nothing is acknowledged from a file that might vanish:

1. The previous file is synced. **Only the last file can ever hold unsynced records.** Recovery depends on this.
2. Create the new file (it must not exist), write its header, and sync it.
3. Sync the directory. Only now may a record go into the file.

This takes about 7 ms once per 64 MiB. If the process dies between steps 2 and 3, the last file is empty or has a partial header, and recovery removes it.

**Deleting files** starts in Section 8: oldest first, then sync the directory. A power failure in between can leave gaps, because each deletion reaches the disk on its own (ADR-005, section 1). A start accepts them only among files that it does not need (ADR-011, section 7, the chain). Which files go, and who deletes them: ADR-011, section 6.

**Disk full (ENOSPC).** It can appear at `write`, at `force` (on systems that allocate late) or when a file is created. All are a failure at F
(section 7): no waiting for space and no second try, because a rule with one case is easier to trust. After a restart recovery needs room for one copy
of the last file. Without it the server refuses to start and says how much is missing.

## 3. What a sync does on macOS and on Linux

**Finding: on this Mac `FileChannel.force` is `F_FULLFSYNC`, not plain `fsync`.** Three checks agree:

1. **Source**, JDK 21.0.13.1, [`macosx/.../FileDispatcherImpl.c`](https://github.com/openjdk/jdk21u/blob/jdk-21.0.13.1-ga/src/java.base/macosx/native/libnio/ch/FileDispatcherImpl.c):
   `force0` calls `fcntl(fd, F_FULLFSYNC)`. It ignores the `metaData` argument.
2. **The installed library:** `libnio.dylib` calls `fcntl` with 0x33, which is `F_FULLFSYNC`.
3. **Time** for a 128-byte append, then the sync, medians of 3 rounds of 400:

| Call | Median | p99 |
|---|---|---|
| `fsync` | 0.03 ms | 0.05 ms |
| `F_BARRIERFSYNC` | 0.16 ms | 0.59 ms |
| `F_FULLFSYNC` | 2.94 ms | 3.09 ms |
| **Java `force(false)`** | **2.93 ms** | 3.34 ms |
| Java `force(true)` | 2.93 ms | 3.87 ms |

Apple's `fsync` manual page says that after a plain `fsync` the drive may still hold the data in its cache, and that databases should use `F_FULLFSYNC`,
which asks the drive to flush it. `F_BARRIERFSYNC` only keeps order. It is faster, but it does not say the data is safe, and Java 21 offers no way to call it.

**A trap on network volumes.** If `F_FULLFSYNC` fails and the volume is not local, the JDK calls plain `fsync` and returns that result. That
is a retry after a failed sync, hidden inside the JDK. So network volumes are refused.

**On Linux** `force(false)` is `fdatasync` and `force(true)` is `fsync` ([source](https://github.com/openjdk/jdk21u/blob/jdk-21.0.13.1-ga/src/java.base/unix/native/libnio/ch/UnixFileDispatcherImpl.c)).
Their [manual page](https://man7.org/linux/man-pages/man2/fsync.2.html) says they flush the disk's cache if there is one, and that `fdatasync` also writes a changed file size. A new file's directory entry needs its own sync.

Strata uses `force(false)` for records, and `force(true)` for a new file, a rewritten file and the directory.

**What Strata will promise**

| System | Under `always`, once an OK has been sent |
|---|---|
| macOS, local APFS or HFS+ volume | The drive was asked to flush its cache and said it had. The write survives a power failure **if the drive tells the truth**. |
| Linux, local file system | The same, through `fdatasync`. This rests on the manual page only: nothing has been run on Linux. It is not claimed until the tests run there. |
| A network volume, or a drive that ignores the flush | Nothing. |

Section 6 can test the order of calls and `kill -9`. Neither shows that data survives a power failure, so [guarantees.md](../guarantees.md) will not claim that
before Section 7 simulates one.

**Comparison with Redis.** The installed redis-server 8.12.2 also uses `F_FULLFSYNC` on macOS (its `config.h` at that version, and the installed program), so `always` against `appendfsync always` compares like with like.

## 4. Group commit

### Options

1. **No waiting: a batch is whatever arrived during the previous sync** (chosen). One client waits for one sync. With more clients, batches grow by themselves.
2. **Wait a little for more records.** Helps only if clients arrive just after a sync starts, and makes a lone client slower.
3. **One sync per record.** At 2.93 ms, about 330 writes a second for all clients together.

### How it works

The **log thread** repeats:

1. Take queued records in seq order until the 4 MiB buffer is full. A larger record is a batch of its own.
2. Start a new file if the batch needs one. Encode and write. `write` may take only part of the buffer, so repeat until all of it is written.
3. Under `always`, `force(false)`.
4. Report `committedThrough(last seq of the batch)`.

`submit` adds the record to a queue and wakes the thread. It never waits.

**Under `everysec`, a second thread syncs.** With one thread a slow sync would hold up every reply, which is what `everysec` is meant to avoid. The **sync
thread** starts a sync when the oldest unsynced record is 1 s old, or when U passes B / 2. It notes the last written seq **before** calling
`force`, and only that seq becomes D: a record written during the sync may not be covered by it.

**A third thread watches** and does no I/O. The other two can be stuck in the kernel on a stalled disk, so neither can be trusted to raise the alert (section 6).

This changes ADR-002's thread table, which has one commit thread (question 7).

**Fit with the `CommitStage` contract**

| Contract (ADR-003, section 8) | How the log keeps it |
|---|---|
| 1. Reports strictly increase | Only the log thread reports commits. |
| 2. Never past what was submitted | It reports only what it took from the queue. |
| 3. One failure, F = last report + 1, nothing after it | Reports and the failure go through one short lock and a `failed` flag. A sync failure and a finished write cannot cross: whichever takes the lock second sees the first. |
| 4. `submit` never blocks or calls the listener | It adds to a queue and wakes a thread. |
| 5. Everything is reported if it can be committed | The loop runs until the queue is empty. While section 6's gate is closed, records wait and are not lost. |

`CommitStageContract` runs against the log in both levels, unchanged. "Hold" is a file whose `force` (or `write`, for `everysec`) waits for the test.
**On close,** the stage writes everything, syncs and then returns, so a normal stop loses nothing in either level.

### Measured

The real server on the event loop with a prototype of this stage. `redis-benchmark`, `SET`, 100-byte values, 100,000 keys, medians of 3 rounds. Requests per second, with p99 in ms:

| Clients | No log | Strata `everysec` | Redis `everysec` | Strata `always` | Redis `always` |
|---|---|---|---|---|---|
| 1 | 21,775 / 0.06 | 19,930 / 0.06 | 29,455 / 0.06 | **331** / 3.9 | 331 / 3.9 |
| 50 | 139,431 / 0.53 | 136,166 / 0.61 | 142,857 / 0.32 | **8,268** / 6.7 | 6,723 / 9.1 |
| 500 | 142,613 / 5.2 | 139,665 / 4.8 | 141,483 / 3.7 | **81,566** / 9.9 | 51,706 / 13.0 |

- **`always`:** a sync covered 1, 25 and 244 records: about half the clients. While one half is being synced, the other half's requests arrive. A
  write therefore waits for about two syncs.
- **`everysec`** costs 2 to 9% against no log. A single thread for both jobs gave the same throughput on a healthy disk (19,166, 134,264 and 139,665). The second thread is for a slow disk, not for speed.
- At most 24 MB were unsynced at about 140,000 writes a second.
- These are prototype numbers from short runs. In round 3 some later cases were disturbed. Step 6.5 measures the real thing.

## 5. When a reply may leave

Each timeline starts with C = D = 10.

**(a) `always`**

| # | Thread | What happens | C / D | Reply |
|---|---|---|---|---|
| 1 | executor | A: `SET k v2` → seq 11, submitted | 10 / 10 | held |
| 2 | executor | B: `GET k` reads the overlay, depends on 11 | 10 / 10 | held |
| 3 | log | writes 11; `write` returns. **Nothing is reported** | 10 / 10 | held |
| 4 | log | `force` starts | 10 / 10 | held |
| 5 | executor | E: `SET j x` → seq 12. It waits for the next batch | 10 / 10 | held |
| 6 | log | `force` returns; reports 11 | 10 / 11 | held |
| 7 | executor | applies 11 | 11 / 11 | A: `+OK`; B: `v2` |
| 8 | log | writes 12, syncs, reports | 12 / 12 | E: `+OK` |

A `kill -9` after step 3 may leave 11 in the log although A got no answer. A power failure there may lose it. Both are allowed: nobody was told.

**(b) `everysec`, healthy disk**

| Time | Thread | What happens | C / D | Reply |
|---|---|---|---|---|
| 0 ms | log | writes 11; reports 11 | 11 / 10 | A: `+OK` |
| 500 ms | log | writes 12; reports 12 | 12 / 10 | E: `+OK` |
| 1,000 ms | sync | 11 is 1 s old: notes 12, calls `force` | 12 / 10 | |
| 1,001 ms | log | writes 13 **during the sync**; reports 13 | 13 / 10 | `+OK` |
| 1,003 ms | sync | `force` returns: D = 12, not 13 | 13 / 12 | |

`kill -9` at any point loses nothing that was acknowledged. A power failure at 999 ms can lose 11 and 12, although both clients have their `+OK`.

**(c) `everysec`, the sync fails.** C = 13, D = 10; 14 is executed but not yet written.

| # | What happens | Clients |
|---|---|---|
| 1 | `force` fails. The stage reports "failed from 14" | 14 gets `-UNCERTAIN` |
| 2 | The node is read-only | 11 to 13 stay readable; new writes get `-READONLY` |
| 3 | Restart | 11 to 13 may be gone, although acknowledged (ADR-003, section 5) |

**Settled while building (step 6.3)**

- **Batch size.** A batch ends at 4 MiB. A larger record is a batch of its own.
- **Any error ends the log**, also one that is a bug and not the disk's: the batch in hand fails, and the thread reports it before it ends.
- **After a failure** the stage drops what is submitted until the executor has heard of it. Those writes are behind F, so they fail with it.
- **Closing** writes and syncs everything submitted, with a time limit (section 6). Then the directory is given up.
- **`INFO`** shows `persistence:wal`, or `none` with `--durability none`. The other new fields came in step 6.4; without a log only `durability:none` is shown.

**In one line each**

- `always`: the reply leaves after the sync that covers its record.
- `everysec`: the reply leaves after the `write` of its record, if the gate of section 6 is open.

## 6. Limits under `everysec` (B3)

### The hard limit: B

**U never exceeds B = 32 MiB.** A power failure can lose at most B bytes of acknowledged log records. The amount is counted in log bytes, including each record's overhead.

*Where it is enforced*

1. **A gate in the log thread, before the write** (chosen). A record is written, and so acknowledged, only if U plus its size is at most B. Otherwise the thread
   waits for a sync. The check is where the acknowledgement is decided, so no other path can pass it.
2. A second credit taken by the connection layer. It would have to be taken before the size of the record is known, and it adds a second global queue to ADR-002's order of waiting.
3. Keep the pending-write credit until the sync. One number would then bound two things, memory and loss, which need different sizes.

*How it fits ADR-002's credit.* The two limits follow each other. A write holds pending-write credit until it commits, and counts in U from then until it is synced. When the gate closes, writes stop
committing, their credit is not returned, and at 256 MiB the readers stop. That is the path a stalled disk already takes. Nothing new waits, so no new deadlock is possible: the log thread waits for the sync thread, which waits only for the disk.

*A record larger than B.* It waits until U is 0, is written, and is acknowledged only **after its sync**. So B holds for every record, and B may be smaller than the largest value.

*Why 32 MiB.* At the highest rate measured, one second is 24 MB. A sync starts at B / 2, so a healthy disk never reaches the gate. A larger B would only lose more.

### The target: age

Time cannot be a hard limit. Writes already acknowledged keep ageing while the disk stands still, and nothing can take the replies back.

- **Measured** from the moment a batch is reported until D passes it, on the monotonic clock. The age is that of the oldest unsynced batch.
- **T_warn = 2 s.** Normal is about 1 s plus one sync. The watching thread checks every 100 ms.
- **The alert** is a warning in the server log with the age, U and the durable seq; again every 10 s while it lasts; and one line when it ends, with the longest age. `INFO` shows the same at any time. Under `always` the same alert covers a sync that has been running for 2 s.
- **T_stop = 10 s.** The gate closes until a sync completes.

`INFO` gains `durability`, `durable_seq`, `unsynced_bytes`, `max_unsynced_bytes`, `oldest_unsynced_ms`, `max_oldest_unsynced_ms`, `log_stalled`, `log_bytes` and `log_segments`. Step 8.6 adds the fields of tables and memtables (ADR-011, section 1).

### What clients see while the gate is closed

1. **Writes wait** (chosen). They execute and get no reply until the disk recovers. Reads of keys without a pending write carry on, and so does `PING`. A full B, `always` on a stalled disk and a full credit all behave this way.
2. An error at once. Kinder to a client without a timeout, but it needs a new report from the stage to the executor and a new error code. It would also turn a stall that ends after 11 s into failures.

A disk that never answers is not reported as failed, because nobody can know that it has. (Question 3.)

**A stalled disk, busy server**

| Time | What happens | New writes |
|---|---|---|
| 0 s | Acknowledged write 11 is the oldest unsynced | `+OK` |
| 1 s | `force` starts and does not return | `+OK` |
| 2 s | Warning: oldest unsynced write is 2 s old | `+OK` |
| 1 to 10 s | If U reaches B, the gate closes now | wait |
| 10 s | T_stop: the gate closes in any case | wait |
| 14 s | `force` returns. The gate opens; "longest age 14 s" is logged | the waiting writes get `+OK` |

On a real stalled disk `write` can block too: in the prototype a 4 KiB write during a sync took 3 ms at p99 instead of 0.016. Replies then stop earlier than T_stop, which is safe.

### The threads under `everysec`: who may do what (step 6.4)

| Thread | Does | Never does |
|---|---|---|
| log | takes records, waits at the gate, writes, starts new files, reports commits | |
| sync | syncs what is written, moves D | writes, reports a commit |
| watching | reads ages, warns | any I/O |

**The writer, shared by the log and the sync thread**

- **One sync at a time.** A lock is held during every `force` and during the whole change to a new file. A `write` does not take it, so a slow sync never stops a write to the same file.
- **D is what was written before the sync began.** Inside the lock, the sync first notes the last completely written record, then calls `force`, then publishes the note as D.
  The note is one object with the seq and the byte count, so the two always belong together.
- **A new file waits for a running sync.** Otherwise the log thread would close a file under the other thread's `force`. After waiting it syncs the old file itself, as before, so section 2's rule holds:
  only the last file can have unsynced records.
- **A failed sync ends all syncs.** Whoever waited for the lock looks for a failure after getting it, and then does not sync. So no `force` ever follows a failed one, on either thread.
- **A failed write ends all writes**, but one ordinary sync of what was written before may follow (section 7).

**The stage.** One short lock guards C, D, the age of each reported batch, and the `failed` flag. It is never held during I/O.

| Event | Under the lock |
|---|---|
| The log thread finished a write | If `failed`: report nothing, those records are at or after F. Otherwise report, and note the batch's seq and time unless D already covers it. |
| A sync finished | Drop the batches D covers, note the longest age, open the gate if it may open. |
| A sync failed | If `failed` already: only a warning. Otherwise set it and report "failed from C + 1". |
| A write failed | If `failed` already: nothing. Otherwise set it and report "failed from" the batch's first seq, which is C + 1. Then the sync thread syncs what is left, once. |

**The gate** is asked before each record is written, and again before a batch is reported:

1. Before the write: written and unsynced bytes plus the record are at most B. If a batch already has records, it ends there and is reported first.
2. Before the write, and again before the report: the oldest unsynced batch is younger than T_stop. The second question is for a `write` that itself hangs on the stalled disk: it may return after T_stop, and
   its records must then not be acknowledged until the disk has caught up. If the sync fails meanwhile, they fail with it.

A thread waiting at the gate asks for a sync at once; it does not wait for the 1 s to pass. A gate closed by age opens when **no** unsynced batch is T_stop old. After a long stall that can
take a second sync, because the first one covers only what was written before it began.

**Closing.** The sync thread syncs without waiting for the 1 s until the log thread is done and nothing is unsynced. One time limit covers all of it.

**Closing on a stalled disk (step 6.5).** The limit is **8 s**, not the 10 s of step 6.3: the whole shutdown has 10 s (ADR-002, section 6), and what the log reports at its limit must still reach the clients.

| | At the limit |
|---|---|
| Writes not acknowledged | Under the lock: if the log thread is not done, `failed` is set and "failed from C + 1" is reported. Their clients get `-UNCERTAIN`, then the connection closes. |
| Acknowledged writes (`everysec`) | They were written, so the end of the process does not lose them. A power failure can lose those in (D, C], at most B bytes. The server's log names their seqs. |
| A disk call that returns later | It finds `failed` and reports nothing. The record it wrote may be there after the restart, as after any failure. |
| Files and lock | Left open: another thread is using them. The end of the process frees them. |

- **Invariant:** `close` returns only when every submitted write is reported as committed or failed.
- **Order:** the failure is reported before `close` returns, and the executor applies all reports before it checks that nothing is left.
- **If the disk recovers before the limit,** everything is written, synced and answered, as in any other stop.
- **Not in our hands:** a process whose thread is stuck in the kernel may stay until the disk answers. The next server is then refused by the lock, which is right: the old one could still write.

**The alert** also covers the log thread: if its disk calls for one batch have taken T_warn, at either level, the disk is stalled although nothing acknowledged may be waiting. `log_stalled` is 1 while the alert is on.
After a failure there are no more alerts: `read_only` says it.

**Settled while building (step 6.4)**

- **Accepted by the owner (step 6.5):** T_stop is checked twice, before the write and before the report; after a long stall a second sync may be needed to open the gate; the alert also covers
  a hanging write or change of file, at both levels; and the line after a failure, below.
- **A change of file syncs the old file once more,** also under `always`, where it is already synced: one extra sync for each 64 MiB of log. Leaving it out is a candidate for Section 15 (owner, step 6.5).
- **After a failure under `everysec`** a second line in the server log says whether everything acknowledged is synced, or from which seq to which it may be lost in a power failure.
- **Under `always`** the byte counts and ages in `INFO` are 0, because they are about acknowledged writes. `log_stalled` works at both levels.
- **`max_unsynced_bytes`** is the highest value seen since the start, not the limit.
- **On a real stalled disk** (a private disk image whose file system was frozen for 14 s) `write` stopped at once, so nothing was acknowledged and U did not grow. The oldest unsynced write reached an age of 14.07 s, the alert came after
  2.0 s, and reads were answered all the time ([results log](../../results/results-log.md), 2026-12-23). That U stops at B is shown by the test disk only, which stops syncs and lets writes go on.
- **The threads wait by a clock that tests move by hand**, so no test waits for real seconds. The disk is held by a test disk that can stop writes, syncs or both.

## 7. Failure

**Rule: the first failed `write`, `force`, file creation or directory sync is final.** A call that failed is never repeated, and no write is accepted until a restart.

**Why a failed sync is never tried again.** On Linux, dirty pages are marked clean even when writing them back fails, so a second `fsync` has nothing left to write. The
[kernel documentation](https://docs.kernel.org/filesystems/vfs.html) says that after an error has been reported, further requests on the same descriptor "should return 0" unless a new error occurs. The second call would
therefore report success for data that is not on the disk. PostgreSQL [found this in 2018](https://wiki.postgresql.org/wiki/Fsync_Errors) and now stops instead. Nothing Apple documents promises better for macOS.

**What happens at F**

| Failure | F | Acknowledged writes |
|---|---|---|
| `always`: `write` or `force` | first seq of the batch | all before F are synced |
| `everysec`: `write` | first seq of the batch | those in (D, C] get one ordinary sync, which has not failed before; if it succeeds they are safe |
| `everysec`: `force` | C + 1 | those in (D, C] may be lost |

Then ADR-003, section 6: every write at or after F and every reply that depends on it gets `-UNCERTAIN`, the overlay is dropped, and the node is read-only until restart.

If a `write` fails in the middle of a batch, all of the batch fails, also records that were written completely. That is allowed for UNCERTAIN writes, and one rule is enough.

**What is on disk afterwards, and what recovery does with it**

| In the last file, from F on | Recovery |
|---|---|
| nothing, or part of a record | cuts it |
| whole, valid records | keeps them: these writes were UNCERTAIN and take effect at the restart (ADR-003, section 7) |
| records that can be read from memory but never reached the disk | keeps them, **and writes them again** (section 8, step 5) |

The third row is the dangerous one. If only the process restarts, the system may still serve the lost pages from memory. A server that trusted them would add new, properly synced records behind a hole, and the
next power failure would make the log unreadable from the hole on.

**Implementation note.** An interrupt closes a Java `FileChannel`. The log's threads are never interrupted; they stop by a flag.

## 8. Recovery

The server recovers before it opens its port.

**With tables (step 8.4)** the steps below are those of [ADR-011](011-flush-manifest-checkpoint.md), section 7: the start reads the manifest and its tables first, then only the log files from the chain on, and applies only the records above the checkpoint K. What stays as written here: the lock, the checks of each file and record, torn end or damage, and the rewrite of the last file. One rule is new: a bad record at or below K is always damage.

1. **Lock** the directory.
2. **Check the files.** Names and headers agree; one log id and secret; versions known; the first file starts at seq 1 (from Section 8: at most K + 1); each file starts where the one before it ends. A last file with only a partial header is not read.
3. **Read** the files in order. For each record check the length, the checksum, the tag, the seq (previous + 1) and the time (not less than the previous).
4. **Apply** each record with the store's `apply`, as a commit does. A record at or below the last seq already in the store is skipped, so nothing is applied twice.
5. **Rewrite the last file.** Until here nothing has been changed on the disk. Now remove what interrupted starts left (`wal-*.log.tmp`, a last file with only a partial header), then copy its valid records to `<name>.tmp`, which gets a new file value and therefore new tags, sync, rename over the original, sync the directory. New records go into this copy.
6. **Return `StartState`**: the store, the last seq, and the highest record time, which becomes the clock floor. With no record in the last file, its header's time floor is used.

**Why step 5 always runs.** It cuts a torn end and makes section 7's third case safe, with one path that every start exercises. A crash during it leaves the original in place. The cost is one copy of at most 64 MiB plus one record. Alternatives: cut the file in place (does not repair lost pages); do it only after a failure (the failure would have to be recorded on a disk that has just failed).

### A torn end, or damage?

A bad record can be the end of an interrupted write, which is normal, or damage to a write that was promised. The first is cut. The second must stop the server.

"Is anything after it?" is not enough. A power failure can lose one page of an unsynced batch and keep the next, so valid records after a bad one do not prove damage. That is what each record's **synced** field is for:

| Bad record at seq X | Meaning | Action |
|---|---|---|
| In a file that is not the last | That file was synced before the next was created | **Stop** |
| In the last file, and a valid record after it says synced ≥ X | X had been synced, then changed | **Stop** |
| In the last file, and no later record says so | An interrupted write | **Cut** from X on, and log what was cut |

### Finding a later record

Later records are found by looking at every offset after the bad record, because a damaged length says nothing about where the next record starts. That runs only
after a bad record. **The search also looks inside values, and clients choose those bytes.** Without protection, a client could store a value shaped like a record
with synced ≥ X. If a power failure then cut the log after those bytes, the bad record would look like damage, and the server would refuse to start after an ordinary
interrupted write. So what is found at an offset counts as a later record only if all of this holds:

| Rule | Why no real record is lost by it |
|---|---|
| The length is from 34 bytes (one `Delete` of an empty key) to the limit, and the record ends inside the file | Every whole record meets it |
| type = 1, count ≥ 1 | The same |
| seq > X, and seq − X ≤ (distance from the bad record) / 50 | Seqs have no gaps, and the smallest record takes 50 bytes |
| X ≤ synced < seq | Below X it proves nothing. D is always below the seq of the record being encoded |
| time ≥ the last good record's time (the file's time floor if there is none) | Times never decrease |
| The tag is right, computed with the file value of this file | It is computed in the same way when writing |

A candidate that fails any rule is passed over, and the search goes on. It never stops the start: only a record read in sequence can do that (below).

**Not required: that the later record's effects are undamaged.** Its tag covers the synced field, so a right tag proves what that field says, whatever happened to the
bytes behind it. The checksum of the effects is therefore not computed. This finds more real damage than asking for a whole record would.

**Not required: that the next record follows it in sequence.** It would make some real damage look like an interrupted write: when the later record is the last one, or the
one after it is torn, nothing follows, and synced records would be cut without a word. With one client under `always` that is the usual case. It would also not
stop a forger, whose second record is right whenever the first one is.

**The chance of a false match**, computed, not measured, for the largest possible search: one request of 136 MiB, cut just before its end. "Plain checksum" means a plausible
length, a right checksum without anything secret, and synced ≥ X. "Log id" is the format as first built in step 6.2. "Tag" is the format above.

| What the bytes are | Plain checksum | Log id in the checksum | Tag |
|---|---|---|---|
| Random data | 1 in 3,600 for each such crash (1 in 16,000 for 64 MiB) | below 1 in 10^30 | below 1 in 10^40 |
| One forged record | certain | 1 in 4.3 billion (2^32) | 1 in 1.8 × 10^19 (2^64) |
| 136 MiB full of forged records (2.9 million; 3.4 million before the tag), each a guess | certain | 1 in 1,260 | 1 in 6 × 10^12 |
| One genuine record of another file of this log, in a freed block (step 7.2) | certain | certain | 1 in 1.8 × 10^19 with the file value in the tag; **certain** without it |
| 136 MiB full of such records (2.9 million) | certain | certain | 1 in 6 × 10^12 with the file value; **certain** without it |
| Upper bound for any trick with overlapping records: one guess for every byte | certain | 1 in 30 | 1 in 1.3 × 10^11 |

- **What this rests on.** Nobody who does not know the secret can compute a tag better than by guessing its 64 bits. That is what SipHash is designed for and what its analysis supports;
  it is not proven. A guess can only be tried by a crash that interrupts the write of that very value, and a forger never learns whether it was close.
- **The other rows did not change with the file value:** it is input to the tag, which has 64 bits as before.
- **What a hit costs.** The server refuses to start; no data is lost. For an old record that is read *in sequence* it would be worse: a write that was cut could come back.

**Stop** means: exit with the file, the offset, the expected seq and the reason, and change nothing. There is no option to skip a record. A repair tool is not planned (question 5).

**Known limit.** If the very last synced batch is damaged and nothing was written after it, this cannot be told apart from an interrupted write. The records are cut, and the log line says how many bytes and from which seq.

**The cost of the search.** One value must not decide how long a start takes. Reading every possible record whole would let it: 136 MiB of forged records, each
claiming to reach to the end of the file, would mean reading about 200 TB. The tag needs only the record's first 33 and last 12 bytes, so each possible record costs one read
of 12 bytes, however long it says it is. Measured: 2.3 s for that value ([results log](../../results/results-log.md), 2026-12-23).

**The cost of the tag** (results log, 2026-12-23). 8 bytes, and about 45 ns for each record measured alone, when it is written and again when it is read. On the server at
`always`: nothing measurable with 50 clients that send one `SET` at a time; with pipelined `SET`s (`-P 16`) 4.1% (event loop) and 4.4% (threads) fewer per second, and
3.1% to 5.8% in three later sessions on the event loop. That is above the 3% aimed at and below the 10% that ADR-001, section 6, counts as a real difference. The owner accepted it: the tag stays.

- **The file value** (step 7.2) makes the tag's input 45 bytes instead of 37, so one word more is hashed. Measured on the server at
  `always`, pipelined `SET`s: +0.3% (event loop) and -1.4% (threads) per second, within the spread of the rounds and below the limit of 2% set before the run ([results log](../../results/results-log.md), 2026-12-24).
- **Where it comes from.** The log thread is only 13% busy, but it works *between* two syncs, so all its work delays the whole batch. After each sleep of about 3 ms the
  processor runs the hash 2.5 to 3.5 times slower than in a tight loop: 80 to 116 ns, not 33. A cycle of write and sync took 3.65 ms with the hash and
  3.53 ms without. About half of the difference is encoding. The other half is a longer sync, which is not explained.
- **Ruled out:** a second checksum pass (there is one; the tag takes its result), objects made for each record (none come from the tag; removing all others did not help), the
  bytes written (random tag bytes without the hash cost nothing), and the directory of the log.
- **A candidate for Section 15:** the same hash written out without loops was faster in 8 of 8 rounds, but still cost 3.1%. The present code stays (owner, step 6.4); Section 15's profiled
  optimizations start from these measurements.
- **Not tried:** computing the tag on another thread. It covers the checksum and the synced field, so the record would have to be encoded there too, which changes section 4's threads.

**Settled while building (step 6.2)**

- **"Change nothing" is literal.** Leftover files are removed in step 5, not in step 1, so a refused start leaves the directory as it was, apart from `LOCK`.
- **A file followed only by a file with a partial header is not the last file.** It was synced before that one was created, so a bad record in it is damage.
- **A record read in sequence with a right checksum and tag but an impossible seq, time, synced or count stops the start**, also in the last file. No interrupted write looks like that: a record of an earlier
  file in a freed block could, and has a wrong tag since step 7.2.
  It holds only there: what the search finds behind a bad record is either a later record by every rule, or nothing.
- **A wrong tag with a right checksum is a bad record like any other** (step 6.3). An interrupted write can lose the last bytes alone.
- **A partial header** means: the last file, at most 72 bytes, no valid header **for its place**. A larger file with a bad header is damaged.
  "For its place" (step 7.2): a power failure while the file is created can leave a freed block of a deleted log file in it, and such a block *begins* with a whole header. So the first seq, the time floor and the
  log's identity are compared, and if one differs the file is removed like any other unfinished one. It has never held a record.
- **The copy is checked.** Step 5 reads the file a second time; if the bytes differ from those that were checked, the start fails and the original stays.
- **Room:** the start needs as much free space as the good bytes of the last file, leftover copies counted as free.
- **A record that is intact and cannot be applied stops the start** (step 6.3): an unknown kind of effect, bytes left over, or an effect
  on an entry that is not there. Skipping it would lose a write.
- **A log that ends before the store does is refused** (step 6.3). It cannot happen before Section 8 has tables.

### Replay

- **By (key, seq).** Each record is applied once, in seq order, and its effects are results. Section 8 will replay records over tables that already contain some of them; each entry keeps its seq and the highest wins (ADR-010, L-6).
- **Generations** need nothing extra: a generation is the seq of the record that created the value (ADR-010).
- **Expiry.** A `Put` that has already expired is applied, not skipped, because a later `Expire` or `ListWrite` may need it. Nothing is removed during replay. Afterwards the executor's normal rule applies.
- **Seqs are used again.** A seq whose record was cut is given to the next write. Section 7's history checker must treat each start as a new part of the history.
  **Section 16 (replication) must decide what a follower does with records that the leader later cut.** A follower may have received seq 11 before the leader
  crashed; after its restart the leader gives 11 to a different write. The seq alone does not show the difference, and a follower that skips "11, already applied" would
  differ from the leader for good.

### Time

Estimated before measuring: 5 s for 1 GB of `SET`s with 100-byte values. Measured on a prototype, medians of 3, file already in memory:

| 1 GB of log | Records | Read and checksum | Read, checksum and apply | Heap after |
|---|---|---|---|---|
| 100-byte values, all keys different | 6,340,447 | 0.24 s | **1.9 s** | 1.4 GB |
| 1 KiB values, all keys different | 985,081 | 0.30 s | **0.73 s** | 1.1 GB |

Applying the records is most of it, so the time follows the number of records. A cold file adds the disk's read time, which was not measured. Step 6.5 measures the real recovery.

## 9. What stays in memory until Section 8

**Changed by ADR-011, section 8:** after Section 8 all data still has to fit the heap. The tables make the log short and the replay bounded; reading from them, and so less memory, comes in Section 9. The table's row "Data" is therefore not true for Section 8.

There is no flush yet. All data is in memory **and** in the log, the log is the only copy on disk, and nothing in it is ever deleted. Overwriting one key a million times leaves a million records.

| | Section 6 | Section 8 |
|---|---|---|
| Data | must fit the heap (default: a quarter of the machine's memory). If it does not, the process ends (ADR-002) and ends again at each start | flushed tables; memory is bounded in Section 12 |
| Log size | grows until **8 GiB** (`--max-disk-bytes`, called `--max-log-bytes` until step 8.6) | files are deleted once their data is in tables |
| Start time | grows with everything ever written | only records after the checkpoint |

**Since step 8.6** the limit counts log files and tables together (ADR-011, section 9).

**At the limit** the log behaves as if the disk were full: read-only, and still so after a restart. The message names the setting. Without a limit, a benchmark left running would fill the disk of the machine it runs on. A
warning is logged at half the limit. (Question 6.)

The manifest stores the time of the record at the checkpoint and a clock floor (ADR-011, section 7), because after a flush no log file may be left to give them.

## 10. The crash harness, version 1

**One cycle:** start the server on a directory, run a mixed load from several connections, `kill -9` it at a random moment, start it again, read every key back, and check. The next cycle goes on in the same directory.

- **Load:** 8 connections over few keys: `SET` with and without expiry, `MSET`, `DEL`, counters, `EXPIRE`, `PERSIST`, pushes, pops, `HSET`, `HDEL`, and reads. Every value is a unique id.
- **The kill** comes after a random number of replies, not after a random time, so a slow machine does not change what is tested. Since step 6.4 a random wait of up to 20 ms follows: a reply
  leaves at a fixed point of the log's work, and without the wait nearly every kill hit the point just after it and none hit the creation of a file.
- **What is checked**
  1. Every write a client got OK for is present: P is at least the highest OK seq, where P is `last_assigned_seq` after the restart.
  2. The state equals the model after exactly the writes up to P. It is a seq prefix, and no `MSET` is half there.
  3. Every read before the crash matches the state at its position, as `HistoryChecker` does today.
  4. Record times do not go back over the restart.
- **How it knows the seqs.** The server under test is the production wiring started from test code, with the existing `ReplyObserver` writing each reply's seq, position and time to a file before the reply leaves. What was written to a file survives `kill -9`. The model applies the clients' *commands*, not the log's effects, so a mistake in encoding cannot hide itself.
- One extra cycle per level uses the real start script and checks point 1 only, by value.
- **Small files (step 6.4).** The harness runs the server with files of 500 bytes, so that kills also land while a new file is being created. The setting exists in the code only: no option of the production command line sets it, and a test checks that.

**Settled while building (step 6.3)**

- **Writes without a reply.** A record can be in the log although its reply was never released, so nobody knows its seq. The harness gives such seqs to the
  commands without a reply in every way that keeps each client's order. At least one way must explain every reply and everything read after the restart.
  To keep the ways few, two clients send up to 4 commands at once and the others one.
- **The log is used for two things only.** The time of each record, which an expiry needs; for every write with a reply it must equal the time the server reported. And since step 8.9, to check
  the commands: each record must be exactly the one that the command given its seq makes. Several commands without a reply can explain what is read; then the record chooses. It only chooses among commands that clients sent, in their
  order. A record that none of them makes is a failure. What a record must be is worked out from the client's command, not by the server's code.
- **All cycles are one history.** Each part is checked from the state the server started with, and at the end the whole history is checked once more from seq 1.
- **Many cycles (step 6.5).** `scripts/crash.sh` gives a directory 50 cycles and then starts an empty one, because the log is never shortened and every start reads all of it. Each directory is one history. Several
  harnesses run side by side; the kill comes after a number of replies, so a busy machine does not change what is tested.
- **The checks are checked:** `CrashHistoryTest` has wrong histories made by hand, one for each kind of loss.

**What it cannot find.** After `kill -9` the system still has every written byte. A missing sync, a missing directory sync or a reply before its sync passes this test. Those need the recording file of section 11 now, and Section 7's simulated power loss later.

| Run | Cycles | Time |
|---|---|---|
| `scripts/ci.sh`, every push, as an ordinary test | 10 per level, both connection layers taking turns | budget: 60 s |
| `scripts/crash.sh`, on the maintainer's machine | 1,000 per level | [results log](../../results/results-log.md) |

There is no hosted CI, so "nightly" means that script, started by hand or by a local timer (question 8). It prints its seed; a failing directory and its histories are kept.

## 11. Tests and planted bugs

**The seam.** `storage` reaches the disk through two small interfaces, one for the directory (create, rename, list, sync, lock) and one for a file (write at a position, force, size, close). The test module `faults` implements them (since step 7.2; before that, `storage`'s test fixtures): a **recording** disk that keeps the order of all calls; a **failing** one that returns an error, a short write or a stall at a chosen call; one that **holds** calls; and the **power-loss** disk of [ADR-005](005-power-loss-history-checker.md), section 2, where a failed sync leaves the data readable but not on disk. It replaced the forgetful disk of step 6.2.

| Bug | What the patch does | Must be caught by |
|---|---|---|
| W1 | `always` reports a batch before its sync | `LogStageTest.underAlwaysNothingIsReportedBeforeItsSync` |
| W2 | A failed sync is tried again, and the second result is believed | `LogFailureTest.aFailedSyncIsNeverRetried` |
| W3 | An `MSET` is written as one record per key | `RecoveryTest.aLogCutAnywhereInsideAnMsetLeavesNoneOfIt` (cut at every byte) |
| W4 | A torn last record stops the start | `RecoveryTest.aTornEndIsCutAndReported` |
| W5 | A damaged record in an earlier file is skipped | `RecoveryTest.damageInAnEarlierFileStopsTheStart` |
| W6 | The synced field is ignored: all damage in the last file is cut | `RecoveryTest.damageBelowTheSyncedPointStopsTheStart` |
| W7 | Replay applies records the store already has | `RecoveryTest.replayOverAStoreThatHasTheRecordsChangesNothing` |
| W8 | The clock floor is not restored | `RecoveryExpiryTest.recordTimesNeverDecreaseAcrossRestart` |
| W9 | Replay skips a `Put` whose expiry has passed | `RecoveryExpiryTest.replayAppliesAnExpiredPut` |
| W10 | A new file is used without syncing the directory | `SegmentTest.noRecordIsWrittenBeforeTheDirectoryIsSynced` |
| W11 | A new file is started before the old one is synced | `SegmentTest.onlyTheLastFileCanHoldUnsyncedRecords` |
| W12 | The gate does not check B | `EverysecLimitTest.unsyncedBytesNeverExceedTheLimitOnAStalledDisk` |
| W13 | The gate does not check T_stop | `EverysecLimitTest.newWritesStopAtTStop` |
| W14 | D is read after the sync instead of before | `EverysecLimitTest.aRecordWrittenDuringASyncIsNotCountedAsSynced` |
| W15 | Under `everysec` a failed sync is only logged | `LogFailureTest.aFailedSyncUnderEverysecStopsTheNode` |
| W16 | The last file is cut in place, not rewritten | `RecoveryTest.recordsThatNeverReachedTheDiskAreWrittenAgain` |
| W17 | The checksum leaves out the length | `RecordFormatTest.everyChangedByteIsDetected` |
| W18 | A short `write` is taken as complete | `LogStageTest.aShortWriteIsCompleted` |
| W19 | `everysec` reports before the write, with a delay between them | `CrashHarnessTest.everyAcknowledgedWriteSurvivesAKill` |
| W28 | A new expiry less than 100 ms away is logged as a delete, which no client sent | `CrashHarnessTest.everyAcknowledgedWriteSurvivesAKill` |
| W29 | A value that expires within 100 ms is logged as another value | `CrashHarnessTest.everyAcknowledgedWriteSurvivesAKill` |
| W20 | A second server may open the same directory | `LogDirectoryTest.aSecondServerIsRefused` |
| W21 | The tag is not checked | `RecoveryTest.aForgedRecordInsideAValueIsCutNotDamage` |
| W22 | A new file does not wait for the other thread's sync of the old one (added in step 6.4) | `LogWriterThreadsTest.aNewFileWaitsForARunningSync` |
| W23 | Closing on a stalled disk gives up without failing the writes that are left (added in step 6.5) | `StalledShutdownTest.waitingClientsAreToldAndTheNextStartIsRight` |
| W24 | The file value is not in the tag (added in step 7.2) | `PowerLossScenariosTest.oldRecordsInFreedBlocksAreNeverTakenForNewOnes` |
| W25 | The copy a start makes of the last file keeps the original's file value (added in step 7.2) | `RecoveryTest.anOldRecordInAFreedBlockIsJunk` |
| W26 | An empty last file with the header of a deleted log file is not taken for an unfinished one (added in step 7.2) | `RecoveryTest.theHeaderOfADeletedFileInANewOneIsAnInterruptedCreation` |
| W27 | Garbage in the place of the format version of an unfinished file stops the start (added in step 7.2) | `RecoveryTest.aTornHeaderOfAnUnfinishedFileIsRemoved` |

W19 checks the harness itself. More tests, by layer:

- **Format:** encoding then decoding gives the same record for every effect (property); the largest `MSET`, push and `DEL` stay under the limit; a stored version 1 file is read by every later build.
- **Contract:** `CommitStageContract` for the log at both levels.
- **Failure:** B2's checks over the real server with an injected failure at F, for `write` and `force`, at both levels: errors from F on, no client sees the value, read-only afterwards.
- **Crash points:** the process "stops" after each call of file creation, rewriting and first start; recovery is right after each.
- **Named by earlier ADRs:** `RecoveryExpiryTest.persistAfterExpiryTimeSurvivesReplay` with a string, a list and a hash; every effect replayed over a store that already has it.
- **Age:** the longest age on a stalled disk is measured and reported (B3); the alert at T_warn. Tests inject the clock and do not wait for real seconds.

## 12. Benchmarks for the section

`scripts/bench-log.sh`, in step 6.5:

- **Servers:** both connection layers of Strata with `none`, `everysec` and `always`; `redis-server` with `appendonly yes` and `appendfsync everysec` and `always`, no snapshots, no rewriting of its file. Same volume, a
  fresh directory each time.
- **Load:** `SET` with 100-byte values over 100,000 keys, 1, 50 and 500 clients, 5 rounds, every second one in reverse order. Throughput, p50, p99, most unsynced bytes. Records per sync are not measured: the server does not
  count its syncs.
- **Recovery** (`--recovery`): the start with 1 GiB of log, with 100-byte and 1 KiB values, with the log in the file cache and after dropping it from there.
- **Also:** the longest age on a stalled disk (measured in step 6.4); `bench-servers.sh --quick` before and after, for the cost on the default benchmark.
- **Refuses to run** when the load is 2 or more, swap above 512 MB, or another process uses more than 20% of a core. Flags a server's run if that happens during it, and leaves it out of the medians. Raw output stays in `build/`.

## 13. Build split

| Step | What | Tests |
|---|---|---|
| **6.2** The log's files | In `storage`: the seam and its three test disks, record and segment format, creating files, reading, torn or damaged, rewriting, the lock | `RecordFormatTest`, `SegmentTest`, `LogDirectoryTest`, the parts of `RecoveryTest` that need no engine. Planted W4 to W6, W10, W11, W16, W17, W20, W21 |
| **6.3** `always`, recovery, first crash runs | In `engine`: the effect encoding, the log thread, failure, `StartState`. In `server`: `--dir`, `--durability`, `--max-disk-bytes` (then `--max-log-bytes`), recovery before listening. The crash harness for `always`, in `ci.sh` | `CommitStageContract`, `LogStageTest`, `LogFailureTest`, `RecoveryTest`, `RecoveryExpiryTest`, B2's checks end to end, `CrashHarnessTest`. Planted W1 to W3, W7 to W9, W18 |
| **6.4** `everysec` | The sync and watching threads, the gate, T_warn and T_stop, the `INFO` fields, the harness for `everysec` | `EverysecLimitTest`, the contract and failure tests at this level. Planted W12 to W15, W19 |
| **6.5** Closing | 1,000 crash cycles, `bench-log.sh`, guarantees.md, README, compatibility.md, the manual test; full `planted.sh`, `compat.sh`, `clients.sh --upstream` | |

`compat.sh` and `clients.sh` run at the default level in a temporary directory, so they test the server people will run.

## 14. What guarantees.md will claim after Section 6

Added in step 6.5, each entry with a link to its test ([guarantees.md](../guarantees.md)):

1. **Process crash (`kill -9`).** Under `always` and `everysec`, every write a client got a success for is there after a restart. The state is that after all writes up to some point in their order. An `MSET` is there completely or not at all. *Conditions:* the log directory is intact, and under `everysec` no sync failure was reported before the crash.
2. **A failed write or sync of the log.** The two paragraphs ADR-003, section 5, has ready for `always` and `everysec`.
3. **Stalled disk under `everysec`.** At most B = 32 MiB of acknowledged log records are unsynced at any time. There is **no** limit in time: a warning at 2 s, no new acknowledgements from 10 s.
4. **Torn or damaged log.** An interrupted last write is cut and reported. Damage to records known to be synced stops the start; nothing is skipped. *Limit:* damage to the very last batch looks like an interrupted write.

And under **not claimed**: power failure or a crash of the operating system (Section 7); anything on Linux; network volumes; drives that ignore a flush; a memory limit.

## 15. Manual test at the end of the section

Two terminal windows, **A** (the server) and **B** (the client), both in the repository folder. Do the steps in order. No step depends on how fast you type. Port 6380 must be free. Window A
also prints a line for each connection that closes; ignore these. Step 6.5 checked every expected output by typing the steps into two real `zsh` windows from a script.

**Prepare**

1. Window **A**:

   ```
   ./gradlew -q :server:installDist
   ```

   Expected: nothing, then the prompt.

2. Window **A**:

   ```
   rm -rf /tmp/strata-manual /tmp/strata-damaged
   ```

   Expected: nothing.

3. Window **A**:

   ```
   server/build/install/server/bin/server --dir /tmp/strata-manual --durability always
   ```

   Expected: a line ending in `log in /private/tmp/strata-manual: new and empty`, then a line with `Strata listening on /127.0.0.1:6380`. The prompt does not return.


**Kill it during writes**

4. Window **B**:

   ```
   ( while [ "$(redis-cli -p 6380 DBSIZE)" -lt 200 ]; do sleep 0.1; done; kill -9 $(cat /tmp/strata-manual/LOCK) ) &
   ```

   Expected: a job number, such as `[1] 12345`. It waits, and kills the server once 200 keys are in.

5. Window **B**:

   ```
   i=0; while [ "$(redis-cli -p 6380 SET k$((i+1)) $((i+1)) 2>/dev/null)" = OK ]; do i=$((i+1)); done; echo "last OK: $i"
   ```

   Expected: after a few seconds `last OK: <n>`, with n at least 199. A line about the finished job may appear too. Window A shows one line for each closed connection, then `killed`, and its prompt is back.

6. Window **A**:

   ```
   server/build/install/server/bin/server --dir /tmp/strata-manual --durability always
   ```

   Expected: a line with `<n> records recovered`, or n + 1 if the kill came between a write and its reply. Then the listening line.

7. Window **B**:

   ```
   redis-cli -p 6380 GET k$i
   ```

   Expected: `"<n>"`: the last write that got an OK.

8. Window **B**:

   ```
   redis-cli -p 6380 DBSIZE
   ```

   Expected: `(integer) <n>`, or n + 1 as above. Never less than n.


**All or nothing, types and expiry after a kill**

9. Window **B**:

   ```
   redis-cli -p 6380 MSET a 1 b 2 c 3
   ```

   Expected: `OK`.

10. Window **B**:

   ```
   redis-cli -p 6380 RPUSH l x y z
   ```

   Expected: `(integer) 3`.

11. Window **B**:

   ```
   redis-cli -p 6380 HSET h f 1
   ```

   Expected: `(integer) 1`.

12. Window **B**:

   ```
   redis-cli -p 6380 SET t v EX 100000
   ```

   Expected: `OK`.

13. Window **B**:

   ```
   kill -9 $(cat /tmp/strata-manual/LOCK)
   ```

   Expected: nothing here. Window A shows `killed` and its prompt is back.

14. Window **A**:

   ```
   server/build/install/server/bin/server --dir /tmp/strata-manual --durability always
   ```

   Expected: `records recovered`, then the listening line.

15. Window **B**:

   ```
   redis-cli -p 6380 MGET a b c
   ```

   Expected: `1) "1"`, `2) "2"`, `3) "3"`.

16. Window **B**:

   ```
   redis-cli -p 6380 LRANGE l 0 -1
   ```

   Expected: `1) "x"`, `2) "y"`, `3) "z"`.

17. Window **B**:

   ```
   redis-cli -p 6380 HGET h f
   ```

   Expected: `"1"`.

18. Window **B**:

   ```
   redis-cli -p 6380 TTL t
   ```

   Expected: `(integer)` and a number of at most 100000: the time went on while the server was down.


**An interrupted last write**

19. Window **A**: press Ctrl-C.

   Expected: the prompt returns.

20. Window **A**:

   ```
   printf 'garbage' >> "$(ls /tmp/strata-manual/wal-*.log | tail -1)"
   ```

   Expected: nothing.

21. Window **A**:

   ```
   server/build/install/server/bin/server --dir /tmp/strata-manual --durability always
   ```

   Expected: a warning that starts with `cut 7 bytes after the last good record`, then `records recovered` and the listening line.

22. Window **B**:

   ```
   redis-cli -p 6380 GET a
   ```

   Expected: `"1"`.


**Damage in the middle**

23. Window **A**: press Ctrl-C.

   Expected: the prompt returns.

24. Window **A**:

   ```
   cp -R /tmp/strata-manual /tmp/strata-damaged
   ```

   Expected: nothing.

25. Window **A**:

   ```
   printf '\377' | dd of="$(ls /tmp/strata-damaged/wal-*.log | head -1)" bs=1 seek=100 conv=notrunc 2>/dev/null
   ```

   Expected: nothing.

26. Window **A**:

   ```
   server/build/install/server/bin/server --dir /tmp/strata-damaged
   ```

   Expected: `Strata did not start:`, with the file, the offset, the seq, and that nothing was changed. The prompt returns: the server does not run.


**`everysec`, and one server for each directory**

27. Window **A**:

   ```
   server/build/install/server/bin/server --dir /tmp/strata-manual --durability everysec
   ```

   Expected: `records recovered`, then the listening line, which ends in `durability: everysec)`.

28. Window **B**:

   ```
   redis-cli -p 6380 SET e 1
   ```

   Expected: `OK`.

29. Window **B**:

   ```
   kill -9 $(cat /tmp/strata-manual/LOCK)
   ```

   Expected: nothing here. Window A shows `killed` and its prompt is back.

30. Window **A**:

   ```
   server/build/install/server/bin/server --dir /tmp/strata-manual --durability everysec
   ```

   Expected: the same two lines as before.

31. Window **B**:

   ```
   redis-cli -p 6380 GET e
   ```

   Expected: `"1"`.

32. Window **B**:

   ```
   server/build/install/server/bin/server --dir /tmp/strata-manual --port 6381
   ```

   Expected: `Strata did not start:`, saying that another server uses the directory, with its process id. The prompt returns.

33. Window **B**:

   ```
   redis-cli -p 6380 INFO persistence
   ```

   Expected: among the lines `durability:everysec`, `read_only:0` and `unsynced_bytes:0`.

34. Window **A**: press Ctrl-C.

   Expected: the prompt returns.

35. Window **A**:

   ```
   rm -rf /tmp/strata-manual /tmp/strata-damaged
   ```

   Expected: nothing.

A failing or stalled disk cannot be produced by hand safely; the tests of section 11 cover it.

## Decision (summary)

| # | Decision |
|---|---|
| 1 | One checksummed and tagged record per command, fixed-width, format version in each file, at most 136 MiB |
| 2 | 64 MiB files named by first seq; the old file is synced before a new one starts; the directory is synced before a record goes in; no preallocation |
| 3 | `force` is `F_FULLFSYNC` on macOS; network volumes refused; power failure not claimed before Section 7 |
| 4 | Batches form during the previous sync; a log thread, plus a sync and a watching thread for `everysec` |
| 5 | `always` replies after the sync, `everysec` after the write |
| 6 | B = 32 MiB enforced before the write; T_warn 2 s; T_stop 10 s; writes wait |
| 7 | The first failure is final until a restart |
| 8 | Torn ends are cut, damage stops the start, told apart by a synced field; a keyed tag in every record keeps clients from forging one, and a value for each file in it keeps out records from freed blocks; the last file is rewritten at every start |
| 9 | A log limit of 8 GiB until Section 8 |
| 10 | Crash cycles in `ci.sh`, 1,000 by script |

## Consequences

- **Easier:** Sections 7, 8 and 10 get a seam for power loss and disk errors, a log that is always an unbroken run of seqs, and one recovery path that every start uses.
- **Harder:** three threads instead of one; 16 more bytes per record (synced, tag); every start copies up to 64 MiB; scripts need a directory.
- **Given up:** availability after any disk error; a start in spite of damage; a time limit under `everysec`; a bounded log before Section 8.

## Failure modes

| What goes wrong | What happens |
|---|---|
| `kill -9` | Everything written is still there; a partial last record is cut |
| Power failure under `always` | Only writes without a reply can be missing, if the drive honours the flush |
| Power failure under `everysec` | Up to B bytes of acknowledged writes can be lost |
| Write or sync error, disk full, log limit reached | Read-only from F until restart (section 7) |
| Disk stalls | Replies wait; under `everysec` first a warning, then the gate (section 6) |
| A synced record is damaged | The server refuses to start (section 8) |
| No room to rewrite the last file at start | The server refuses to start and says how much it needs |
| The clock is earlier after a restart | Time stands still until it catches up (ADR-009) |
| The data no longer fits the heap | The process ends, at each start again, until it gets a larger heap |
| Two servers on one directory | The second refuses to start |

## How it is tested

Sections 10 and 11.

## Where this differs from the plan and earlier ADRs

- **Plan, Section 5, "torn or corrupted record: recovery keeps everything before it and reports the damage".** True here for a torn end. For damage to synced records the server stops instead: going on would silently drop acknowledged writes behind the damage.
- **Plan, Section 5, "process crash: no acknowledged write lost under `everysec`".** Already narrowed by ADR-003: not after a reported sync failure.
- **Plan, Day 6, "admission control" for B.** The gate is where a record enters the log, not where a command enters the server (section 6).
- **Plan, "nightly".** There is no hosted CI, so it is a script on the maintainer's machine.
- **ADR-002, section 1:** one commit thread becomes up to three. Section 4's row for B gets its value.
- **ADR-003, section 8:** the production server has "no flag" that selects a commit stage. `--durability` is one. The rule's purpose stays: the controllable stage cannot be loaded.
- **ADR-010, section 7:** `INFO` gets new fields, and `persistence:none` changes.

The amendments to ADR-002, ADR-003 and ADR-010 were made in step 6.2, when this ADR was accepted.

## Decisions on the questions (owner, 2026-12-23)

All nine recommendations were accepted as written, with the change to the checksum named at the top.

| # | Question | Decision |
|---|---|---|
| 1 | Which level should the server use if you do not say? | **`always`.** The safe choice should be the one you get by doing nothing. It is slow for a single client here (331 writes a second), and `--durability everysec` is one option away. Redis defaults to `everysec`. |
| 2 | How much may `everysec` lose, and when should it warn and stop? | **32 MiB, 2 s and 10 s.** One busy second is 24 MB, so a healthy disk never reaches the limits. |
| 3 | When the disk stalls, should new writes wait or get an error? | **Wait.** It is what already happens when the disk is slow, and everything goes on by itself when the disk recovers. Clients that cannot wait have timeouts. |
| 4 | Keep a mode that saves nothing? | **Yes, `--durability none`**, with a loud warning. It lets the old speed numbers be compared with new ones. |
| 5 | If a synced record is damaged, should there be a way to start anyway? | **No, not now.** The server says exactly where the damage is and changes nothing, so the files can still be copied and examined. |
| 6 | Limit the size of the log until Section 8 can shrink it? | **Yes, 8 GiB.** Then the server becomes read-only instead of filling your disk. |
| 7 | Allow three threads for the log, where ADR-002 planned one? | **Yes.** With one thread a slow disk would hold up every `everysec` reply, and nobody would be left to raise the alert. |
| 8 | How should the 1,000 crash cycles be run without hosted CI? | **By hand before the section closes**, about 35 minutes. A nightly timer on your Mac can come later; it would also run while you use the machine. |
| 9 | Copy the last log file at every start? | **Yes.** It costs a fraction of a second and closes a hole that otherwise appears only after a failed sync, the worst moment to find it. |
