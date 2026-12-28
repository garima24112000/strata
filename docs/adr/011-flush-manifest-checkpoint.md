# ADR-011: Flush, manifest and checkpoint

Purpose: how committed writes move from memory into table files, when a log file may be deleted, and what a start does with tables, manifest and log after any crash.

- Status: Accepted (2026-12-25)
- Date: 2026-12-25
- Step: 8.1 (design), 8.2 (table and manifest files), 8.3 (memtables), 8.4 (flush and start), 8.5 (log deletion), 8.6 (limits and errors), 8.7 (whole-server runs, R8), 8.8 (LazyFS), 8.9 (closing runs). All steps of section 12 are done
- Issues: [B4 (#5)](https://github.com/garima24112000/strata/issues/5). Builds on ADR-002, ADR-003, ADR-004, ADR-005, ADR-009 and ADR-010

## Context

Today the log is the only copy of the data on disk, and nothing in it is ever deleted. This ADR adds sorted table files (SSTables, here "tables"), a manifest that names them, and a checkpoint that says from where the log is still needed.

What earlier decisions fix:

- **ADR-002.** The executor does no disk I/O and never waits. Flushes run on a background pool.
- **ADR-003.** Only committed writes leave the overlay. A failure at F is final until a restart, and the node is then read-only.
- **ADR-004.** Seqs in the log have no gaps. Only the last log file can hold unsynced records. The first failed disk call is final.
- **ADR-005.** After a power failure each unsynced sector and each unsynced change of a name survives or not, on its own.
- **ADR-009.** An expired entry may be dropped only under rule E-5, and the checkpoint must store the highest time.
- **ADR-010.** A list or hash is a header plus one entry for each element. Every element keeps the seq of its write, and the highest seq wins.

| Term | Meaning |
|---|---|
| C, D, F | Commit point, durable point (everything up to D is synced in the log), failure point |
| K | The checkpoint: every write with seq ≤ K is in tables that the durable manifest names |
| P | The last seq a start finds |
| memtable | The changes of one unbroken range of committed seqs, in memory, kept to be written into one table |
| active, frozen | The memtable that commits still go into; one that no longer changes and waits for its flush |
| install | Write a manifest that names new tables and raises K |

Times and sizes below are computed from measurements in the [results log](../../results/results-log.md) unless a line says otherwise. No flush has been measured yet.

## 1. What a flush is

A flush writes one frozen memtable into one new table, installs it, and deletes the log files that are no longer needed.

### What the memtable is in this section

All data also stays in the in-memory map that answers reads today (section 8). The memtable is a second structure beside it: a commit changes both, on the executor. Values are shared, not copied.

| Option | |
|---|---|
| **A hash map by key, sorted by the background thread at the flush** (recommended) | One lookup per changed key on the executor. Nothing reads a memtable in key order: there are no range commands |
| A concurrent skiplist, always sorted (the plan's figure) | Every commit pays for sorting, and nothing uses the order before the flush |
| No memtable: write the whole map at each flush | Every flush would cost as much as all the data, and the executor would have to hold still or copy |

### When a memtable is frozen

After a record has been applied, never inside one, so one record's effects are always in one memtable (ADR-010). Freezing swaps one reference and does not depend on the size.

| Trigger | Value | Why |
|---|---|---|
| Size: what its entries are charged | **64 MiB** | Large enough that tables are not tiny, small enough to hold a few |
| Log: bytes of log since its first record | **256 MiB** | A key that is overwritten a million times never fills a memtable, and its log could never be deleted |
| Time, or an idle server | none | A small unflushed rest costs only a short replay |
| A normal stop | none | A stop has 10 s in all (ADR-002). The next start replays the rest |
| After a start, once | if replay left it above either limit | During replay itself nothing is frozen (section 7) |

The size is a charge for each key and element plus its bytes, as for pending writes. All sizes can be set in code for tests and have no command-line option, like the size of a log file.

**The charge** (measured in step 8.3, `MemtableCharge`), on top of the bytes of keys, fields, values and elements:

| For each | Charge | What it covers |
|---|---|---|
| key | 192 | its place in the map, the key, and a string or a delete marker |
| list or hash | 96 more | its header, and a hash's own map |
| push to a list | 80 | one run: seq, first index, the array of its elements |
| list element | 32 | its reference, and the header and padding of its array |
| hash field, set or removed | 192 | its place in the hash's map, its name, its seq |

- An entry is charged as if nothing else held its arrays. Usually the in-memory map shares them, but after an overwrite, a delete or a pop the memtable is the last one that does.
- So the charge is an upper bound: 12% to 51% above the heap measured for 13 kinds of entry, also for keys chosen so that their hashes collide. `MemtableChargeTest` measures again on every build.
- What is replaced in the same memtable is no longer charged. A run is charged until its memtable is dropped, also when its elements have been popped, because its array stays. So a list used as a queue freezes memtables whose tables will be nearly empty.

### The pool, and how many may wait

- **Two background threads.** Compaction joins this pool in Section 11, and a long merge must not hold up a flush. Nothing below depends on the number.
- **At most 2 frozen memtables** wait or are being flushed. At the highest measured rate (24 MB of log a second) a memtable of 64 MiB takes seconds to fill. Writing and syncing 104 MB took about 34 ms, and encoding it 28 ms (ADR-010). So a healthy disk never reaches the limit.

### At the limit: a gate, like B

**The gate closes when the active memtable is full while 2 frozen ones wait.** The log thread then writes no further record until one is installed.

| Option | |
|---|---|
| **A gate in the log thread, beside the gate for B** (recommended) | Writes stop committing, their credit is not returned, readers stop at 256 MiB. This is the path a stalled disk already takes. Reads go on |
| The executor waits | Forbidden (ADR-002) |
| Let the active memtable grow | No limit on memory, and none on the log |
| An error for each write | Turns a short delay into failures; rejected for B for the same reason |

- **It is not exact.** Records already written when the gate closes are still applied. They hold pending-write credit until then, so the active memtable passes its limit by at most 256 MiB.
- **Memory of memtables:** at most 3 × 64 + 256 = 448 MiB of charge, plus one record. Usually about 64 MiB.
- **Log above K:** at most 3 × 256 + 256 MiB, plus the file K is in: about 1.2 GiB.
- **No deadlock.** The log thread waits for the pool. The pool waits for the disk and, at `everysec`, for D. D is moved by the sync thread, which waits only for the disk. At `always` a committed record is already synced. The pool never waits for the executor.
- **How it works (step 8.6).** The executor does not freeze a full memtable while 2 frozen ones wait. It marks the gate as closed and goes on applying what is already written. The installer opens the gate when it has installed. The next record that commits then freezes the full memtable. A server without writes keeps it as it is.
- **The log thread looks at the gate before each record,** also inside a batch: what it has taken so far is written, synced and reported first. While it waits it holds no lock, so the sync thread, the flushes and `INFO` go on.
- **A failure or a stop opens the gate,** because nothing is installed any more after either. After a failure the log thread writes nothing. At a stop it writes what was accepted before; that is at most the pending-write credit, and it stays in the log for the next start.
- **Seen from outside:** a warning after 2 s of waiting at the gate, again every 10 s, and a line when it is over, as for a stalled disk. `INFO` gains `checkpoint_seq`, `tables`, `table_bytes`, `memtable_bytes`, `frozen_memtables` and `flush_stalled`.

## 2. Which writes a table may hold

**Rule T-1. The writing of a table for seqs a to b begins only when b ≤ D.**

| Level | What a memtable holds | When its flush may begin |
|---|---|---|
| `always` | seqs ≤ C, and C ≤ D | at once |
| `everysec` | seqs ≤ C, and D ≤ C | when a sync has covered b. Freezing asks the sync thread for one at once |
| `none` | there are no memtables, tables or manifest | never |

- **The pending overlay** cannot get in: a memtable is filled when a write commits, never when it executes.
- **Seqs at or past F** cannot get in: C = F − 1 for good, so nothing from F on is ever committed.
- **Writes not yet synced** stay out by T-1. If a sync fails, the acknowledged writes in (D, C] may be lost, and they are in no table.
- **After any failure** no flush starts, and a running one stops before its next step.
- **UNCERTAIN writes that a restart finds in the log** are ordinary writes from then on. The start has made them durable (section 7), so they may be flushed.

*Not chosen:* writing the table early and only installing it after the sync. It saves at most one sync's wait and leaves files that hold writes which may be cut.

### Why the prefix rule (R3) still holds after a power failure

1. The durable manifest names tables that hold exactly seqs 1 to K (section 5). They were synced before it named them.
2. By T-1, K ≤ D. So the log's records up to K were synced too, and an interrupted end of the log is always above K.
3. A log file is deleted only when all its records are ≤ K and the manifest that says so is durable. So the log still holds every record from K + 1 to P.
4. Tables plus those records are the writes 1 to P without a gap. P ≥ D, so R4 holds as before: nothing acknowledged is missing at `always`, and at most B at `everysec`.

This also gives a check that did not exist: **a bad record at seq ≤ K is always damage**, never an interrupted write. ADR-004 could not always tell the two apart at the very end of a log.

## 3. The table format, version 1

### Options

- **One entry per key or element** (recommended), or several elements packed into one. An element with a 10-byte key costs 43 bytes besides its own bytes. Packing
  saves most of that, but one packed entry then holds elements with different seqs, and every merge must split it. Not repeating the key inside a block is a candidate for Section 15.
- **An `EXPIRE` of a string** changes no value. **The entry holds value and expiry together** (recommended): the memtable takes the value from the in-memory map.
  The other way is an entry with only the new expiry, which every read and merge must combine with an older table. The cost: an `EXPIRE` of a large value writes the value once more for each memtable. That size counts towards the 64 MiB. Section 9 must look at this again (section 13).
- **Fixed-width integers**, big-endian, as in the log.

### Layout

```
header | data block, checksum | data block, checksum | ... | index, checksum | footer
```

**Header, 48 bytes:** magic `STRATASS` (8), format version (4), header size (4), log id (8), table number (8), file value (8), reserved (4), CRC32C of the 44 bytes before it (4).

**Data block.** Whole entries, in order, until they have at least 4 KiB without the checksum. An entry of 4 KiB or more has a block of its own: a block that is open is closed before it. An entry is never split.

**Entry:** kind (1), seq (8), key (4-byte length and bytes), then:

| Kind | | Rest |
|---|---|---|
| 1 | string | expiry (8), value (4 + bytes) |
| 2 | delete marker | nothing |
| 3 | list header | generation, head, tail, expiry (8 each) |
| 4 | hash header | generation, field count, expiry (8 each) |
| 5 | list element | generation (8), index (8), element (4 + bytes) |
| 6 | hash field | generation (8), field (4 + bytes), value (4 + bytes) |
| 7 | removed hash field | generation (8), field (4 + bytes) |

"No expiry" is −2^63, as in the log.

**Order** (ADR-010): by key, bytes unsigned. For one key, first its one entry of kind 1 to 4, then its elements by signed index or its fields by name. A table holds each key, index and field at most once, and elements of one generation only.
Every element stands behind the header of its key in the same table, has its generation, and for a list an index in [head, tail) (section 10). A table has at least one entry. The writer and the reader check all of this.

**Index:** for each block its offset (8), its length with checksum (4), and the place of its last entry: kind (1), key, and for an element its generation and index or field. Section 9 searches it. Section 8 reads tables from front to back.
The key is repeated whole, so a table of large keys has an index about as large as its keys.

**Footer, 80 bytes:**

| Field | Bytes |
|---|---|
| index offset, index length with checksum | 8 + 8 |
| filter offset, filter length: 0 until Section 9 adds bloom filters | 8 + 8 |
| number of blocks | 4 |
| number of entries | 8 |
| **min seq, max seq** | 8 + 8 |
| time of the record at max seq | 8 |
| CRC32C | 4 |
| magic `STRATASE` | 8 |

**Min and max seq are the range the table covers,** not the lowest and highest seq found in it. Writes that a later one replaced leave no entry. Without the range nobody could tell a replaced write from a missing one.

**Checksums.** CRC32C over the log id, the file value, the offset of the part in the file, and its bytes. This is used for every block, the index and the footer. A block from another table, another data directory or another place in the file does not pass.

**Name:** `table-<number, 19 digits>.sst`. Numbers only grow; the manifest stores the next one. A start also goes past every number it finds in the directory.

### Is a value for each file needed against old blocks?

This answers the question ADR-005 left for Section 8.

| Where an old block could show up | Can it be taken for real? |
|---|---|
| In a new **log** file | No. The file value in every record's tag (step 7.2) covers log files deleted while the server runs, because each file has its own |
| In a table that was not synced yet | No. Such a table is in no manifest, and nothing reads it |
| In a listed table | Not on a disk that honours fsync: the table was complete and synced before it was listed |
| In `MANIFEST.tmp` | No. It is never read |

So the sync order alone is enough, and **a file value is not needed for correctness. It is included all the same,** in every checksum: it costs 8 bytes for each file and turns a lost or misplaced write of the drive from a silently wrong value into damage that is reported.

**A keyed tag is not needed.** The log needs one because a start searches for records inside values, which clients choose. Nothing searches a table: every block is found through checked offsets.

### Example

A new server executes `SET k v` (1), `RPUSH l a b` (2), `SET x y` (3) and `DEL x` (4). Log id `1122334455667788`, file value `a1b2c3d4e5f60718`. The table has 311 bytes. The checksums are real, from a small program.

```
offset
   0  header   53 54 52 41 54 41 53 53  "STRATASS"
               00 00 00 01              format version 1
               00 00 00 30              header size 48
               11 22 33 44 55 66 77 88  log id
               00 00 00 00 00 00 00 01  table number 1
               a1 b2 c3 d4 e5 f6 07 18  file value
               00 00 00 00  67 ff 44 ea reserved, CRC32C
  48  k        01                       string
               00 00 00 00 00 00 00 01  seq 1
               00 00 00 01  6b          key "k"
               80 00 00 00 00 00 00 00  no expiry
               00 00 00 01  76          value "v"
  75  l        03                       list header
               00 00 00 00 00 00 00 02  seq 2
               00 00 00 01  6c          key "l"
               00 00 00 00 00 00 00 02  generation 2
               00 00 00 00 00 00 00 00  head 0
               00 00 00 00 00 00 00 02  tail 2
               80 00 00 00 00 00 00 00  no expiry
 121  l[0]     05  ..02                 list element, seq 2
               00 00 00 01  6c          key "l"
               ..02  ..00               generation 2, index 0
               00 00 00 01  61          "a"
 156  l[1]     05  ..02  00 00 00 01 6c  ..02  ..01  00 00 00 01 62
 191  x        02                       delete marker: seq 3 left no entry
               00 00 00 00 00 00 00 04  seq 4
               00 00 00 01  78          key "x"
 205           13 bb 02 98              CRC32C of the block
 209  index    00 00 00 00 00 00 00 30  block at offset 48
               00 00 00 a1              161 bytes with its checksum
               02  00 00 00 01  78      its last entry: delete marker, key "x"
 227           c9 5e 76 dd              CRC32C of the index
 231  footer   ..d1  ..16               index at 209, 22 bytes with its checksum
               ..00  ..00               no filter
               00 00 00 01              1 block
               ..05                     5 entries
               ..01  ..04               min seq 1, max seq 4
               00 00 01 9b 51 90 c2 7b  time of seq 4: 1766600000123
               82 a0 06 b0              CRC32C
               53 54 52 41 54 41 53 45  "STRATASE"
```

`..02` stands for an 8-byte integer whose other bytes are 0.

**Versions** follow ADR-004: a newer one is refused, an unknown kind of entry stops the start, and any change of a byte gets a new number once there is a release.

## 4. The manifest

### Options

- **One small file, replaced as a whole** (recommended, the plan's way). It is old or new, never half. 44 bytes for each table.
- **A log of changes to it.** Cheaper with many thousands of tables, but it needs its own rules for a torn end.

### Format, version 1, file `MANIFEST`

| Field | Bytes | Meaning |
|---|---|---|
| magic | 8 | `STRATAMF` |
| format version | 4 | 1 |
| header size | 4 | 72: the fields up to "reserved" |
| edition | 8 | 1 for the first manifest, plus 1 for each one after it |
| log id | 8 | ties it to the log and the tables; never shown (ADR-004) |
| **K** | 8 | the checkpoint |
| time of K | 8 | the time of the record at seq K |
| **clock floor** | 8 | the executor's time may not start below this (section 7) |
| next table number | 8 | |
| number of tables | 4 | |
| reserved | 4 | 0 |
| for each table, by seq | 44 | number, size, min seq, max seq, file value (8 each), CRC32C of its footer (4) |
| CRC32C | 4 | of everything before it |

**Invariant T-2: the ranges of the tables join without a gap, from 1 to K.** A start checks it.

The manifest for the table above, 120 bytes, K = 4, clock floor 1766600000900:

```
  0  53 54 52 41 54 41 4d 46  00 00 00 01  00 00 00 48     magic, version, header size
 16  ..01                     11 22 33 44 55 66 77 88      edition 1, log id
 32  ..04                     00 00 01 9b 51 90 c2 7b      K = 4, its time
 48  00 00 01 9b 51 90 c5 84  ..02                         clock floor, next table number 2
 64  00 00 00 01              00 00 00 00                  1 table, reserved
 72  ..01  00 00 00 00 00 00 01 37                         table 1, 311 bytes
 88  ..01  ..04               a1 b2 c3 d4 e5 f6 07 18      seqs 1 to 4, file value
112  82 a0 06 b0                                           CRC32C of its footer
116  c3 79 8d b7                                           CRC32C
```

**Replacing it:** write `MANIFEST.tmp`, sync it, rename it to `MANIFEST`, sync the directory. One thread at a time.

### What a start does

"Refuse" means as in ADR-004: name the file and the reason, change nothing, exit.

| Found | Action | Why |
|---|---|---|
| No manifest, log starts at seq 1 | K = 0: replay the whole log | A new directory, one from before Section 8, or a crash before the first install |
| No manifest, log starts later | **Refuse** | Log files are deleted only after a manifest is durable, so it was removed |
| A manifest, no log file | **Refuse** | The last log file is never deleted |
| `MANIFEST.tmp` | Delete it, unread | An interrupted replacement. The old manifest still holds |
| A damaged manifest | **Refuse** | It was synced before it got its name, so no crash leaves this. Going on with K = 0 would show old data or none |
| A manifest of a newer version | **Refuse** | |
| A manifest with another log id than the log | **Refuse** | Files of two directories were mixed |
| A listed table that is missing, has another size or file value, or has any bad checksum | **Refuse** | It was synced, with its name, before it was listed. Its log records may be gone |
| A table that is not listed | Delete it, unread | An interrupted flush. Its writes are above K and still in the log |
| Tables, but neither a manifest nor a log file that can be used (added in step 8.4) | **Refuse** | No crash leaves this: a log file is on the disk before the first table is begun. The tables may be all that is left of the data |
| A file with any other name | Leave it alone | Not ours |

Deletions happen only after everything has been read and is good. In this section a start reads every table completely, so all damage is found then.

*Not chosen:* keeping the previous manifest as a spare. Its log files are deleted, so it could not be used safely. *Not chosen:* rebuilding the list from the footers. Section 8's tables would allow it, but after a compaction old and new tables look equally right.

## 5. The checkpoint K

**K is the end of the unbroken range of seqs, from 1, whose memtables are in tables named by the durable manifest.** It is not the highest seq that is on disk.

### Why flushes that finish out of order must not move it too far

`always`. Memtable A holds seqs 1 to 100, B holds 101 to 200. Log file 1 has seqs 1 to 120, log file 2 the rest. A's table is written slowly, B's is done first.

| | K stays at the end of the unbroken range | K = the highest seq that was flushed |
|---|---|---|
| B's table is synced | K = 0 | K = 200, in a durable manifest |
| Log files with all seqs ≤ K | none | file 1 is deleted |
| Power failure now | the log has 1 to 200: everything is there | **seqs 1 to 100 are nowhere.** Acknowledged writes are lost |

Without the deletion it would be wrong as well: a start replays only what is above K, so it would skip 1 to 100.

### Rule T-3: tables are installed in the order of their seqs

| Option | |
|---|---|
| **A finished table waits until all earlier ones are finished, then they are installed together** (recommended) | The manifest never has a gap, so T-2 is a real check, and K is always the last table's max seq. A start never applies an old record over a newer table. A crash costs nothing but the work: the waiting table's writes are still in the log |
| Install each table at once, and keep K behind the gap | Allowed by the plan and B4. The manifest then names tables above K, and replay runs old records over newer data: an `Expire` or a push can meet an entry it does not fit. The only gain is that a memtable is freed sooner |

The waiting table still counts as one of the 2 frozen memtables. No thread waits with it: whichever thread finishes the missing table installs all that are ready, in one manifest.

## 6. The sync order

0. Freeze the memtable. Wait until D has reached its last seq (T-1).
1. Create the table under its final name and write all of it.
2. Sync the table.
3. Sync the directory: the table's name is safe.
4. When every earlier table has got this far: create `MANIFEST.tmp` and write the new manifest.
5. Sync `MANIFEST.tmp`.
6. Rename it to `MANIFEST`.
7. Sync the directory. **From here on K counts.** The memtable is dropped.
8. Delete the log files whose highest seq is ≤ K, oldest first.
9. Sync the directory.

- **Step 3 is needed although step 7 syncs the same directory.** Between 6 and 7 the new name of the manifest may survive while the table's name does not. The start would then refuse.
- **Step 8, which files:** a log file may go if the file after it starts at K + 1 or earlier, and only once that next file is completely created, directory sync included. So the last file is never deleted, and an unfinished last file always has its predecessor.

### Who does what (step 8.4)

- **The flusher** has the two background threads and a queue of the frozen memtables in the order of their seqs. The executor adds a memtable and never looks at it again. A memtable leaves the queue, and so the heap, when it is installed.
- **Taking one.** A thread takes the oldest memtable that no other thread has, if D has reached its last seq. At `always` that holds for every committed write, so nothing is asked. At `everysec` the commit stage tells the flusher each new D, and a freeze asks the sync thread for a sync if D is behind. The table's number is given out here, so numbers follow seqs.
- **Installing.** The thread that finishes a table marks it. If the oldest memtable in the queue has its table and nobody is installing, this thread installs all from the oldest one up to the first without a table, in one manifest, and looks again afterwards.
- **Locks.** The commit stage calls the flusher with its own lock held, never the other way round. No lock is held during a disk call.
- **Stopping,** after a failure or for a shutdown: nothing new is taken, and a running flush ends before step 1, 2, 3 or 4. **Steps 4 to 7 count as one step here** and run to their end: the table is complete and synced, so installing it is right also after the log has failed.
- **Deleting log files (step 8.5).** The thread that has installed does steps 8 and 9 too, before anybody else may install. So there is one deletion at a time, always behind a manifest that is safe.
- **Which files.** The log keeps a list of its finished files, each with its last seq. A file gets on the list only when the next one is completely created, directory sync included. So the last file is never on it, and "last seq ≤ K" is the whole rule.
- **After any failure nothing is deleted.** Before each file the thread looks whether the flusher has stopped or the log has failed. If the failure comes in the middle, the files that are left stay for the next start.
- **One guard for the directory (step 8.5).** The log thread and the flushes sync the same directory. A failed sync of one can make the next one of the other report success wrongly, before the failure has been reported. So these syncs run one after the other, and after the first failure every later sync and every deletion is refused, whoever asks.

### A crash between any two steps

"Old" is the manifest before this flush, or none. The flush would raise K from K₀ to K₁. In every row P is the same as without a flush.

| Crash | `kill -9`: on disk | Power failure: on disk | What recovery does |
|---|---|---|---|
| 0–1, before the table | old manifest, whole log | the same | Replays above K₀ |
| in 1, and 1–2 | part or all of the table, unlisted | the table missing, short, torn, or with old blocks | Deletes the table unread; replays above K₀ |
| 2–3 | the whole table, unlisted | the whole table, or no name for it | the same |
| 3–4, also while waiting for an earlier flush | the whole table, unlisted | the same | the same |
| in 4, and 4–5 | the table; part or all of `MANIFEST.tmp` | the table; `MANIFEST.tmp` missing, torn or whole | Deletes both unread; replays above K₀ |
| 5–6 | the table; whole `MANIFEST.tmp` | the same, or no name for the temporary file | the same |
| 6–7 | **new manifest, visible but not yet safe**; whole log | old **or** new manifest, each whole; the table is there in both cases; whole log | Old: as above. New: loads the tables, skips records ≤ K₁, replays the rest. **Writes the manifest again before it deletes anything** |
| 7–8 | new manifest, whole log | the same | Loads the tables, replays above K₁, deletes the leftover log files |
| in 8, and 8–9 | new manifest; the oldest log files are gone | new manifest; **any** of the deleted files may be back, also with gaps between them | The same. Files wholly ≤ K₁ are not read, so gaps among them do not matter |
| after 9 | new manifest, short log | the same | Loads the tables, replays above K₁ |

**The row 6–7 has a trap.** After a `kill -9` the start sees the new manifest, although no sync has made its name safe. If it deleted log files because of it, and the power then failed, the old manifest could come back without the log it needs. So a start always replaces the manifest once more, with all syncs, before it deletes a log file. ADR-004 rewrites the last log file at every start for the same reason.

**When the second replacement is really needed (found in step 8.5).** The rewriting of the last log file syncs the directory too, before anything is deleted. So after a plain `kill -9` that sync alone would make the manifest's name safe. It does not help if the sync of step 7 had **failed**: then no later sync says anything about that name, and only a new rename puts it right. The replacement stays, and its test makes the sync fail.

## 7. Recovery

This replaces ADR-004, section 8, steps 2 to 6. Nothing on the disk is changed before step 6.

1. **Lock** the directory.
2. **Read the manifest** and check it (section 4). Without one, K = 0.
3. **Choose the log files.** Leave out an unfinished last file (ADR-004). The **chain** begins with the last file whose first seq is ≤ K + 1. Files before it are leftovers and are not read. If there is no such file, refuse: records are missing.
4. **Load the tables,** newest first, one open file at a time. For each key the first entry found decides: string, deleted, or a header. For a list or hash, older tables only add elements of that generation that are still missing. At the end every index in [head, tail) must be filled and every field count must fit, otherwise refuse.
5. **Read the chain.** Every record is checked as today. Seq ≤ K: not applied, but the record at K must have the manifest's time of K. When the chain's first file starts at K + 1, the record at K is not in the log, and the check is the first file's time floor against the manifest's time of K instead. Seq > K: applied to the store and to one memtable. **The log must reach K,** and a bad record at or below K is damage.
6. **Delete** `MANIFEST.tmp`, leftover copies of a log file (`wal-*.log.tmp`) and an unfinished last log file.
7. **Replace the manifest,** if there is one, with the same K, times and tables, the next edition, and a next table number above every number found; sync as in section 6.
8. **Rewrite the last log file** (ADR-004, step 5).
9. **Delete** leftover log files and unlisted tables; sync the directory.
10. **Start** with last seq P. The clock starts at the highest of the manifest's clock floor, its time of K, and the last record's time.

- **Why newest first is enough.** L-6 says that seqs are compared, never places. T-2 and the check that every entry's seq lies in its table's range make both orders the same, so one check for each table replaces one for each element.
- **An unfinished last file in step 3** (step 8.4). An empty last file whose name says K + 1 is compared with K, the time of K and the manifest's log id. If its header does not fit, it is left out before the chain is chosen, so its predecessor, which holds K, is read.
- **Leftover log files are never read,** so what is in them does not matter, nor which of them came back. Before step 9 the start looks only at their names. An unfinished last file and `wal-*.log.tmp` are removed as before; neither ever held a record that counts.
- **During replay no memtable is frozen.** One memtable holds each key once, so it stays small beside the data itself. Frozen ones would pile up, because no flush may write before step 6.
- **Existing directories** from Sections 6 and 7 can be used as they are. The log format does not change.

### Why no record is applied twice

- A write is either in the tables (≤ K) or replayed (> K). One comparison with one number decides, and the manifest changes K and the list of tables in one step.
- **A crash while log files are deleted** changes neither K nor the tables. It only changes how many leftover files there are, and those are not read. The chain's first file can hold records ≤ K; they are skipped.
- **By (key, seq).** If a record ≤ K were applied all the same, it would meet an entry with a higher seq, or a list of another generation, and could undo it or stop the start. Replay must never depend on that being harmless.

### What changes in ADR-004's rules

| Rule today | With tables |
|---|---|
| The first log file starts at seq 1 | The chain's first file starts at K + 1 or earlier |
| Each file starts where the one before it ends | The same, inside the chain |
| A file's time floor equals the last time before it | The same. For the chain's first file it is not above the time of K, and equal to it if the file starts at K + 1 |
| An empty last file with a wrong header is unfinished | The same. If nothing precedes it in the chain it is compared with K + 1 and the time of K |
| The last file is rewritten at every start | **Stays**, also if all its records are ≤ K: new records follow in it |
| Deleting oldest first leaves no gap | **Not true** on ADR-005's disk (section 6). The chain rule replaces it |

### The clock floor

A flush may turn an expired entry into a delete marker (E-5). If no record follows the memtable, E-5 compares the expiry with the executor's time at the freeze. That is safe only if no later record can have an earlier time, **also after a restart with an earlier clock**. The time of the last record does not ensure that:

| Time | |
|---|---|
| 1000 | `SET k v PX 5` is seq 9, the last write. It expires after 1005 |
| 1010 | The memtable is frozen. 1005 < 1010, so the table gets a delete marker |
| | Restart. The clock says 1003, and the last record's time is 1000. By that clock `k` is live, but it is gone |

So each frozen memtable keeps the time it compared with: the time of the first pending record if there is one, otherwise the executor's time. The manifest stores the highest of these as the clock floor. ADR-009 asks only for the highest record time.

## 8. Reads in this section

| Option | Memory | `DBSIZE` | |
|---|---|---|---|
| **A. All data stays in the in-memory map. Tables are read only at a start** (recommended) | All data must fit the heap, as today, plus the memtables | Exact, as today | Reads do not change. Flush, manifest and recovery can be tested alone, against a map that is known to be right |
| B. Drop flushed data and read tables on the executor | Bounded | Needs a rule | Forbidden: the executor does no disk I/O |
| C. Drop flushed data and read tables on a read pool | Bounded | Needs a rule | This is Section 9: pinned versions, replies that wait for the disk, a cache, and a rule for writes that need data from the disk. All of it would be in doubt together with the flush |

- **The memtable is dropped after its install** (step 7). The data itself stays in the map until Section 9.
- **What Section 8 gives:** a short log and a bounded replay. **What it does not give:** less memory, or a faster start for much data. A start reads every table.
- **The cost:** each commit also changes the memtable, on the executor. Measured in step 8.3 ([results log](../../results/results-log.md), 2026-12-26, e3b6b8a), on battery power with a browser open:
  - The executor alone, without network and log: 20% and 21% less throughput for `SET`, 13% for `HSET`, none for `RPUSH`. Most of these runs were disturbed, but three sessions agree.
  - The whole server at `everysec` with pipelined clients: 5.1% less for `SET`, 4.3% for `RPUSH`, 8.7% for `HSET`. All are under ADR-001's 10%.
  - **The design stays** (owner, 2026-12-26): a hash map beside the in-memory map. `HSET` is close to the limit and is measured again in step 8.9.
  - A candidate for Section 15, because of the executor's share: the executor only appends each change to a list, and the background thread sorts it, instead of a second map.
  - Heap added for each entry: about 73 bytes for a string, 65 for one more list element or hash field.

### `DBSIZE`

**Moved to Section 9's design, with a reason.** The question was how to count once finding out whether a key exists can take a disk read. In option A it never does, so the count stays exact and free. A decision now would have to guess what such a lookup costs. That depends on Section 9's bloom filters and on its rule for writes that need data from disk (`SET NX`, `INCR`), which faces the same lookup.

## 9. Errors

**One rule: the first failed call of a flush, an install or a deletion is final, as in the log.** Nothing is tried again. The background thread reports it to the commit stage, as the sync thread does today.

| | |
|---|---|
| F | C + 1, under the lock that already orders reports |
| `-UNCERTAIN` | Every write executed and not yet reported as committed, and every reply that depends on one (B2) |
| Acknowledged writes | Not affected: they are in the log. At `everysec` those in (D, C] get one last ordinary sync, because the log itself has not failed |
| Afterwards | Read-only until a restart. No flush, install or deletion begins |

| What fails | On disk | After a restart |
|---|---|---|
| Creating or writing a table; disk full | part of a table, unlisted | Deleted; the log has everything |
| Syncing a table, or the directory after it | a table that may be bad, unlisted | the same |
| Writing or syncing `MANIFEST.tmp` | old manifest | the same |
| The rename | old manifest, or the new one | Both are right (row 6–7) |
| Syncing the directory after the rename | new manifest visible, perhaps not safe | Written again at the start, before any deletion |
| Deleting a log file, or the sync after it | leftover log files | Deleted at the start |

**Options for a failed flush**

1. **Read-only at once** (recommended). One rule for every disk error, and the plan's.
2. **Try again with a new file.** Possible for a full disk, because the log still has the data. But a second rule beside "never retry" is easy to get wrong, and a disk that fails one write is likely to fail the log next.
3. **Go on without flushing until the gate closes.** The server would seem healthy for a while and then stop.

**A failed deletion loses nothing,** and could be only a warning. It is final too: a failed directory sync may be followed by one that wrongly reports success, and the next log file's name would depend on that.

**A full disk.** The flush fails and the node is read-only. A start needs room for a copy of the last log file and a manifest, and says so if there is none. If the next flush fails again, the node is read-only again; reads work.

### What becomes of the 8 GiB cap

The gate keeps the log above K near 1.2 GiB, so the cap no longer has a use for the log. But **until compaction exists (Section 11), nothing deletes a table.** Overwriting the same keys for hours would fill the disk with tables, as it did with log.

**Recommended:** the cap stays at 8 GiB and counts log files and tables together. The option is renamed from `--max-log-bytes` to `--max-disk-bytes`; nothing has been released. At the cap the server is read-only and stays so after a restart, as today, with a warning at half. The log thread checks it before each write. Flushes under way may pass it by the size of their tables. Section 11 decides again.

**What is counted (step 8.6):** all log files, and every table that has been written, also one that is not installed yet. The manifest is left out: it takes some dozens of bytes for each table.

**After a restart at the cap** the first write fails again. There is one exception. If the replay left a memtable above a limit, the start flushes it, and the log files that this deletes can bring the total below the cap. Then writes are accepted again, because there is room.

**Exactly (step 8.7):**

- The limit is checked before each write, against what is on the disk at that moment. The start does not wait for its flush.
- **The first write comes after the log files are deleted:** it is accepted, if it fits below the limit by then. (A write that is small enough for the space that was left is accepted in any case.)
- **It comes earlier:** it fails with `-UNCERTAIN`, the server is read-only, and the failure stops the flush (first rule of this section). The next start is at the same place as this one. So a client that writes at once after every start can keep the server read-only for good, although a flush would make room.
- **What to do:** start the server, keep writers away until `log_bytes` + `table_bytes` in `INFO` are below the limit, then let them write. Or start with a higher `--max-disk-bytes`.
- **If no memtable is above a limit after the replay,** nothing is flushed and nothing changes: read-only again with the first write that does not fit.
- Tests: `FlushGateTest.aRestartAtTheLimitCanMakeRoom`, `aWriteTooEarlyAfterARestartAtTheLimitFails`, `logAndTablesTogetherReachTheLimit`.


### A normal stop during a flush (step 8.6)

- The flush ends before its next step (section 6), and the stop waits for that within its limit of 8 s. What is not installed stays in the log, and the next start removes the unlisted table.
- A call that never returns does not hold up the stop: it ends at the limit, with a warning, and the end of the process frees the directory. Every accepted write had already been written and reported, so no client is told `-UNCERTAIN` because of a flush.

## 10. Lists and hashes

**Where each element's seq lives** (left open in step 5.3):

| Place | How |
|---|---|
| The in-memory map | nowhere, as today: commits apply in order, so the newest element is the one in place |
| The memtable | a list keeps the header and one **run** for each push: seq, first index, and the push's own array of elements. The runs are linked from the newest to the oldest, so where two hold the same index, the first one found counts. A hash keeps its header and a map from field to (seq, value or "removed"). So a push of 1,000 elements stores one seq |
| The table | in every entry |

**What a flush writes for a list or hash**

- Its newest header, if any write touched it, also if only elements changed.
- For each index in [head, tail) that this memtable wrote: the element from the run with the highest seq (L-6, L-7). Elements outside the range are left out: this header hides them wherever this table counts.
- For each changed field its newest state. A removed field needs its marker (kind 7), or an older table would bring it back.
- Nothing of an older generation. After a `Delete` or a `SET` only the marker or the string.
- An expired entry that E-5 allows to drop becomes a delete marker, never nothing: an older table may hold an older version of the key. Its elements are left out.

**What keeps header and elements in step**

1. A record is applied to a memtable as a whole, and a memtable goes into one table as a whole.
2. A table counts only through the manifest, so header and elements appear together or not at all.
3. K falls between two records, so replay never begins inside one.
4. The start checks it: no hole in a list, no wrong count in a hash.

**Active expiry** removes entries from the in-memory map only. The memtable and the tables keep the entry with its expiry, which hides older versions, so the removal needs no marker of its own.

## 11. Tests and planted bugs

**Crash points.** The simulated disk makes one at every call. `FlushScenariosTest` runs a small flush with several log files and tries **all** states of section 6's table: `kill -9` at every call, a power failure at every call, and a `kill -9`, a start, and then a power failure at every call of that start.

| Kind | What |
|---|---|
| Format | Encode and decode (property); every changed byte is found; the example of section 3 byte for byte; a block of another table or place is refused |
| Order | Flushes held by `GatedDisk` finish in every order; K and the list are checked after each |
| Oracle | In step 8.4 no log file was deleted, and every recovered state was compared with a full replay of the log from seq 1. From step 8.5 on it is compared with the history of the clients' writes, run once more on a server without a disk |
| Real disk | `RealDiskFlushTest`: small memtables in a real directory, writes of every type, several restarts; each reply is compared with a server that has no disk |
| Applied once | The seqs given to the store are counted: each of K + 1 to P exactly once, none ≤ K, after a crash at every call of steps 8 and 9 |
| Model | `FlushProperties`: random commands of all types, expiry, freezes, flushes finishing in random order, crashes and starts, over few keys |
| Named by earlier ADRs | `FlushExpiryTest` and `FlushIndexReuseTest` with the cases of ADR-009, section 3a, and ADR-010, section 1 |
| Errors | `FailingDisk` fails each call of a flush once, at both levels |
| Whole server | `PowerLossTest`, `PowerLossRestartTest` and `CrashHarnessTest` with memtables of a few hundred bytes, so that every run has many flushes |

**The history checker.** A flush must change nothing a client can see, so R1 to R7 stay as they are. Two additions:

- **R8, a check of the files:** at each power failure the tables of the manifest, read *without the log*, must equal the state after exactly the writes 1 to K, computed from the clients' commands. Entries that had expired by the clock floor may be missing. And K ≤ D. This finds a wrong table even while the log would still hide it.
- The history's end line gains K.

**As built (step 8.7):**

- **R8 compares K with two other seqs** instead of D, which the disk's record does not say exactly. K is at most the last seq that was reported as committed, because a memtable takes a write only then. And K is at most the last seq the start finds, in every state, also in the one where nothing unsynced was kept. There the log ends at D, so K ≤ D follows.
- **The tables are read by the code of the start,** and the check stops before the log is read. What is allowed to be missing is what had expired by the manifest's own clock floor, not by the later time at which the start begins.
- **States in which a drive destroyed synced bytes** are judged by R8 only if the server starts.
- **In a history file** the end line has one more field, `tables-through K`. It is left out if there were no tables, so older files can still be read. The next start may not go on from a seq below it.
- **After a real `kill -9`** the tables are read from a copy of the directory, before the next start changes anything.
- **Deleted log files are kept aside.** The crash harness needs the time of every write, and takes it from the log. Its server gives each log file a second name in another directory before it deletes it. So the harness still reads the whole log from seq 1, and does not have to believe the tables.

### Planted bugs

| Bug | What the patch does | Must be caught by | Step |
|---|---|---|---|
| **M1** | K past an unflushed range: a finished table is installed without waiting for earlier ones | `FlushOrderTest.kNeverPassesAnUnflushedRange` | 8.4 |
| **M2** | Replay applies a record twice: records ≤ K in the chain are applied too | `CheckpointRecoveryTest.noRecordIsAppliedTwiceAfterACrashDuringLogDeletion` | 8.5 |
| **M3** | Log files are deleted before the manifest is durable (before step 7) | `FlushScenariosTest.aPowerFailureAtEveryStepLosesNothing` | 8.5 |
| **M4** | The manifest is renamed before its sync | `ManifestTest.aPowerFailureLeavesTheOldOrTheNewOne` | 8.2 |
| **M5** | The table is not synced before the manifest names it | `FlushScenariosTest.aPowerFailureAtEveryStepStarts` | 8.4 |
| **M6** | The directory is not synced after the rename | `FlushScenariosTest.aPowerFailureAtEveryStepLosesNothing` | 8.5 |
| **M7** | The directory is not synced after the table is written (step 3) | `FlushScenariosTest.aPowerFailureAtEveryStepStarts` | 8.4 |
| **M8** | A flush holds a write past F: the memtable is filled at execution, not at the commit | `FlushFailureTest.noTableHoldsAWriteFromFOn` | 8.4 |
| **M9** | At `everysec` a flush does not wait for D | `FlushOrderTest.noTableIsBegunBeforeItsWritesAreSynced` | 8.4 |
| **M10** | A start deletes log files without writing the manifest again | `FlushScenariosTest.aKillAfterTheRenameThenAPowerFailure` | 8.5 |
| **M11** | The chain begins at the first log file found | `CheckpointRecoveryTest.aGapAmongDeletedLogFilesIsNotDamage` | 8.5 |
| **M12** | A log file is deleted when its *first* seq is ≤ K | `LogDeletionTest.aFileWithARecordAboveKStays` | 8.5 |
| **M13** | An unlisted table is loaded | `CheckpointRecoveryTest.aTableThatIsNotListedIsRemovedUnread` | 8.4 |
| **M14** | A damaged manifest counts as none | `ManifestTest.aDamagedManifestStopsTheStart` | 8.2 |
| **M15** | The file value is not in the checksums | `TableFormatTest.aBlockOfAnotherTableIsDamage` | 8.2 |
| **M16** | A start ignores the manifest's times, so with every record flushed the clock starts too early | `FlushExpiryTest.checkpointStoresTheHighestTime` | 8.4 |
| **M17** | The clock floor is only the time of K | `FlushExpiryTest.aDroppedKeyStaysExpiredWhenTheClockGoesBack` | 8.4 |
| **M18** | A flush drops expired entries by the clock, not by E-5 | `FlushExpiryTest.flushKeepsAnExpiredEntryAPendingRecordMayNeed` | 8.4 |
| **M19** | An expired entry leaves no delete marker | `FlushExpiryTest.flushTombstonesAnExpiredEntryAboveAnOlderVersion` | 8.4 |
| **M20** | A reused index is resolved by the oldest entry | `FlushIndexReuseTest.theNewestEntryAtAReusedIndexWins` | 8.4 |
| **M21** | A removed field leaves no marker | `MemtableTest.aRemovedFieldStaysRemovedAboveAnOlderTable` | 8.3 |
| **M22** | An `EXPIRE` of a string from an older table is not in the memtable | `MemtableTest.anExpiryOfAnOlderStringKeepsItsValue` | 8.3 |
| **M23** | A failed flush is only logged | `FlushFailureTest.aFailedFlushMakesTheNodeReadOnly` | 8.6 |
| **M24** | The gate does not look at the waiting memtables | `FlushGateTest.writesWaitWhileTooManyMemtablesWait` | 8.6 |

M1, M3, M5, M8 and M10 are planted again in step 8.7 and must then be caught through what clients were told, or by R8. Their second rows in `bugs.tsv` are M1R, M3R, M5R, M8R and M10R. M10 needs more than a kill between the rename and its sync: the start syncs the directory for the last log file before it deletes any, and that makes the name safe too. Only if the sync behind the rename had *failed* does it not. So M10R's test lets that sync fail.

## 12. Build split

Each step also brings its crash points, its planted bugs and its part of the documents.

| Step | What | Done when |
|---|---|---|
| **8.2** Files | In `storage`: writing and reading a table, the manifest and its replacement. The server does not use them yet | Every changed byte of both files is found, and a power failure at every call of a replacement leaves the old or the new manifest |
| **8.3** Memtables | In `engine`: the active memtable beside the map, freezing, the charge. No disk | For random commands, the memtables merged newest first equal the in-memory map; the cost on the executor and the heap for each entry are in the results log |
| **8.4** Flush and start | The pool, T-1 to T-3, steps 0 to 7, the start from tables and log, which already reads only the chain. **No log file is deleted** | After a crash of both types at every call the state equals a full replay of the log from seq 1, with flushes finishing in every order |
| **8.5** Log deletion | Steps 8 and 9, gaps in front of the chain, the start's own deletions | The crash table passes in all states, and each seq above K is applied exactly once after a crash at every call of the deletion |
| **8.6** Limits and errors | The gate, the cap on log and tables, every disk error, `INFO`, a stop during a flush | Each call of a flush fails once at both levels: no success is wrongly reported, and the restart is right |
| **8.7** Whole server | Small memtables in the power-loss runs and the crash harness; R8; model-based runs with flushes | `power-loss.sh` and `crash.sh` pass at both levels with many flushes in every run, and all planted bugs are caught |
| **8.8** LazyFS | `scripts/lazyfs.sh` with small memtables. **Runs only when the owner has started Docker** | 100 cycles at each level pass, and the run with a missing sync fails; or guarantees.md says that it was not run |
| **8.9** Closing | Flush time, start time, cost against Section 7; guarantees.md, compatibility.md, README, section summary, manual test; B4's checks | 1,000 runs and cycles at each level, `planted.sh`, `compat.sh` and `clients.sh --upstream` pass |

LazyFS can check steps 2 and 5 of the sync order. It cannot check the directory syncs of steps 3, 7 and 9, because it passes changes of names straight to the disk below (ADR-005, section 7).

**As run (step 8.8).** 100 cycles at each level pass. A missing sync of the log (H1) and of a table (M5, step 2) are found. Few kills come between the writing and the sync of a table or a manifest: 2 of 100 at `always`, none at `everysec`. So step 5, the sync of the manifest, is hardly tested there and rests on the simulated disk (M4).

## 13. Open questions

| # | Question | Settled in |
|---|---|---|
| 1 | What an entry in a memtable is charged, and whether the second structure slows the executor by 10% or more (ADR-001's limit for a real difference) | The charge: settled in step 8.3 (section 1). The executor: settled in step 8.3 (section 8), the design stays. `HSET` for the whole server was -8.7% (e3b6b8a), under the limit but close to it. Step 8.9 could not repeat it, because the machine was not quiet; it stays open |
| 2 | Are 64 MiB, 256 MiB, 2 waiting memtables and 2 threads right? They are computed, not measured | Settled in step 8.9: they stay (below) |
| 3 | How long does a start take with many tables, up to the cap? | Measured in step 8.9: up to 77 s (below) |
| 4 | Does LazyFS run here at all? | Settled in step 8.8: yes (ADR-005, section 7) |
| 5 | How `DBSIZE` counts when a lookup can be a disk read | Section 9's design |
| 6 | Where the value comes from when an `EXPIRE` changes a string that is only on disk: read it for the memtable, or store the expiry alone | Section 9's design |
| 7 | The block size, and the bloom filter's format | Section 9's design |
| 8 | What limits the disk once compaction exists | Section 11's design |

### As built (step 8.9)

**The flush limits stay as they are** ([results log](../../results/results-log.md), 2026-12-27, 9ce7483). The server was filled as fast as `redis-benchmark` can, with large and tiny values and with one key overwritten.

- **64 MiB and 2 waiting:** at most one memtable was waiting in every sample, the gate never closed, and the charge stayed at or under 122 MiB. So the disk keeps up, and the limits are a reserve for a slower one.
- **256 MiB of log:** it is what freezes a memtable when few keys are overwritten. The log then stayed under 260 MiB.
- **2 threads:** one would have been enough for flushes. The second is there for compaction (Section 11).
- **What this does not show:** a slow disk. There the gate was only tried with writes that are slowed on purpose (`RealGateTest`).
- **A side effect:** with tiny values most of the charge is overhead, so 64 MiB make a table of only about 14 MB, and 8 GiB hold about 600 of them.

**A start reads every table, and that takes long when the disk is full:** 15 to 20 s with 146 tables of 1,000-byte values, 71 to 77 s with 606 tables of 3-byte values, both at the limit of 8 GiB. With 1,000 tables and a higher limit it was 107 to 112 s. Most of the
entries read are old versions of a few keys. The heap follows the live data, not the number of tables: at most 2.2 GiB were in use for about 1 GB of values, and 1.1 GiB for a million tiny ones, with 100 tables as with 1,000. Merging tables (Section 11) and a start that does not read them all (Section 9) are the answer; no limit here changes for it.

## Decision (summary)

| # | Recommendation |
|---|---|
| 1 | A memtable is a hash map of changes beside the in-memory map; frozen at 64 MiB or 256 MiB of log; 2 may wait, then a gate in the log thread stops writes |
| 2 | A table is begun only when all its writes are synced in the log |
| 3 | One entry for each key or element with its seq; the range of seqs in the footer; a file value in every checksum, as detection only; no keyed tag |
| 4 | One manifest, replaced as a whole; damage or a missing listed table stops the start; unlisted tables are deleted |
| 5 | Tables are installed in seq order, so K is always the end of an unbroken range |
| 6 | Nine steps; log files go last. A start replaces the manifest again before it deletes anything |
| 7 | Replay begins above K; leftover log files are not read, so gaps among them do not matter; the manifest stores a clock floor |
| 8 | All data stays in memory until Section 9; `DBSIZE` moves there |
| 9 | Any failed call of a flush makes the node read-only; the 8 GiB cap counts log and tables |
| 10 | One seq for each push in the memtable, one for each entry in the table |

## Consequences

- **Easier:** the log stays short, replay is bounded, and Section 9 gets tables whose content is already proven right.
- **Harder:** two structures in memory for each commit; three kinds of files that must agree at every start.
- **Given up for now:** less memory, less disk space for overwritten data, and a start that does not read everything.

## Failure modes

| What goes wrong | What happens |
|---|---|
| A crash at any step of a flush | Section 6: the old or the new state, never a mixture |
| A flush is slower than the writes | The gate closes, writes wait, reads go on |
| One flush hangs | Later ones wait to be installed, K stands still, then the gate closes. A warning after 2 s |
| Any disk error during a flush | Read-only until a restart; nothing acknowledged is lost |
| A listed table or the manifest is damaged | The server refuses to start |
| A bug writes a wrong table and its log is deleted | The data is lost. R8 and the full replay of step 8.4 exist to find this before a release |
| The clock is earlier after a restart | Time starts at the clock floor |
| Many overwrites | Tables pile up until the cap, then read-only |

## How it is tested

Section 11.

## Conflicts and differences

All are settled as written here, by the acceptance of this ADR. The other ADRs are amended in the step that builds each change: 1, 2, 4 and 5 in step 8.4.

**Between accepted ADRs**

1. **ADR-004, section 2, against ADR-005, section 1.** ADR-004 says that deleting the oldest files first "leaves a run of files without a gap". On ADR-005's disk each deletion survives on its own. Tried in step 8.1 on the simulated disk: of six log files, five deleted with one directory sync after them, the first and the last can be left alone. Section 7's chain rule accepts such gaps.
2. **ADR-009, sections 1 and 3a.** The highest record time is not enough as a clock floor (section 7).

**Between this ADR and accepted ADRs**

3. **ADR-010, section 1,** asks for a test "also with S3 installed before S2". With T-3 that cannot happen. The test would let the *flushes* finish in that order instead.
4. **ADR-004, section 9,** expects that data no longer has to fit the heap after Section 8. With option A it still has to, until Section 9.
5. **ADR-004's status line** said that the checkpoint is added there. It is here; ADR-004 refers to it since step 8.4.
6. **ADR-005, section 9:** "'flush' and 'compaction' as cuts, not as rules". They stay cuts; R8 is an additional check of the files.
7. **`--max-log-bytes`** (ADR-004, section 9) gets a new name and counts tables too.

**Between this ADR and the plan**

8. **The memtable** is a skiplist in the plan's figure and test table; here a hash map that is sorted at the flush.
9. **Flushes out of order:** the plan lets K stay behind a gap. Here they finish in any order but are installed in order. The plan's check holds in both.
10. **Day 10** injects disk errors into flushes and manifest updates. The first round comes in step 8.6, because every new persistence step needs it. Section 10 adds random places and long runs.
