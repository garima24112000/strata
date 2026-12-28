# ADR-005: Power loss and the history checker

Purpose: how a power failure is simulated, what a recorded history holds, and the rules that decide whether what a restarted server shows is right.

- Status: Accepted (2026-12-24, approved by the owner with two changes: torn sectors, and a value for each log file against old blocks; both in section 1)
- Date: 2026-12-24
- Step: 7.1 (design); to be built in steps 7.2 to 7.4. Sections 8, 10, 11, 17 and 18 extend the checker
- Issues: B5 (history checker). Builds on ADR-003, ADR-004, ADR-009 and ADR-010

## Context

`kill -9` leaves everything that was written in the operating system's memory, so the crash harness (ADR-004, section 10) cannot find a missing sync, a missing directory
sync, or a reply that left too early. Those show only when the machine loses power. And whether a restarted server is right depends on what clients were told, not on which keys exist.

Two things are designed here: a **simulated disk** that gives every state a power failure may leave, and the **history checker** that judges such a state.

All measurements are from a throwaway prototype on the development Mac (2026-12-24), which ran the real server, log and recovery on a simulated disk.
They are in the [results log](../../results/results-log.md).

## 1. What a power failure does to files

### What is documented

| # | Fact | Source |
|---|---|---|
| S1 | After a power failure "only some or none" of the data given to plain `fsync` may be there, and later writes may be present while earlier ones are not. `F_FULLFSYNC` asks the drive to flush its cache, and is implemented for APFS. Some drives have ignored the request | macOS manual pages `fsync(2)`, `fcntl(2)` |
| S2 | `fsync` makes a file's data and metadata safe, also through the disk's cache. It does not necessarily make the file's **directory entry** safe; the directory needs its own `fsync`. `fdatasync` leaves out metadata that is not needed to read the data back, but a changed size is needed | [fsync(2), Linux](https://man7.org/linux/man-pages/man2/fsync.2.html) |
| S3 | `rename` guarantees that the new name always exists, even if the system crashes in the middle | macOS manual page `rename(2)` |
| S4 | APFS writes its own structures by copy-on-write and in checkpoints. A checkpoint that was interrupted is ignored, and an older one is used | [Apple File System Reference](https://developer.apple.com/support/downloads/Apple-File-System-Reference.pdf), "Container" |
| S5 | ext4's default `data=ordered` writes data blocks before the metadata that refers to them. `data=writeback` keeps no such order and can show old data in recently written files | [ext4, kernel documentation](https://docs.kernel.org/admin-guide/ext4.html) |
| S6 | The same page calls ext4's `data=writeback` similar to the journaling of XFS, which is of metadata only | the same |
| S7 | Tests of six Linux file systems: overwriting one sector was atomic on all; an append of several blocks was not; with delayed allocation (ext4's default) an append may become durable after later operations; `rename` was atomic on all that journal or copy on write; ext2 and btrfs reorder directory operations | [Pillai et al., OSDI 2014](https://www.usenix.org/system/files/conference/osdi14/osdi14-paper-pillai.pdf), section 2.2 and table 1 |
| S8 | "Powersafe overwrite": a write that is cut off does not change bytes outside its range. SQLite assumes this today; it did not before version 3.7.10 | [SQLite](https://www.sqlite.org/psow.html) |

Apple documents no order for unsynced file data on APFS beyond S1. The model therefore promises nothing there.

### The model

A power failure can happen between any two calls, and during any call. For the calls made before it:

| What | What the simulated disk may leave |
|---|---|
| Data written before a sync **began**, once that sync has returned without an error | Always there |
| Data written while a sync runs | As unsynced data: the sync does not cover it |
| Unsynced data | Each **512-byte sector** on its own: as it was at the last sync, or as it was after any later write to it. So writes are dropped, kept or reordered, and one write is torn at any sector |
| One write, in an extra kind of state | Cut at any byte |
| **Torn sector**, at a low rate | One sector of an unsynced write is partly new data and partly **garbage** (random bytes). In most of these states the garbage is only where unsynced data was being written. In a separate kind it also covers synced bytes in the same sector |
| **Old blocks**, at a low rate, and in all the small scenarios | A sector whose data is missing, in a file that has no synced byte in it, shows instead of zeros what stood in a **deleted or replaced file**. Only files whose removal was synced before the sector was first written, and files left over by an earlier power failure |
| File size | Anything from the synced size to the largest size written, independent of the data. A part whose data is missing reads as **zeros** |
| New file | Its **name** is there only after a directory sync that began after it was created, or by luck. Its synced content does not help |
| Rename | Old or new, never neither and never half. By luck until the directory is synced |
| Delete | The file may come back until the directory is synced |
| Several changes of names since the last directory sync | Each on its own, in any combination |
| Changes of names before a **failed** directory sync (step 8.5) | Each stays uncertain for good, whatever later syncs report, until a newer change of the same name is synced |
| A sync that **failed** | Its data stays unsynced for good, also if a later sync succeeds (ADR-004, section 7) |

**Why 512 bytes.** It is the smallest unit in use. The development Mac's drive has 4,096-byte blocks (`diskutil info /`), and operating systems write whole pages of 4 KiB or 16 KiB. Smaller pieces
contain every outcome of larger ones. *Not chosen:* pages only (fewer states, but it hides tears a 512-byte drive can make); single bytes everywhere (no drive does it, and there are far more states; one extra state per cut covers it).

### Where the model is stricter or looser than real disks

| | |
|---|---|
| **Stricter** | Directory changes are lost independently; journaling file systems keep their order (S4, S7). Size and data are independent; ext4 in its default mode writes data first (S5). A file's own sync never saves its name. A sync covers one file only, although `F_FULLFSYNC` flushes the whole drive. Old blocks show up on every simulated disk, although ext4's default mode rules them out (S5) |
| **Not promised: synced bytes beside a torn write** | Strata appends behind synced records **in the same sector**. A drive that destroys a sector it was writing can lose synced records. The disk simulates it, but no guarantee covers it: see "Torn sectors" |
| **Looser: the drive is honest** | A drive that ignores a flush is not modelled, and never claimed |
| **Not reached** | The creation of the log directory and the sync of its parent, and the file `LOCK`: `RealDirectory` does them outside the seam |

### Torn sectors

S7 says that overwriting one sector was atomic on the systems tested, and S8 that a cut write leaves the bytes beside it alone. Not every drive promises either. What the two kinds of state cover:

| Garbage | Stands for | What recovery must do |
|---|---|---|
| Only among unsynced bytes of the sector | A drive that does not write a sector in one piece, but keeps S8 | **Always start.** The torn record and what follows it are cut, as an interrupted write (ADR-004, section 8). Every synced record is there |
| Also over synced bytes of the same sector | A drive that breaks S8 too | What ADR-004, section 8, says for a changed synced record. If a later record says that it was synced: **stop**, as damage. If none says so: **cut** and report, its "known limit", so acknowledged writes can be missing. In both cases never a wrong record, and never one after a gap |

- The second kind is **not part of any guarantee**: rules R4 and R5 of section 4 are not applied to it, only R3 (or a refusal). It is there to show that the server does not make it worse. The disk marks such states.
- It could be avoided by filling up to the next sector after each sync, up to 511 bytes for each batch. Not done.
- **Not covered:** garbage in sectors that were not being written, and a whole sector of garbage without a write to it. That is damage by the drive itself.
- **Rate:** about 1 in 10 random states has a torn sector. More would hide the plain losses, because everything behind a torn record is cut.

**Amended in step 8.7: at every place, not at a low rate.** Where few pieces are loose, all states are tried, and those had no torn sectors at all. The random states had one in ten. Now each place with a loose sector also gets one random state in which
one sector, chosen from all files, is torn. The runs count how many of these states have the torn sector in the log, in a table and in a manifest that is being written.

### Old blocks

**The problem.** On a file system that can show old data in new parts of a file (ext4 with `data=writeback`), a lost record could be replaced by an **old record of the same log** at the
same place: every start rewrites the last file and frees its old blocks, and seqs are used again after a cut. Tried in step 7.1 with a log made for it:

- The old record is normally earlier in time than the one before it. Recovery then **refused to start** and called it damage.
- If both had the same millisecond, recovery **accepted the old record**: a write that was cut came back.

This is not possible in ext4's default mode by its documentation (S5). For XFS we found no statement either way. The log's secret does not help, because the record is genuine.

**The fix (step 7.2, owner's decision).** Each log file has a random value of its own in its header, and every tag covers it (ADR-004, section 1). A record of another file fails the tag, so it is junk: it is neither accepted nor taken as
proof of damage. The format stays version 1, because nothing has been released.

**A second case, found while designing the fix.** A new file's header is not synced at once either. If the first block of a deleted log file shows up there, it begins with a **whole, valid header** with another first seq or
time, and recovery would call the file damaged. A last file that holds no record is now compared with what its header must say, and is removed if it differs (ADR-004, section 8, "a partial header").

**What the disk simulates:** sectors of 512 bytes, mostly from the same place in the old file, because only there do records line up. Real file systems use blocks of 4 KiB; smaller pieces contain their outcomes.
**Not covered:** old data of other programs is random bytes to Strata, and a file system that gives the block of a file still in use to another one is broken.

## 2. The simulated disk

### Options

1. **Keep two versions of each file** ("shown" and "on disk"), as `ForgetfulDisk` does. It gives one state per run: everything unsynced is gone.
2. **Record every call, and build the states afterwards** (chosen). One run gives the states for a power failure at every point.
3. **Cut a real run short** at a random call. Each state costs a whole run.

### How it works

`PowerLossDisk` implements the seam of ADR-004 (`Directory`, `StorageFile`), in memory. It keeps a **journal**: one list, in one order, of

- every create, write (with its bytes), rename and delete;
- the **beginning and the end** of every sync, of a file or the directory, and whether it failed;
- every **reply released to a client**, noted before it leaves.

A **cut** is a place in the journal. Everything before it has happened. At each cut the disk knows what is surely there and what is only possible, and can build any allowed state.
Because replies are in the same list, each cut also says exactly **who had been told what**.

- Reply before cut, and the write missing afterwards: a lost acknowledged write.
- Simulated syncs take a little time, chosen at random, so that several clients' writes form a batch.
- A process crash can also be simulated: the journal goes on, and unsynced data stays readable but not safe. So "process restart, then power failure" is covered.
- A run goes on from one of the states: start, load, power failure, start, load, and so on.

### Exhaustive or sampled

The number of states is 2 to the power of the number of loose pieces (more if a sector was written several times).

| Where | How |
|---|---|
| Every cut with at most 8 loose pieces | **All** states |
| Any other cut | Nothing kept; everything kept; only the first piece lost; only the last piece kept; the last one lost; sizes kept but data zero; one tear at a byte; and 5 random ones, some of them with a torn sector or old blocks |
| Small fixed scenarios: first start, a new log file, the rewriting at a start, one `MSET` | **All** states at every cut, 12 pieces at most, each missing sector once as zeros and once as an old block |

Measured with runs of about 1,000 commands from 8 clients:

| Values, file size | Level | Most pieces at a cut | States | States per second |
|---|---|---|---|---|
| short, 500 bytes | `always` | 2 | 1,186 to 1,388 | 7,192 to 10,196 |
| up to 2,000 bytes, 20,000 bytes | `always` | 17 | 1,908 to 2,201 | 9,066 to 11,084 |
| the same | `everysec`, B = 20,000 bytes | 56 | 2,077 to 2,098 | 7,940 to 8,921 |
| the same, all states up to 8 pieces | `always` | 18 | 6,505 | 8,847 |

- **Short values test little:** at most 2 pieces are loose. So the load must have larger values. Both kinds are run.
- **CI:** 16 runs (2 levels, 2 connection layers, 4 settings), about 60,000 states. Budget: **30 s**. By the measured rates the states alone take under 10 s.
- **`scripts/power-loss.sh`:** the same with as many runs as asked for, by hand and before a section closes. It prints its seed. A failure keeps the disk's files and the history, and prints the cut and the choice.

### The test disks of Section 6

| Disk | What happens | Why |
|---|---|---|
| `ForgetfulDisk` | **Replaced** by `PowerLossDisk`; its tests stay and run on the new one | "Everything unsynced is gone" is one of the new states. Two models of a power failure could disagree |
| `RecordingDisk`, `FailingDisk`, `GatedDisk` | **Kept**: order of calls, a chosen failure, a held call | They wrap any disk, also the new one. Section 10 needs a failure *and* a power loss |

**Where they live.** All in the module `faults`, which depends on `storage` and is used by tests only; the build already refuses it in production. *Not chosen:* staying in `storage`'s test fixtures, as ADR-004, section 11, says.
The plan names `faults`, and the decision log (step 1.1) expected this change. The server's tests still see no `storage`: they get the disk through `engine`'s fixtures, as today.

### Settled while building (step 7.2)

- **Sizes that are tried:** in "all states", the sizes the file has had since its last sync, and each sector's end between them. Any other byte comes from the tear and the random states.
- **Old blocks in "all states":** each state twice, once with zeros and once with the old block in *every* missing sector. A mixture comes from the random states. They come from the last 6 files that are gone, and from data that was cut off by an
  earlier power failure.
- **Synced bytes harmed** is asked for on its own (`harmedSector`), never mixed into the other states, and each such state is marked.
- **The disk is checked against a second version of the model** (`SlowModel`), written from section 1 in another way: a sector is as it was shown at some moment since the last sync began. Both must give exactly the same states for random calls.
- **Found with it:** a torn header of an unfinished log file stopped the start ([journal](../journal.md), step 7.2). ADR-004, section 1, "Versions", has the rule now.
- **Bugs planted in the disk:** D1 a sync covers what is written while it runs; D2 no old blocks; D3 the sync of a file saves its name. Caught by `PowerLossDiskTest`. H7 and H8 are caught by `PowerLossScenariosTest.theRewritingAtAStart`.

### Settled while building (step 7.3)

- **A power failure between two changes of the disk is tried once, at the last moment before the next change.** A reply that leaves, a report of the log and the beginning of a sync change nothing on the disk, so the states are the same. What clients had been told
  only grows, so the last moment asks for the most. Nothing is lost by it, and there are about 5 times fewer states.
- **A run has 600 commands,** not 1,000. Every state reads the whole log, so the time grows with the square of the length. One CI run is now about 65,000 to 70,000 states, close to the 60,000 planned.
- **Restarts and failed syncs** (`PowerLossRestartTest`) use the sampled states everywhere.
- **The real B** has one run of its own, with values of 500,000 bytes and only the state that keeps nothing unsynced. It is made once and not on both connection layers, because B belongs to the log.
- **The run asks for enough:** it fails if too few places had several loose pieces, or if `everysec` never came near B.

## 3. The history

### What is recorded

One entry for each command a test client sent:

| Field | Meaning |
|---|---|
| start | Which start of the server it belongs to, from 1. **Needed because seqs are used again after a cut** (ADR-004, section 8). It is not the leader's epoch of Section 18, which gets its own field |
| client, op id | The connection's number in the test, and the command's place on it |
| outcome | `OK`, `REJECTED` or `UNCERTAIN`, see below |
| seq | The server's seq; `-` if it got none; `?` if nobody knows |
| position, time | Where it ran in the order, and the executor's time (ADR-003, ADR-009); `?` if unknown |
| sent, received | The client's clock, in nanoseconds. **For people reading it. No rule uses them.** Section 18 will need them |
| command | With its keys and values. Every value written is a unique id, `client.op id`, so a value names the write it came from. Padding for size is added behind it |
| reply | Exactly what the client received; `~` if nothing |

### The three outcomes

| Outcome | When | May it be there after a restart? |
|---|---|---|
| `OK` | A success reply was released | It must, within the level's promise |
| `REJECTED` | The server answered that it did not do it: `-READONLY`, `-WRONGTYPE`, another error, `NX` not met. No seq | **Never** |
| `UNCERTAIN` | It has a seq and got `-UNCERTAIN`; or no reply came (kill, power failure, timeout, lost connection) | Yes or no, but only in its place in the order |

- An `OK` command without a seq is a read at its position, also a `DEL` that found nothing (ADR-003, section 2).
- **More exact than the plan:** it says UNCERTAIN means "seq assigned". After a kill nobody can know that. Such a command has the seq `?` and may also never have run.
- "Released" counts, not "received": a reply may be lost on its way, and the promise was already made.

### The file

Text, one line for each command, fields separated by tabs, bytes outside plain text escaped as `%xx`. The first line gives the format's version and the names of the fields; a line for each start gives the level, B
and the seq it started from; a line for each end says how it ended.

```
strata-history 1   start client op outcome seq position time sent received command reply
start 1  always  B 33554432  from-seq 0
1  3  17  OK         41  41  1766600000123  8123456  8354460  SET k1 3.17  +OK
1  5  9   OK         -   41  1766600000123  8130021  8328241  GET k1       $3.17
1  3  18  UNCERTAIN  ?   ?   ?              8391177  -        DEL k1       ~
end 1    kill  committed 41  failed-from -  lost-bytes 0  tables-through 30
start 2  always  B 33554432  from-seq 41
```

| Option | |
|---|---|
| Text lines (chosen) | Can be read, searched and cut down by hand when a run fails |
| Binary | Smaller, but unreadable without a tool. Size is no problem here |
| Only in memory, printed on a failure (today) | Cannot be checked again later, or by another process |

- **Size, measured:** 97 to 110 bytes for each command: 0.1 MB for 1,000, 10 MB for 100,000, 110 MB for 1,000,000. Padding is not written out, only its length.
- **Who writes it.** The client side knows command, reply and clocks. The server side knows seq, position and time, through the existing `ReplyObserver`, before a reply leaves. A run merges them by connection and place.
  With `kill -9` the server's part is a file, as in `CrashServer` today.
- Kept only after a failure, and by the scripts.

### Settled while building (step 7.3)

- **Clocks:** sent and received are both times since the run began, not a time and a duration.
- **The end of a start** says what R4 needs and no client knows: the highest seq reported committed, the seq at which the log failed and whether it was a write or a sync (`failed-from 42 sync`), and how many log bytes of committed records the next start did
  not find. So a file can be judged on its own.
- **Padding:** 16 or more `x` in a row are written as `%{n}`, their number.
- **Replies** are written as in RESP2, `+ - : $ *`, with `$~` and `*~` for the two kinds of nil.

## 4. The rules

Words: a history has starts 1, 2, … Start *e* begins in state S(e) at seq P(e); start 1 with nothing at 0. **P** is the last seq found when the next start has recovered. **C(cut)** is the highest seq reported committed before the crash.

### R1. One order

The order is the order of seqs, never of clocks. Within one start the seqs are P(e)+1, P(e)+2, … without a gap, each used once. A client's positions never go back. Times never go back in this order, also from one start to the next.

### R2. Every reply is right at its position

A write's reply is computed from the state just before its seq, at its time. A read returns the state at its position and time. A command without a seq must have changed nothing. This holds for every type:

- **`MSET`:** one seq, so all its keys change in one step.
- **Expiry:** a value is live at time t if t ≤ its expiry. Relative times count from the write's own recorded time, never from the checker's clock. Tests move the clock by hand.
- **Lists:** pushes, pops and `LRANGE` are judged on the whole list. No element is popped more often than it was pushed.
- **Hashes:** judged on the whole hash; field order does not matter; a repeated field in a reply is an error.
- **`DBSIZE`:** between the live keys and the live plus expired ones.

### R3. The recovered state is a prefix

After a crash the store equals **the state after exactly the writes S(e), P(e)+1, …, P**. Compared completely: every key, value, element, field and expiry. The state is computed from the clients' *commands*, not from the log's records, so a
mistake in the log's encoding cannot hide itself.

It follows that an `MSET` is there completely or not at all, that no write is missing in the middle, and that an UNCERTAIN write is there exactly if its seq is at most P.

### R4. P is high enough

For each released reply, its **dependency** is the seq it relied on: a write's own seq; for a read, the last write to any key it looked at, at or before its position (ADR-003, section 2). **Need** is the highest dependency of all replies released before the crash.

| Crash | `always` | `everysec` |
|---|---|---|
| Process | P ≥ need | P ≥ need. After a **reported sync failure**: as for power |
| Power | P ≥ need | the log bytes of the records in (P, C(cut)] are at most **B = 32 MiB** |

- Reads count: if client B saw a value, it must not vanish under `always`, even if the writer never got its reply.
- Bytes are log bytes with each record's overhead, as the gate counts them (ADR-004, section 6).

### R5. A start never refuses after a crash

After a power failure or a kill alone, recovery must succeed. "The log is damaged" is then a wrong answer.

### R6. After a failure at seq F (ADR-003, sections 6 and 7)

Writes from F on got `-UNCERTAIN`, later ones `-READONLY`. Reads after the failure match the state at F − 1, whatever their position says. If recovery brings writes from F on back, they take their place **at the restart**, after all those reads. This settles
the point ADR-003, section 7, left to this ADR.
A read whose key was last written at or after F may still have either answer, `-UNCERTAIN` or the state at F − 1: the history does not say whether it ran before or after the failure (decision log, step 2.3). Both are safe.

### R7. The next start

It begins with S(e+1) = the state at P and seq P+1. Seqs above P of the old start are finished: those writes never appear again.
Leaving them out, all starts together are one history, and it must satisfy R1 and R2 as a whole.

### R8. The tables alone (step 8.7)

The tables that a crash leaves, read without the log, are the state after exactly the writes 1 to K. [ADR-011](011-flush-manifest-checkpoint.md), section 11, has the details. The end line's `tables-through` is K; it is left out without tables.

### Settled while building (step 7.3)

- **The time after a restart** may not be before the time of the last record that was found. That is what the server knows; reads after that record may have had a later time.
- **After a failure at F,** the dependency of a read is at most F − 1, whatever its position says: it did not see the later writes (R6).
- **Every problem names the promise it breaks:** a wrong state (R3), an acknowledged write lost, a seen write lost, more than B lost (R4), a start refused (R5). Each test asks for one of them.
- **States with synced bytes destroyed** are judged by R3 only, or the start may refuse (section 1).

### Commands with unknown seqs

- **Simulated power failure:** there are none. The server itself goes on after the cut, so every seq is known.
- **A real `kill -9`, or LazyFS:** a few are unknown. They are tried in every way that keeps each client's order, and one way must fit (as `CrashHistory` does today).

### Eviction

There is none yet. When Section 12 adds it, durability tests run without it, or it becomes a recorded event with a place in the order.

### Why "every acknowledged key exists" is wrong

`always`; the machine loses power after the last line:

| Seq | Command | Client was told |
|---|---|---|
| 1 | `SET a 1` | `OK` |
| 2 | `SET a 2` | `OK` |
| 3 | `SET b 1` | `OK` |
| 4 | `DEL b` | `1` |
| 5 | `MSET x 5 y 5` | nothing |

**Recovered: `a = 1`, `b = 1`, `x = 5`.** Every key with an acknowledged `SET` exists, so that rule is content. Yet:

- `a` has an old value: the acknowledged seq 2 is lost;
- `b` is back from the dead: the acknowledged seq 4 is lost;
- `x` without `y` is half an `MSET`.

No P gives this state (R3). The rule also complains when all is well: recovered with P = 4, `b` is missing, and that is right. It looks at keys; what must survive is the *order of writes* up to a point.

## 5. Cost

Checking any history of overlapping operations for a legal order takes exponential time in general. Here the server **says** the order. What seqs make cheap:

1. **One pass for all replies.** Each is compared with one state.
2. **The replies are checked once for a run, not for every power failure.** For a cut only two things are left: P against *need*, a running maximum over the journal; and one comparison of states.
3. **The state at any seq is a lookup.** Each key keeps its versions by seq. Today's checker copies the map of all keys for every write.

| Commands | Keys | Versions for each key | Today: whole map for each write |
|---|---|---|---|
| 1,024 | 8 | 1 ms | 1 ms |
| 10,240 | 8 | 10 ms | 7 ms |
| 100,096 | 8 | 78 ms | 56 ms |
| 10,240 | 1,000 | 6 ms | 45 ms |
| 100,096 | 1,000 | 88 ms | not run |
| 1,000,192 | 1,000 | 1,178 ms | not run |

- With 8 keys today's way is a little faster. The change is for later sections, which need many keys for flushes and compaction.
- About 1.2 µs for each command: a CI run's histories of about 1,000 commands cost 1 to 2 ms each.
- **The only search left** is for unknown seqs after a real kill. Two clients have up to 4 commands open and six have 1, so at most 5² × 2⁶ = 1,600 combinations at a seq, and replies rule out most. The limit of 200,000 states stays, and reaching it fails the run.

### What is reused

| Today | From now on |
|---|---|
| `HistoryChecker` | **Kept and extended**: R1 and R2 are what it does. New: versions for each key, starts, each reply's dependency, R4 |
| `CrashHistory` | **Kept** for real kills: the search |
| `CrashHarnessTest`, `scripts/crash.sh` | **Kept**. Writes the new format instead of its own text |
| `HistoryCheckerTest`, `CrashHistoryTest` | **Kept**, all wrong histories in them; new ones for R3 to R7 |
| `ForgetfulDisk` | **Replaced**, section 2 |

## 6. Planted bugs

`PowerLossTest` runs the server on the simulated disk; `PowerLossRestartTest` does several starts, with process crashes and failed syncs in between. Bugs marked * use a change that an existing planted bug makes too, now caught through the clients' eyes.

| Bug | What the patch does | Must be caught by |
|---|---|---|
| **H1** skipped fsync (plan) | The log counts a batch as synced without calling `force` | `PowerLossTest.nothingAcknowledgedIsLostUnderAlways` |
| **H2** double replay (plan) | After recovery the first record of the last file is applied once more | `PowerLossTest.theRecoveredStateIsAPrefix` |
| **H3** half batch (plan) * | An `MSET` is written as one record for each key | `PowerLossTest.anMsetIsThereCompletelyOrNotAtAll` |
| **H4** early reply (plan) * | `always` reports a batch before its sync | `PowerLossTest.nothingAcknowledgedIsLostUnderAlways` |
| **H5** | The sync runs on another thread and returns before the data is safe | the same |
| **H6** * | No directory sync for a new log file | the same |
| **H7** | No directory sync after the last file is rewritten at a start | `PowerLossRestartTest.whatFollowsARestartIsSafe` |
| **H8** | The copy made at a start is renamed before it is synced | the same |
| **H9** * | `everysec` acknowledges past B | `PowerLossTest.everysecLosesAtMostB` |
| **H10** | Recovery keeps a torn last record: its checksum and tag are not checked | `PowerLossTest.theRecoveredStateIsAPrefix` |
| **H11** | Replay swaps two neighbouring records | the same |
| **H12** * | A new log file starts before the old one is synced | `PowerLossTest.aStartNeverRefusesAfterAPowerFailure` |
| **H13** * | What was written during a sync counts as synced | the same |
| **H14** * | The last file is continued in place after a failed sync | `PowerLossRestartTest.aFailedSyncThenARestartThenAPowerFailure` |
| **H15** * | A read shows a pending write without waiting for it | `PowerLossTest.nothingAnyoneSawIsLostUnderAlways` |
| **H16** | Recovery counts expiry times from the restart | `PowerLossTest.theRecoveredStateIsAPrefix` |

- **H2, a finding:** applying *every* record twice in order changes nothing visible, because records hold results, not changes (ADR-010). The harmful form is an old record applied after newer ones.
- **The prototype** already caught H1 or H5 (a sync that does nothing: 1,686 of 2,116 states wrong) and H6 together with H7 (3,331 of 4,523), and found no wrong state in 17 correct runs. The other bugs have not been tried.
- **Built in step 7.3:** bugs marked * use the patch file of the older bug. H7 and H8 are in the list twice: H7 and H8 for the scenarios of `storage`, H7R and H8R for `PowerLossRestartTest`. H2 as built lets the store ignore a record that no longer fits.
  H11 swaps neighbours only if both hold strings or deletions: with a list or a hash the store itself refuses the wrong order.
- **H13 no longer depends on luck (step 7.4).** It needs a write during a sync and another one after it, which the random loads give only by chance. `PowerLossTest.aStartNeverRefusesAfterAPowerFailure` now begins with a run in which the sync waits for
  the client and the client for the sync. With the bug the second record says that the first is synced, so losing the first looks like damage. All states are tried there.
- **The checker is checked too:** one hand-made wrong history for each rule R1 to R8, and the table of section 4.

## 7. LazyFS

**What it is.** A file system for Linux (FUSE) that keeps unsynced data in its own cache and drops it on command ([source](https://github.com/dsrhaslab/lazyfs), [paper](https://www.vldb.org/pvldb/vol17/p3017-ramos.pdf); MIT licence; "research prototype"). Version read: 0.3.1.

| | Simulated disk | LazyFS |
|---|---|---|
| Real `RealDirectory`, Java `FileChannel`, system calls, real process | no | **yes** |
| Written by someone else, so without our misunderstandings | no | **yes** |
| Which unsynced data is lost | any part | all of it, or one write torn as configured |
| Missing **directory** sync | **yes** | **no**: in its source, create, rename and delete go straight to the disk below, and there is no handler for a directory sync |
| States for each run | thousands | one |

So it is a second opinion about file syncs in the real program, not a replacement. It says nothing about APFS.

### Plan

By hand only: `scripts/lazyfs.sh`. It needs Docker, because macOS has no FUSE of this kind. Docker Desktop was not running during this step, so **nothing here has been tried**: not the build on ARM, nor whether its Linux kernel offers `/dev/fuse`. LazyFS names only Debian 11 and Ubuntu 20.04 as tested.

1. **Check.** If Docker does not answer, stop and say so. The script never starts, stops or configures Docker. It notes the list of all containers and their state.
2. **Image** `strata-lazyfs:0.3.1`: Debian 11, its build tools and FUSE 3, a Java 21 runtime, and LazyFS at the fixed commit of version 0.3.1. Built once; only this step uses the network.
3. **Container**, one for each run:

   ```
   docker run --rm --name strata-lazyfs-<random> --label strata=lazyfs --network none \
     --cap-add SYS_ADMIN --device /dev/fuse --memory 3g --cpus 2 \
     -v <classes>:/strata:ro -v <main clone>/build/lazyfs/<run>:/out strata-lazyfs:0.3.1
   ```

   Not `--privileged`, no port, no shared volume, no Docker socket. If `/dev/fuse` needs more than this, stop and ask.
4. **Inside, one cycle:** mount LazyFS over an empty directory; start the crash harness's server on it, with its reply file *outside* LazyFS; load from 8 clients; `kill -9`; `lazyfs::clear-cache`, and wait for its confirmation; start again; read
   everything back; check by section 4. The kill comes first, so nothing is written between the "power failure" and the end.
5. **Runs:** 100 cycles for each level, and 20 with a torn write (`torn-op`).
6. **Proof that it bites:** the same with H1 planted must fail.
7. **End.** The script removes only the container whose id it was given, never by name pattern and never with `prune`. It compares the list of other containers with the one from step 1 and reports any difference. The image stays until it is removed by hand; the command is printed.

**Expected difference:** the server warns that it does not know the volume's kind. That is right.

**If it cannot run here:** first a small Linux virtual machine of its own (for example Lima), only with the owner's agreement. Otherwise it is left out, and [guarantees.md](../guarantees.md) says so. The claims of section 8 rest on the simulated disk.

### Settled while building (step 7.4)

`scripts/lazyfs.sh` exists, and **has not run on LazyFS**: Docker was not running. Its parts outside the container were tried with a stand-in for `docker` and for LazyFS's two pipes. The image was never built and LazyFS never mounted.

- **The harness is the crash harness.** `LazyFsCycles` gives `CrashHarnessTest` another place for the data and one more action after each kill. `CrashHistory.afterPowerFailure` says what a power failure may take: nothing at `always`; at `everysec`
  the last writes, with everything their clients did afterwards. `CrashHistoryTest` has right and wrong histories for it.
- **A torn write** ends LazyFS itself, so it is mounted again after the kill. Read in its source, not tried: through the pipe a torn write is always the *next* write of the named file, and the option `occurrence` of its README is refused.
  So the log is one large file in these runs, and the harness asks for the tear at a random place in the load.
- **The base images** are fixed by their digests, LazyFS by its commit.
- **The proof with H1** counts only if the run fails because acknowledged writes are missing or the log is called damaged, not if it fails in another way.

### As run (step 8.8)

LazyFS runs in Docker Desktop on an ARM Mac with what the plan above allows: `SYS_ADMIN`, `/dev/fuse`, no network. The results are in the [results log](../../results/results-log.md), the limits in [guarantees.md](../guarantees.md). What was read in its source is now tried:

- Unsynced content is gone after `clear-cache`, also in a file that was renamed after it was written. Creating, renaming and deleting stay.
- A torn write ends LazyFS, and the mount after it goes on with what was synced.
- **New:** LazyFS does not say how large it is (no `statfs`), and the server refuses to start on a disk without room. The harness gives it the free space of its own disk instead.
- **New:** the packages of the image had to be fixed too: Debian 11's mirror no longer has all of them.
- The harness has tables and log deletion now, and M5 (a table is not synced) is planted besides H1.

## 8. What guarantees.md may claim after this section

Added in step 7.4, each with its test. Nothing more than this:

1. **Power failure or crash of the operating system, `always`.** Every write a client got a success for is there after the restart, and so is every value a client was shown. The state is the one after all writes up to some point in their order. An `MSET` is there completely or not at all. *Conditions:* macOS, a local
   APFS volume; **the drive does what it says when asked to flush its cache**; a write that is cut off does not change synced bytes next to it. *Tested with:* a simulated disk, never by cutting the power.
2. **The same, `everysec`.** The state is again the one after all writes up to some point, but acknowledged writes at the end can be missing: **at most 32 MiB** of log records. There is no limit in time. Clients may have read values that are missing afterwards.
3. **Start after a power failure.** The server starts by itself. An interrupted last write is cut and reported, also if the disk left garbage or blocks of deleted log files in its place.
4. **Process crash:** the entry stays. Its tests now include a process crash followed by a power failure.

**Still not claimed:** Linux, also if LazyFS passes; drives that ignore a flush; damage by the drive itself; network volumes; a time limit under `everysec`; memory.

## 9. Build split

| Step | What | Tests |
|---|---|---|
| **7.2** The simulated disk | The file value in the tag (ADR-004, section 1). `faults` depends on `storage`; `PowerLossDisk`; the other test disks move there, `ForgetfulDisk` goes | The disk's own tests: one for each row of the model in section 1, and a property against a slow, simple version of the model. All Section 6 tests on the new disk. All states of the small scenarios. Planted H7, H8 (caught here by the scenarios; again by `PowerLossRestartTest` in step 7.3), W24 to W27, and D1 to D3 in the disk itself |
| **7.3** The checker and the power-loss runs | History format; `HistoryChecker` with versions, starts and R3 to R7; the crash harness on the new format; `PowerLossTest`, `PowerLossRestartTest`; `scripts/power-loss.sh` | Wrong histories for each rule; format written and read back (property); old and new checker agree on random histories before the old way is removed; both levels, both connection layers; one run with the real B of 32 MiB. Planted H1 to H6, H9 to H16 |
| **7.4** LazyFS and closing | `scripts/lazyfs.sh`; guarantees.md; README; section summary; manual test tried out | 1,000 cycles of `crash.sh` for each level, a long `power-loss.sh`, all planted bugs, `compat.sh`, `clients.sh --upstream`, LazyFS |

**For later sections:** the disk needs no change for Section 8 (tables and manifest use the same seam). The checker gets "flush" and "compaction" as cuts, not as rules: they must change nothing visible. Section 17 compares two states at one seq.
Section 18 adds the leader's epoch and the two clocks.

## 10. Manual test at the end of the section

You plant a bug yourself and see it caught. **One** terminal window, **A**, starting in the repository folder. The bug goes into a copy in `/tmp`, so the repository stays clean. No step depends on how fast you type. Step 7.4 typed every step into a real shell and corrected the outputs. The runs are random, so seeds and numbers differ each time; both bugs were caught in 20 of 20 repeats.

**Prepare**

1. Window **A**:

   ```
   git worktree add --detach /tmp/strata-bug HEAD
   ```

   Expected: a line that starts with `HEAD is now at`.

2. Window **A**:

   ```
   cd /tmp/strata-bug
   ```

   Expected: nothing.

3. Window **A**:

   ```
   scripts/power-loss.sh --runs 2
   ```

   Expected: after a few seconds, two lines for each level with the seed and the number of states checked, `power-loss: PASS always`, `power-loss: PASS everysec`, and at the end `power-loss: PASS; output:` and a folder.

**Bug 1: answer before the sync**

4. Window **A**:

   ```
   git apply scripts/planted/W1-always-reports-before-its-sync.patch
   ```

   Expected: nothing.

5. Window **A**:

   ```
   scripts/power-loss.sh --runs 2 --durability always
   ```

   Expected: a line that starts with `power-loss: FAIL always 1 of 2` or `2 of 2`, with the seed and `acknowledged write lost: seq N, the last seq found is M`, M below N. It can also say `a write that a client saw is lost`: another client had already read it. Long values fill the lines with `x`. The last line is `power-loss: FAIL; output:` and the folder with the history.

6. Window **A**:

   ```
   cat "$(ls -t build/power-loss/*/failure.txt | head -1)"
   ```

   Expected: one lost write, the last command a client relied on with what it received (`Status[text=OK]` for a `SET`), and the last calls to the disk. After the last `note Committed` there is no `sync of file … ended`: the client was answered too early. At the end, what the server found, with a `last seq` that is too low.

7. Window **A**:

   ```
   git checkout -- .
   ```

   Expected: nothing.

**Bug 2: your own, a missing directory sync**

8. Window **A**:

   ```
   sed -i '' '/directory.sync();/d' storage/src/main/java/io/github/garima24112000/strata/storage/LogWriter.java
   ```

   Expected: nothing.

9. Window **A**:

   ```
   git --no-pager diff --stat
   ```

   Expected: one file, `1 deletion(-)`.

10. Window **A**:

    ```
    scripts/power-loss.sh --runs 2 --durability always
    ```

    Expected: `power-loss: FAIL; output:` as the last line. A whole log file can be gone, so the lines above say `start refused after a crash: the log is damaged`, and mostly also `acknowledged write lost` or `a write that a client saw is lost`.

**Without the bug, and clean up**

11. Window **A**:

    ```
    git checkout -- .
    ```

    Expected: nothing.

12. Window **A**:

    ```
    scripts/power-loss.sh --runs 2
    ```

    Expected: as in step 3, `power-loss: PASS; output:` at the end.

13. Window **A**:

    ```
    cd -
    ```

    Expected: the path of the repository, for example `~/code/strata`.

14. Window **A**:

    ```
    git worktree remove --force /tmp/strata-bug
    ```

    Expected: nothing.

## Decision (summary)

| # | Decision |
|---|---|
| 1 | Unsynced data survives or not in 512-byte sectors, each on its own; sizes and names too; a sync covers only what was written before it began. At a low rate a sector is torn, or shows a block of a deleted file |
| 2 | One recorded run gives the states for a power failure at every call; all of them up to 8 loose pieces, a fixed set plus random ones above |
| 3 | One simulated disk, in `faults`; `ForgetfulDisk` is replaced |
| 4 | A text history with the start each command belongs to; outcomes OK, REJECTED, UNCERTAIN |
| 5 | The recovered state equals the writes up to P, compared completely; P covers everything anyone was told, or misses at most B under `everysec` |
| 6 | Replies are checked once for a run; a power failure costs one lookup and one comparison |
| 7 | LazyFS by hand in its own container, as a second opinion |

## Consequences

- **Easier:** Sections 8, 10 and 11 get crash points at every disk call for free. A failure can be repeated from its file.
- **Harder:** the journal keeps every byte written, so runs stay small. Two ways to judge a crash remain: exact for simulated ones, with a search for real kills.
- **Given up:** a proof about real drives. Everything rests on the model of section 1.

## Failure modes

| What goes wrong | What happens |
|---|---|
| The model allows less than a real disk | A bug stays hidden. The assumptions are listed in section 1; LazyFS is a second opinion |
| The model allows more than any disk | A correct log is called wrong. None was in the prototype |
| The checker is wrong | Planted bugs and hand-made wrong histories |
| The load leaves little unsynced | A run fails if too few cuts had several loose pieces |
| Random states miss a bug | The seed is new for each run; a found failure becomes a fixed test |

## How it is tested

Sections 6 and 9.

## Where this differs from the plan and earlier ADRs

- **ADR-004, section 8,** says of a record with a right checksum and an impossible time: "No interrupted write looks like that." On a file system that shows old blocks one could (section 1). Resolved in step 7.2: such a record now has a wrong tag, and ADR-004, sections 1 and 8, say so.
- **ADR-004, section 11:** the test disks move from `storage`'s fixtures to `faults`, and `ForgetfulDisk` is replaced.
- **Decision log, step 1.1:** `faults` may now depend on `storage`.
- **Plan, Day 7, "a FileChannel wrapper that drops or tears":** a wrapper of the storage seam that records, and builds the states afterwards.
- **Plan, "LazyFS nightly":** by hand; there is no hosted CI.
- **Plan, UNCERTAIN means "seq assigned":** also "no reply, seq unknown".
- **Plan, "double replay":** in its plain form harmless here; H2 plants the harmful one.
- **B5** has two checks that belong to Sections 8 and 18, so it stays open after this section.

## Decisions on the questions (owner, 2026-12-24)

All seven recommendations were accepted, with the two changes to section 1 named at the top.

| # | Question | Decision |
|---|---|---|
| 1 | Is the model right: 512-byte pieces, every name on its own, but a sector never half written? | **Yes, with torn sectors added** at a low rate. |
| 2 | Old records can come back on unusual Linux settings. Fix it now? | **The case inside one log is fixed now,** with a value for each file in the tag, while the format is unreleased. The general question of old blocks, once log files are deleted and tables exist, stays with Section 8. |
| 3 | Move all test disks to `faults`, and drop `ForgetfulDisk`? | **Yes.** One place, and one idea of what a power failure is. |
| 4 | May CI take up to 30 s longer? | **Yes.** |
| 5 | A Docker image and a container with extra rights for mounting (`SYS_ADMIN`, `/dev/fuse`)? | **Yes,** only when the owner has started Docker, with a name of its own, `--rm` and no network, and never touching another container. |
| 6 | If LazyFS does not run here, may the section still close? | **Yes.** [guarantees.md](../guarantees.md) then says that it was not run. |
| 7 | May guarantees.md claim power loss although no real power was ever cut? | **Yes, from simulation only.** The entry says "simulated" and "if the disk honours fsync". |
