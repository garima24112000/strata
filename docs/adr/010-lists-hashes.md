# ADR-010: Lists, hashes and the storage interface

Purpose: how lists and hashes are held in memory, logged and stored, how they take part in commit
gating and expiry, what `INFO` may say, and what the storage interface must offer before the log
exists.

- Status: Accepted (2026-12-21, approved by the owner with the index-reuse rules added in section 1)
- Date: 2026-12-21
- Step: 5.1 (design); 5.2 (index reuse added, accepted); built in steps 5.2 to 5.5 (section 10); 6.2 (amended by [ADR-004](004-write-ahead-log.md): `INFO`, section 7)
- Issues: none new. Builds on B1 and B2 (ADR-003).

## Context

Section 5 adds `LPUSH`, `RPUSH`, `LPOP`, `RPOP`, `LRANGE`, `LLEN`; `HSET`, `HGET`, `HDEL`, `HGETALL`,
`HLEN`; `WRONGTYPE`; `INFO`; `DBSIZE`; client suites for Jedis and redis-py; and the compatibility
matrix. Until now a value was one byte array, replaced whole by every write. A list or hash is
changed a little at a time and can be very large, so the choices made here decide the log record
(Section 6), flush (Section 8), cache-miss reads (Section 9) and compaction (Section 11).

What earlier ADRs fix:

- **ADR-002.** One executor owns store state and never blocks. Write credit is taken at admission,
  from the request, before the stored value is known.
- **ADR-003.** Every result is the state at its command's position; a reply waits for the highest
  pending seq it read; one command is one seq and one record; a failure discards the overlay.
- **ADR-009.** Every record carries its time; applying a record never reads the clock (E-1); an
  expired entry goes only when no record still to be applied can need it (E-5); array replies are
  streamed.

Redis behaviour below was observed on the installed redis-server 8.12.2 by sending the commands over
a raw socket. Prototype numbers come from stand-alone programs, not Strata code. All are in the
[results log](../../results/results-log.md), 2026-12-21. The machine was loaded, so times are orders
of magnitude; byte counts do not depend on load.

## 1. Storage on disk

### Options

- **A. One record per whole value.** A push writes the whole list again.
- **B. One record per element or field**, with nothing else. A list element is stored under
  (key, index), a hash field under (key, field).
- **C. One record per element or field, under a small header per key** (recommended). The header holds
  the type, a **generation**, the expiry, and `head` and `tail` for a list or the field count for a
  hash. Elements are stored under (key, generation, index) or (key, generation, field).
- **D. Chunks**: as C, with elements grouped, for example 128 to a chunk; a push rewrites one chunk.

### What each costs

Elements are 100 bytes, keys and fields 10 bytes. "Measured" is encoding with CRC32C, writing and
forcing one record to the development Mac's disk, median of 9.

| | A | B | C | D (128 per chunk) |
|---|---|---|---|---|
| Log record of one `LPUSH`, list of 1,000,000 | 104,000,017 B | about 140 B | **180 B** | 13,329 B if the chunk is logged |
| Measured time of that record | 27.5 + 21.7 + 11.9 = 61 ms | as C | 0.007 + 0.016 + 3.0 = **3.0 ms**, nearly all of it the force | 3.0 ms |
| Log record of one `HSET`, hash of 100,000 | 11,800,017 B | about 140 B | **186 B** | not applicable |
| Measured time of that record | 3.7 + 2.2 + 5.7 = 12 ms | as C | **3.0 ms** | |
| `LLEN`, `HLEN` when the value is on disk | read the whole value | count every element | read the header | read the header |
| `DEL` of a 1,000,000-element list | one tombstone | 1,000,000 tombstones, about 30 MB | **one header tombstone, about 30 B** | as C |
| `EXPIRE` of the same list | rewrite the value, or ADR-009's `Expire` | 1,000,000 records | **one header** | as C |
| Replay needs the old value? | no | no | no | yes, if only the element is logged |

B's figures and the tombstone sizes are computed from the format, not measured. At 100 pushes a second to one such list, A
writes 10.4 GB/s to the log and C 18 KB/s.

A also breaks the credit rule: the request is about 130 bytes, but the record is 104 MB, and its size
is known only at execution, when the executor may not wait. ADR-009, section 3a, rejected logging the
full value for `EXPIRE` for this reason.

**Recommended: C.** It has B's small records, and the header turns `DEL`, expiry, `LLEN` and `HLEN`
of any size into one small record or read. D would save per-element key overhead on disk, but how
elements are packed inside an SSTable can be decided in Section 8 without changing the log.

### How C works

**Generation.** The seq of the write that created the value. It is unique, needs no counter, and
replay computes the same one. A key that is deleted and created again gets a new generation, so old
elements can never be mistaken for new ones.

**List indexes** are signed 64-bit and absolute. A new list starts at `head = tail = 0`; `LPUSH` uses
`head − 1` and moves `head` down; `RPUSH` uses `tail` and moves it up. The list is exactly the
indexes in [`head`, `tail`). An element never moves, so a push writes only itself and the header.

**What a log record holds.** One record per command, as today, with these new effects:

| Effect | Holds | Produced by |
|---|---|---|
| `ListWrite(key, header, first, elements)` | the header after the write; the new elements and the index of the first (none for a pop) | `LPUSH`, `RPUSH`, `LPOP`, `RPOP`; `EXPIRE` and `PERSIST` of a list |
| `HashWrite(key, header, puts, removed)` | the header after the write; fields set; fields removed | `HSET`, `HDEL`; `EXPIRE` and `PERSIST` of a hash |
| `Delete(key)` | as today | `DEL`; a pop or `HDEL` that empties the key; `EXPIRE` in the past |
| `Put(key, value, at)` | as today; it replaces a value of any type | `SET`, `MSET`, counters |

Every field is a resulting value ("`head` is now −5"), never a change ("one less"), so applying a
record twice gives the same state. That is what ADR-004's replay by (key, seq) needs. The byte format
is ADR-004's to define.

**Invariants**

- L-1. A header is written in the same record as the elements it makes visible.
- L-2. A list's live elements are exactly the newest entries at indexes in [`head`, `tail`) of the
  header's generation ("newest" is defined in L-6: an index can be written more than once). A popped element needs no tombstone: it is outside the range.
- L-3. A hash's live fields are the newest entries of the header's generation that are not
  tombstones, and the header's count equals their number.
- L-4. A list or hash is never empty: the write that empties it is a `Delete`.
- L-5. Applying a `ListWrite` or `HashWrite` whose generation is neither its own seq nor the
  generation of the entry in place is a bug and stops the server, as for `Expire` (E-1).

**Flush (Section 8)** writes the memtable's headers and elements as separate entries. A record's
effects stay in one memtable, so a header and its elements reach disk in one SSTable. Pushing one
element to a flushed list of a million adds two entries, not a million.

**Compaction (Section 11)** drops an element when the key's newest header *in the SSTables of the
pinned version* is absent, is a tombstone or a string, has another generation, or (for a list) has a
range that excludes the index. That needs one header lookup per key, not per element.

- **It must not use a header that is only in the memtable or the log.** Under `everysec` a committed
  `DEL` can be lost in a power failure. If compaction had already dropped the elements because of it,
  the list would come back with its header and without its elements.
- A header tombstone is dropped under the usual rule: no SSTable outside the compaction may hold an
  older version. Elements still on disk after that have no header, so they stay dead.
- The cost: space from a deleted list is returned by compaction, not by the `DEL`.

### Index reuse

A popped index can be written again in the same generation: `LPOP` moves `head` from 0 to 1, and the
next `LPUSH` writes index 0 again. Two different elements then exist under the same (key, generation,
index), and they may be in different places: the older one in an old SSTable, the newer one in the
memtable or a newer SSTable. L-2 says the newest wins. What that requires:

- L-6. **Every stored element keeps the seq of the write that made it.** Among entries for the same
  (key, generation, index), the one with the highest seq wins. The seqs are compared, never the
  places the entries were found in: with flushes installed out of order, or a log replayed over a
  newer SSTable, the memtable can hold the older entry.
- L-7. **Flush** writes, for each index, the memtable's newest entry with its seq. It does not look
  for older entries at that index in other tables, and does not need to.
- L-8. **Compaction** keeps the entry with the highest seq among those it merges for an index. It may
  drop an older entry only if the newer one is in the same compaction or in another SSTable of the
  pinned version, or if the header rule above drops it. **It must not drop it because of an entry that
  is only in the memtable or the log**, for the same reason as for headers.

A dead element can never come back into range. The record that moves the header over an index also
writes that index (L-1), so the entry it writes has a higher seq than anything left there.

**Timeline, under `everysec`.** `RPUSH l a b` is seq 10: `a` at index 0, `b` at index 1. "`a`@10" is
an element with its seq.

| # | Event | Newest header | Entries at index 0 | `LRANGE l 0 -1` |
|---|---|---|---|---|
| 1 | Seq 10 is flushed to SSTable S1 | [0, 2)@10 in S1 | `a`@10 in S1 | `a b` |
| 2 | `LPOP l` → `a`, seq 11 | [1, 2)@11 in the memtable | `a`@10 in S1 | `b` |
| 3 | Flush: S2 holds only the header | [1, 2)@11 in S2 | `a`@10 in S1 | `b` |
| 4 | `LPUSH l z` → `:2`, seq 12: written to the log, not synced yet | [0, 2)@12 in the memtable | `a`@10 in S1, **`z`@12 in the memtable** | `z b` |
| 5a | Power failure: seq 12 is lost; S1 and S2 remain | [1, 2)@11 in S2 | `a`@10 in S1, outside the range | `b`: `a` stays popped |
| 6a | After recovery, `LPUSH l y` takes seq 12 again | [0, 2)@12 in the memtable | `a`@10 in S1, `y`@12 in the memtable | `y b` |
| 5b | Or no crash: the memtable is flushed to S3 | [0, 2)@12 in S3 | `a`@10 in S1, `z`@12 in S3 | `z b` |
| 6b | S1 and S3 are compacted, without S2 | [0, 2)@12 in the result | only `z`@12 | `z b` |

If the oldest entry won, step 4 would show `a b`: a popped element would be back, and the pushed one
lost.

**The same without the flush in step 3.** The pop (11) and the push (12) are both only in the memtable
and the unsynced log, and S1 is the only SSTable. A compaction that includes S1 must keep `a`@10. The
newest header in an SSTable is [0, 2)@10, and `z`@12 is not in one. A power failure now loses 11 and
12, and the list is `a b` again. Without `a` there would be a hole inside the header's range.

Tests: `ListIndexReuseTest` in step 5.2 (section 10). Sections 8 and 11 must run the timelines above:

| Section | Test | Planted bug it must catch |
|---|---|---|
| 8 (flush) | `FlushIndexReuseTest.theNewestEntryAtAReusedIndexWins` (steps 1 to 4 and 5b, also with S3 installed before S2); `aPowerFailureAfterTheFlushKeepsThePopAndLosesOnlyThePush` (steps 5a and 6a) | T20 in the read path: a reused index resolved by the oldest entry; places compared instead of seqs |
| 11 (compaction) | `CompactionIndexReuseTest.theNewestEntryAtAReusedIndexSurvives` (step 6b, every choice of input tables); `anUnflushedPushDoesNotDropTheOlderElement` (without the flush, then a power failure) | T20 in the merge: the oldest entry kept; an older element dropped because of an entry that is only in the memtable |

**Key order on disk** is key, then header, then (generation, index) or (generation, field), so
`LRANGE` and `HGETALL` read one contiguous range and skip old generations.

### A gap this exposes for Section 9

ADR-003 lets a *read* wait for the disk with its reply slot unfilled. It has no rule for a **write
whose effect depends on something on disk**. `HSET` and `HDEL` need to know which of their fields
exist, because the count is in the record. `INCR`, `SET NX`, `EXPIRE` and `DEL` already have the
same gap. Pushes, and the effect of a pop, need only the header. C keeps the gap as small as an exact
reply allows, but does not close it. Section 9 must decide it before cache-miss reads are built
(question 8).

## 2. In memory

### Committed values

Measured on Java 21 with compressed references. "Structure" excludes the byte arrays of the elements
(32 B for a 10-byte element, 64 B for a field and its value).

| Structure | n | Structure, B per element | Total, B per element |
|---|---|---|---|
| **Array ring** (exact size / doubled to 2^20) | 1,000,000 | **4.3 / 6.3** | 36.3 / 38.3 |
| `ArrayDeque` | 1,000,000 | 6.3 (no access by index) | 38.3 |
| Persistent 32-way vector | 1,000,000 | 4.7 | 36.7 |
| `LinkedList` | 1,000,000 | 24.1 | 56.1 |
| `TreeMap` by index | 1,000,000 | 64.1 | 96.1 |
| **`HashMap<Key, byte[]>`** | 100,000 / 1,000,000 | **77.3 / 66.8** | 141.3 / 130.8 |
| `LinkedHashMap` | 100,000 / 1,000,000 | 85.0 / 74.6 | 149.0 / 138.6 |
| Open-addressed table | 100,000 / 1,000,000 | 62.9 / 29.6 | 126.9 / 93.6 |
| Redis, list / hash (`MEMORY USAGE`) | 1,000,000 | not separated | 12.1 / 50.4 |

- **Lists: an array ring**, written for this, because `ArrayDeque` has no access by index.
- **Hashes: `HashMap<Key, byte[]>`.** An open-addressed table saves 14 to 37 B per field, but loses
  the protection of ADR-003, section 1a, against clients that choose colliding keys. Revisit in
  Section 12, with memory accounting.
- Strata uses about 3 times Redis's memory for small elements. Redis packs them; each of ours is a
  Java array with a 16-byte header. Recorded as a known limit.
- A small value costs more per element: a key with a list of 5 takes 341 B, with a hash of 5 837 B.

The committed map holds a `byte[]`, a list, a hash, or the expiry wrapper around any of them. A list
with an expiry is **one** entry in the volatile set, however long it is.

### The pending log and the overlay

1. **Copy the value on write.** Copying the references of a 1,000,000-element list took 3.0 ms and
   4.2 MB per push. A thousand pending pushes would hold 4 GB. Rejected; planted bug T6.
2. **Persistent structures** that share unchanged parts. The overlay entry stays "the whole resulting
   value" and commit swaps a pointer, but it needs two new structures (a vector that grows at both
   ends and a hash trie), and the log needs the element-level change anyway.
3. **A layer of changes over the committed value** (recommended). It uses the same terms as the log.

The overlay entry of a list holds the latest pending seq, the resulting header, and the pending
pushes as **runs**: one per push command, holding that command's own array of elements.

```
left runs (newest first)  |  window [lo, hi) of the committed list  |  right runs (oldest first)
```

A pop shortens the outermost part. Index lookup goes to a run or to the committed ring. For a hash the
entry holds the header and a map of changed fields, each with its seq and its value or "removed". If
the overlay's generation differs from the committed one, nothing committed is visible through it.

A pending one-element push costs 242 B including its element (measured), whatever the list's length.

**As built** (step 5.2, 10-byte elements; `listMemoryBench`, results log): a list of 1,048,576 elements,
where the ring is full, costs 4.0 B per element besides the elements' own 32 B arrays; a list of
1,000,000 pushed 1,000 at a time 4.6 B. A key with a list of 5 costs 363 B and one with a list of 1
219 B, key and map entry included. A pending one-element push whose reply is still held costs 420 B:
the 242 B above left out the reply's slot and the write's ticket.

**Hashes as built** (step 5.3, 10-byte fields and values; `hashMemoryBench`, results log): 61 to 65 B per field
besides the two 32 B arrays in a large hash, so about 126 to 129 B in all; a key with a hash of 5 takes 819 B, with one
field 315 B; a pending one-field `HSET` with its reply held takes 508 B in the engine alone.

**Commit of seq s** applies the record's effects to the committed value, then removes the overlay's
runs or fields that carry seq s, and the whole overlay entry if its latest seq is s. This extends
ADR-003's rule (section 3) from whole keys to elements. **Failure** drops the overlay, as today; the
committed value was never touched, so there is nothing to undo.

**A fixed charge in the write credit** (step 5.3; ADR-002, section 4). Credit used to count bytes, not
objects. A pending one-byte push took 43 to 50 B of credit and held 581 to 846 B of heap, and a pending one-byte
`SET` 2 to 9 B against 445 to 530 B, so with commits stopped and thousands of connections the
default 4 GiB heap ran out before the 256 MiB of credit did. Now every write also takes, until it commits
or fails:

| Charge | Bytes | Pays for |
|---|---|---|
| Per write | 832 | the record, ticket, reply slot, command, and the connection's share |
| Per key changed | 384 | the effect, the overlay entry, and a pending list or hash |
| Per list element pushed | 48 | its array and its place in the pending run |
| Per hash field set or removed | 192 | its name, its pending change, and the arrays around them |

- **Measured against the charge.** `PendingWriteChargeTest`: live heap per pending write, after a collection,
  with 32 connections of 1,024 unanswered commands each (20 large commands for the rows of 5,000 and more):

  | Write | Heap, threads / event loop | Charged | Least headroom |
  |---|---|---|---|
  | `SET`, distinct 8-byte keys | 704 / 619 B | 1,225 B | 74% |
  | `RPUSH`, distinct keys | 1,016 / 923 B | 1,314 B | 29% |
  | `LPUSH`, distinct keys | 1,005 / 927 B | 1,314 B | 31% |
  | `MSET` of 5,000 pairs | 1,179,552 / 1,150,396 B | 1,965,832 B | 67% |
  | `LPUSH` of 50,000 elements | 1,634,381 / 1,620,694 B | 2,451,265 B | 50% |
  | `HSET` of one field, distinct keys | 1,085 / 1,000 B | 1,443 B | 33% |
  | `HSET` of one new field, one hash | 833 / 741 B | 1,443 B | 73% |
  | `HSET` of 5,000 fields | 748,907 / 729,397 B | 1,006,249 B | 34% |

  The test fails if any case holds more than it is charged. A first choice of 640, 384 and 40 left only 10% on
  distinct-key pushes and was raised.
- **Before and after** (`scripts/bench-pending-heap.sh`, commits stopped, default limits). Before: 8 floods
  measured, 6 on the event loop and 2 on threads; 6 of the 8 left a server that did not answer. After: 12
  floods, 6 on each layer; in all 12 the credit fills and the server answers,
  with 231 to 342 MiB live on the event loop and 877 to 995 MiB on threads for small writes, and up to 2,133 MiB for
  `MSET`, most of it requests waiting for credit.
- **What it changes for clients.** One connection still gets 1,024 unanswered commands. Over the whole server
  219,130 small `SET`s or 204,288 small pushes can wait for a commit at once: 213 and 199 connections with full
  pipelines. Further writers wait, first come, first served. Computed for the largest commands: an `MSET` of
  524,287 small pairs takes about 206 MB, so one runs at a time (24 by request bytes before); a push of
  1,048,574 one-byte elements takes about 51 MB, so 5 (36 before); a `DEL` naming about a million keys would take
  more than the whole credit, so it takes all of it and runs alone.
- **What it does not cover:** reads held behind a pending write (306 B each, no write credit), requests already
  parsed that wait for credit, and replies a client does not read. Section 12's memory accounting owns those.
- **Alternatives:** a smaller credit does not help, because a small `SET` kept almost none of it, and it cannot go
  below the 128 MiB request limit. A cap on the number of pending writes misses large `MSET`s. Leaving it to
  Section 12 would have kept the failure until then.

## 3. Commit gating

**Rules**

- G-1. Every list or hash command consults the key's overlay entry, so it depends on that entry's
  latest seq. The dependency is **per key**, not per field: `HGET h a` waits for a pending `HSET h b`.
  Tracking it per field would release some reads one commit sooner, but the type, generation and
  expiry are shared by all fields, so every read would need two seqs. (Question 2.)
- G-2. `WRONGTYPE` is a fact about the value found. If that value is pending, the error depends on it.
- G-3. A pop is a write: its reply carries a value and leaves only when the pop itself commits.
- G-4. A pop of an absent key and an `HDEL` of absent fields change nothing: no seq, and a read of what
  they consulted. `HSET` always changes data and always gets a seq, even with equal values.

Each timeline starts with C = L = 10 and the commit stage paused.

**(a) A read of a pending list.** Committed `l = [a]`.

| # | Command | Overlay of `l` | Reply, dependency |
|---|---|---|---|
| 1 | A: `RPUSH l b` | seq 11, head 0, tail 2; window [0,1), right run {1: b} | `:2`, d=11 |
| 2 | B: `LRANGE l 0 -1` | same | `[a, b]`, d=11, held |
| 3a | commit through 11 | none; committed `[a, b]` | A `:2`; B `[a, b]` |
| 3b | or: failed from 11 | none; committed `[a]` | both `-UNCERTAIN`; a later `LRANGE` gives `[a]` |

**(b) A pop of a pending push that then fails.** Committed `l = [a]`.

| # | Command | Overlay of `l` | Reply, dependency |
|---|---|---|---|
| 1 | A: `RPUSH l b` | seq 11, tail 2 | `:2`, d=11 |
| 2 | B: `RPOP l` | seq 12, tail 1; the run is empty | `b`, d=12, held |
| 3 | C: `LLEN l` | same | `:1`, d=12, held |
| 4a | failed from 11 | none; committed `[a]` | A, B and C `-UNCERTAIN`; nobody received `b` |
| 4b | or: commit through 11, failed from 12 | none; committed `[a, b]` | A `:2`; B and C `-UNCERTAIN`; `b` is still in the list |

In 4b the pop's outcome is unknown to B, and a restart may bring it back (ADR-003, section 7).

**(c) `HGETALL` with a pending `HSET`.** Committed `h = {f: 1, g: 2}`.

| # | Command | Overlay of `h` | Reply, dependency |
|---|---|---|---|
| 1 | A: `HSET h f 9 i 3` | seq 11, count 3; f → 9, i → 3 | `:1`, d=11 |
| 2 | A: `HDEL h g` | seq 12, count 2; also g → removed | `:1`, d=12 |
| 3 | B: `HGETALL h` | same | `{f: 9, i: 3}`, d=12, held |
| 4 | commit through 11 | seq 12, count 2; g → removed | A's first `:1`; B still held |
| 5 | commit through 12 | none | A's second `:1`; B `{f: 9, i: 3}` |

**(d) `WRONGTYPE` against a pending value.** Committed `k = "v"`.

| # | Command | Overlay of `k` | Reply, dependency |
|---|---|---|---|
| 1 | A: `DEL k` | seq 11, tombstone | `:1`, d=11 |
| 2 | A: `RPUSH k x` | seq 12, list of generation 12 | `:1`, d=12 |
| 3 | B: `GET k` | same | `-WRONGTYPE`, d=12, held |
| 4 | failed from 11 | none; committed `"v"` | all `-UNCERTAIN`; B's next `GET k` gives `v` |

If B's error had no dependency, B would learn of a list that never existed (planted T7).

**(e) A key that becomes empty.** Committed `l = [a]`, expiry in 100 s.

| # | Command | Effect | Reply, dependency |
|---|---|---|---|
| 1 | A: `LPOP l` | seq 11, `Delete(l)` | `a`, d=11 |
| 2 | B: `EXISTS l` | none | `:0`, d=11 |
| 3 | B: `RPUSH l z` | seq 12, a new list of generation 12, no expiry | `:1`, d=12 |
| 4a | commit through 12 | committed `[z]`, no expiry | all succeed |
| 4b | or: commit through 11, failed from 12 | `l` absent | A `a`; B `:0`, then `-UNCERTAIN` |

## 4. Expiry

- **A TTL belongs to the key.** Pushes, pops, `HSET` and `HDEL` keep it (observed). A list that
  empties and is created again has none (observed). Elements and fields have no TTL.
- **`SET` and `MSET` on a list or hash** replace it with a string and clear the TTL (observed).
  `SET ... NX` sees the key as present; `SET ... XX` replaces it.
- **`EXPIRE` and `PERSIST`** write the header with the new expiry. **`EXPIRE` in the past** and `DEL`
  are one `Delete`, whatever the size.
- **Removing an expired list from memory** drops one reference; the garbage collector frees the
  elements off the executor. A slice still removes at most 32 keys.
- **No command here adds more than one key to the volatile set**, so ADR-009's interval of 8 holds.

**The removal rule (E-5) now protects more records.** In ADR-009 only `Expire` needed the entry to
exist. Every push, pop, `HSET` or `HDEL` on an existing value needs its other elements. Example:
`l = [a]` expires at 1005.

| Time | What happens |
|---|---|
| 1000 | `RPUSH l b` is live: seq 12, a `ListWrite` holding only `b`. `PERSIST l`: seq 13. The client is told the list has 2 elements and is permanent. |
| 1010 | A follower, or a flush, drops `l` by its own clock. |
| 1011 | Seqs 12 and 13 arrive, or are replayed: `a` is gone for good. |

E-5 as written forbids the removal at 1010, because seq 12's time (1000) is not past 1005. So the rule
does not change. Its scope is now stated as "**an entry means the header and every element of its
generation**", and flush and compaction compare the header's expiry, then drop the header and the
elements under section 1's rule. Sections 6, 8, 11 and 16 run ADR-009's tests with a list and a
hash as well as a string.

## 5. Exact semantics

Same as Redis unless a row says otherwise.

| Case | Observed on 8.12.2 |
|---|---|
| `LPUSH l a b c` | `:3`; the list is `c b a` |
| `LPOP l`, `RPOP l` | the element; `$-1` if absent |
| `LPOP l 2` | an array of up to 2, in pop order |
| `LPOP l 0` | an empty array if the list exists; **the null array `*-1` if absent** |
| `LPOP l 100` on a shorter list | every element; the key disappears |
| `LPOP l` with `-1`, `abc`, `01` or 2^63 | `-ERR value is out of range, must be positive`, **checked before the key**, so also on an absent key or a string |
| `LPOP l 1 2` | arity error |
| `LRANGE` on 5 elements: `-2 -1`; `-100 1`; `3 100` | the last two; the first two; the last two |
| `LRANGE`: `5 10`; `3 1`; `-100 -50`; `0 -6` | empty array |
| `LRANGE` of an absent key | empty array |
| `LRANGE` with `a`, `1.5`, `-0`, `+1` or 2^63 | `-ERR value is not an integer or out of range`, checked before the key |
| `HSET h a 1 b 2`; then `a 9 c 3`; then `a 9` | `:2`; `:1`; `:0` (new fields only) |
| `HSET h d 1 d 2` | `:1`; the last value wins |
| `HSET h a 1 b` | `-ERR wrong number of arguments for 'hset' command` |
| `HDEL h a a nofield` | `:1`: a repeated field counts once |
| `HGET` absent key or field; `HGETALL` absent key | `$-1`; empty array |
| Empty strings as element, field or value | accepted |
| Every new command on another type | `-WRONGTYPE Operation against a key holding the wrong kind of value` |

**Existing commands on a list or hash**

| Command | Result |
|---|---|
| `GET`, `INCR`, `DECR`, `INCRBY` | `WRONGTYPE`; `INCRBY l abc` gives the integer error first |
| `MGET` | nil for that key |
| `SET`, `MSET` | replace it |
| `EXISTS`, `DEL`, `EXPIRE`, `PEXPIRE`, `TTL`, `PTTL`, `PERSIST` | work on every type |

**`HGETALL` order is not defined.** Redis returned insertion order in the small hashes probed. Strata
will not promise an order, because Section 8 stores fields sorted by name. Compat cases compare
`HGETALL` as a set of pairs.

**Limits.** A request holds at most 1,048,576 elements (ADR-008), so one push takes at most 1,048,574
values and one `HSET` 524,287 pairs. A reply array is a Java array, so `HGETALL` can return at most
about 1.07 billion fields; the heap ends long before.

## 6. Fairness and size

Worst `PING` on another connection during one command, against redis-server 8.12.2 (3 rounds, median),
next to the executor work of a prototype:

| Command | Size | Redis, worst `PING` | Prototype, executor only |
|---|---|---|---|
| `LRANGE l 0 -1` | 100,000 / 1,000,000 | 13.7 / 111.9 ms | 1,000,000: 1.0 ms |
| `LPOP l <all>` | 100,000 / 1,000,000 | 12.6 / 127.8 ms | 1,000,000: 1.5 ms |
| `HGETALL h` | 100,000 / 1,000,000 | 55.7 / 354.0 ms | 3 to 13 ms / 14 to 127 ms |
| `DEL` of a list | 1,000,000 | 1.0 ms | drops one reference |
| `DEL` of a hash | 1,000,000 | 675.2 ms | drops one reference |

The two columns do not measure the same thing: Redis's includes encoding and the socket. The
prototype's wide `HGETALL` range is two runs, the slower one on a busier machine.

- **No per-command limit** (question 4, accepted by the owner on 2026-12-22 on the measurements below). The executor only collects references; the
  connection layer encodes. Step 5.3 measures the real server and records it. If `HGETALL` of
  1,000,000 fields delays a `PING` for longer than Redis does, the limit is reconsidered then.
- **Measured in step 5.3** (`scripts/bench-multikey.sh --collections`, results log): worst `PING` on another
  connection, ms, median of 3 rounds, all three servers on the same busy machine:

  | Command | Size | Threads | Event loop | Redis |
  |---|---|---|---|---|
  | `LRANGE l 0 -1` | 100,000 / 1,000,000 | 1.0 / 18.1 | 2.3 / 9.1 | 4.1 / 42.8 |
  | `LPOP l <all>` | 100,000 / 1,000,000 | 1.0 / 8.2 | 4.0 / 11.8 | 4.4 / 42.7 |
  | `HGETALL h` | 100,000 / 1,000,000 | 2.9 / 32.8 | 6.4 / 44.7 | 9.1 / 106.1 |
  | `DEL` of a hash | 100,000 / 1,000,000 | 0.1 / 0.3 | 0.2 / 0.2 | 6.3 / 142.0 |
  | `DEL` of a list | 100,000 / 1,000,000 | 0.1 / 0.1 | 0.2 / 0.1 | 0.1 / 0.4 |

  No large read or pop delays a `PING` longer than Redis does, so question 4's condition for a limit is not met.
  Single rounds can be worse: the event loop's first `LRANGE` of 100,000 delayed one by 20.3 ms (Redis 4.3).
- **Measured again in step 5.5 on a quiet machine** (44ee19f, no run BUSY, results log), the same way:

  | Command | Size | Threads | Event loop | Redis |
  |---|---|---|---|---|
  | `LRANGE l 0 -1` | 100,000 / 1,000,000 | 0.8 / 5.5 | 1.4 / 7.7 | 4.3 / 42.7 |
  | `LPOP l <all>` | 100,000 / 1,000,000 | 0.9 / 11.9 | 1.4 / 7.9 | 4.3 / 42.4 |
  | `HGETALL h` | 100,000 / 1,000,000 | 4.0 / 38.1 | 4.6 / 56.8 | 8.6 / 89.0 |
  | `DEL` of a hash | 100,000 / 1,000,000 | 0.1 / 0.1 | 0.2 / 0.1 | 5.7 / 150.3 |
  | `DEL` of a list | 100,000 / 1,000,000 | 0.1 / 0.1 | 0.2 / 0.1 | 0.1 / 0.4 |

  The decision of no per-command limit holds. `HGETALL` of 1,000,000 on the event loop is the closest to Redis (56.8 against
  89.0). The first `LRANGE` of 100,000 on the event loop was again worse than Redis in its single round (11.8 against 4.3).
- **Replies are streamed.** `LRANGE`, `HGETALL` and pops with a count return `Result.Array`, whose
  cursor both layers already use (ADR-009, section 7a). `Result` gains a null array for `*-1`.
- **A held reply pins what it shows**: 4 B per element of references, plus any element popped or
  overwritten meanwhile. It counts as output by its encoded length, as `MGET` does.
- **Write credit.** The codec takes the larger of the request bytes and the most the write can stage, which
  is section 2's fixed charge plus these bytes:
  key + 41 + elements for a push; key + 33 for a pop; key + 25 + fields and values for `HSET` and
  `HDEL`. An inline `RPUSH l a` is 10 bytes and stages 43 (planted T18).
  `EXPIRE`, `PEXPIRE` and `PERSIST` take key + 33, where ADR-009 had key + 8: on a list or a hash they
  write its header, and the codec cannot know the key's type.

## 7. `INFO` and `DBSIZE`

**`INFO [section ...]`** is an ordinary command, so its reply keeps its place on the connection. It
reads **committed state only and never waits for a commit**, so it still answers when the disk is
stalled, and it never shows a pending write. An unknown section gives an empty string, as in Redis.

| Section | Fields |
|---|---|
| Server | `server_name:strata`, `strata_version`, `java_version`, `os`, `arch_bits`, `process_id`, `tcp_port`, `uptime_in_seconds`, `connection_layer` |
| Clients | `connected_clients`, `maxclients` |
| Memory | `jvm_heap_used_bytes`, `jvm_heap_max_bytes` |
| Persistence | `persistence` (`wal`, or `none` with `--durability none`; amended in step 6.3), `durability`, `last_assigned_seq`, `commit_point`, `pending_writes`, `read_only`, `failed_from_seq`; with a log also the fields below (step 6.4) |
| Stats | `total_connections_received`, `total_commands_processed`, `expired_keys` |
| Keyspace | `db0:keys=N,expires=M` |

Left out, because Strata does not have them or does not measure them yet:

- `redis_version`: Strata is not Redis. Tools that read it will not find it (question 5).
- `used_memory`: Redis's means bytes counted by its allocator. Accounting is Section 12.
- `aof_*`, `rdb_*`, `role`, `connected_slaves`, `keyspace_hits`, `evicted_keys`, `avg_ttl`.

**As built** (step 5.4): the `db0` line is left out when there are no committed keys, as in Redis.
`failed_from_seq` is 0 before a failure. `total_commands_processed` counts commands that were executed: not unknown
commands, arity errors or writes refused after a failure, and an `INFO` does not count itself. What each field means is
in [compatibility.md](../compatibility.md#info-and-dbsize-step-54-adr-010-section-7).

**Amended by ADR-004 (section 6), built in steps 6.3 and 6.4:** the Persistence section gains `durability`, `durable_seq`, `unsynced_bytes`, `max_unsynced_bytes`,
`oldest_unsynced_ms`, `max_oldest_unsynced_ms`, `log_stalled`, `log_bytes` and `log_segments`, and `persistence` no longer always says `none`. Without a log only `durability:none` is shown: the others describe a thing that is not there. The log id and the secret are never shown
(ADR-004, section 1).

**Amended by ADR-011 (section 1), built in step 8.6:** with a log, the section also gains `checkpoint_seq`, `tables`, `table_bytes`, `memtable_bytes`,
`frozen_memtables` and `flush_stalled`.

**`DBSIZE`** counts keys in the state at its position, including the client's own pending writes, so
`SET` then `DBSIZE` in one pipeline counts the new key. If anything is pending it depends on the last
assigned seq. The executor keeps the count as writes execute, so the cost does not grow with the
keyspace. Expired keys not yet removed are counted, and Redis 8.12.2 does the same (checked in step 5.4), so there is
no difference to list.

**As built** (step 5.4): to keep the count, a write must know whether its key exists, so `SET` and `MSET` now look the
key up in committed state when it has no pending write. In memory that is one hash lookup. Once data is on disk it can
be a disk read for a write that needs none otherwise, so Section 8's design note decides again how `DBSIZE` counts
(owner, 2026-12-22).

**Unsupported commands** keep today's reply, which matches Redis's own for an unknown command:
`-ERR unknown command 'SADD', with args beginning with: ...`. Clients recognise it: redis-py 8.2.1
opens with `HELLO 3`, gets this error, logs a warning and goes on in RESP2 (observed). With
`protocol=3` set explicitly it refuses to connect.

## 8. Client suites

Both run against the server process; Docker is not used.

**Jedis (7.5.3, already a test dependency).** `JedisSuiteTest` in `server`'s tests, on both layers,
inside `./gradlew build`. Jedis's own tests cannot be used directly: they call `FLUSHALL` before each
test and need its endpoint configuration. By a scan of their method bodies, 33 of the 146 tests in its list,
hash, string and key classes call only commands Strata will support. Those are ported by name.

**redis-py (8.2.1).** `compat/redis-py/`, with pytest:

- `scripts/clients.sh` starts the production server on a free port, runs the suite, and repeats for
  the other layer. `scripts/ci.sh` calls it after the Gradle build, in the same temporary worktree.
- Versions are pinned with hashes in `requirements.txt`. The virtual environment is cached under
  `build/`, so only the first run needs PyPI. A missing `python3` is an error, not a skip.
- Any failed or skipped test fails CI. There is no list of accepted failures in this suite.

**redis-py's own tests**, as an extra check before a section closes, not in `ci.sh` because they are
fetched from GitHub: `scripts/clients.sh --upstream` at the tag of the pinned version. Its test
fixture calls `FLUSHDB`, so ours starts a fresh server per test instead. Recording the commands each
test sends to a real Redis gave 59 of 255 that use only Strata's commands, 14 of them for lists and
hashes; some use options Strata refuses. (As built, step 5.4, with `DBSIZE` and `INFO` and all of
`tests/test_commands.py`: 79 of 777; `scripts/clients.sh --upstream-select` makes the selection again.) `compat/redis-py/upstream.tsv` lists every selected test as
"pass" or "differs" with its reason, and an unlisted failure, or a listed one that passes, fails the
run, as `known-differences.tsv` does.

## 9. The compatibility matrix and the storage interface

### Matrix

It is the command table in [compatibility.md](../compatibility.md), one row per command:

| Command | Status | Differences from Redis | Compat cases | Jedis | redis-py | Strata's tests |
|---|---|---|---|---|---|---|

`CompatibilityMatrixTest` reads the table and fails if a command the codec knows has no row, a row
names a command the codec does not know, a named test or case does not exist, or a supported command
has an empty compat, Jedis or redis-py column.

### Storage interface

The log needs three seams. The first exists.

| Seam | Where | What it offers |
|---|---|---|
| `CommitStage` (exists, ADR-003) | `engine` | Takes records in seq order; reports "committed through" and "failed from". Section 6's log implements it. |
| `CommittedStore` (new) | `engine` | `apply(record)`: every effect of one record as one step, no clock. `find(key)`: a string, or a header. `element(list, index)`, `range(list, from, to)`, `field(hash, field)`, `fields(hash)`. `removeExpired(key)`, volatile-set sampling, key count. Section 5 has the in-memory one; Section 8 puts memtables behind it, and Section 9 adds "not in memory" as an answer. |
| `StartState` (new) | `engine` | What the executor starts from: a store, the last seq, and the highest record time, which sets the clock floor (ADR-009, E-4). Empty in Section 5; Section 6's recovery produces it by calling `apply` for each record. |

- Records are engine types. Turning them into bytes is an adapter in `engine`; `storage` sees only
  bytes and depends on nothing (ADR-002, section 3).
- `CommittedStoreContract` is a shared test, like `CommitStageContract`: every later implementation
  must pass it. It includes "applying a record a second time changes nothing".

## 10. Build split and tests

Each step also adds its compat cases, matrix rows, planted bugs and documentation.

**Step 5.2: storage interface and lists.** `CommittedStore`, `StartState`; `ListWrite`; the ring; the
overlay's runs; list commands; `WRONGTYPE` for existing commands; the null array.

- `CommittedStoreContract`, `StartStateTest` (the first seq and the clock floor continue from it).
- `ListTest`, `ListRangeTest` (section 5's rows), `ListVisibilityTest` (timelines a, b and e, each with
  commit and with failure), `ListCommitOrderTest`, `WrongTypeTest` (every command against every other
  type, committed and pending, timeline d).
- `ListCostTest.aPendingPushCopiesNothing`: bytes allocated by the executor thread for 1,000 pending
  pushes to a 1,000,000-element list stay under 4 MB. It counts bytes, not time.
- `ListIndexReuseTest.popAndPushAtTheSameIndexReadsTheNewest`: pops and pushes at the same index many
  times, at both ends, with commits in between so that versions of one index are pending and committed
  at once; every `LRANGE` is compared with a model.
- `ListCommandsTest` on both layers, with redis-cli and Jedis cases.

**Step 5.3: hashes, expiry of both types, large values.** `HashWrite`; the field overlay; hash commands.

- `HashTest`, `HashVisibilityTest` (timeline c), `CollectionExpiryTest` (section 4), `HashCostTest` (T23).
- `HashCommandsTest` on both layers. `aHugeHgetallIsStreamed`: 4 fields of 32 MiB, with live heap
  growth of at most 16 MiB while the client reads.
- `scripts/bench-multikey.sh --collections` measures `LRANGE`, `HGETALL` and large pops; heap histograms of both types.

**Step 5.4: `INFO`, `DBSIZE`, client suites, matrix.** `InfoTest` (exact field list; committed state
only; answers while the stage is paused), `DbSizeTest`, `JedisSuiteTest`, `compat/redis-py/`,
`scripts/clients.sh`, `CompatibilityMatrixTest`.

**Step 5.5: closing.** The history-checked parallel run with the new commands and a failure inside a
pop; full `scripts/planted.sh`; `scripts/compat.sh`; the upstream redis-py selection;
`bench-servers.sh` before and after on a quiet machine; the week-1 write-up `docs/week-1.md` (what
works, what was measured, what is not claimed; numbers only from the results log).

**Model and history checker**

- `ExpiryModel` keeps a string, a list or a hash per key. `ExpiryProperties.modelAgrees` gains every
  new command, over few keys, so that types collide and keys empty often. After each step it compares
  the overlay with a full recomputation from the pending log.
- `HistoryChecker` gains the new commands. Elements are unique ids, so it can check that no element is
  popped twice by successful pops, and none is popped that was not pushed. `DBSIZE` must lie between
  the live keys and the live plus expired keys at its position.
- **As built** (step 5.5): `ParallelClientsTest` runs once with the failure at an `MSET` and once inside a pop, with
  1,600 commands per client ([decision log](../decision-log.md)).
- Self-tests that must be rejected: one element popped twice; an `LRANGE` missing a middle element; an
  `HGETALL` mixing two positions; a `WRONGTYPE` that matches no state.

**Compat cases:** every row of section 5; each new command against each other type; TTL kept, cleared
and gone; binary and 1 MiB elements; 100,000 elements; `DBSIZE`; `INFO` of an unknown section.
`INFO` with fields is listed as a difference.

### Planted bugs

"(+L)" also runs against the event loop.

| Bug | What the patch does | Must fail | Step |
|---|---|---|---|
| T1 | A read of a pending push records no dependency | `ListVisibilityTest.readOfAPendingPushWaitsForItsCommit` | 5.2 |
| T2 | Popping the last element leaves an empty list | `ListTest.popOfTheLastElementRemovesTheKey` | 5.2 |
| T3 | `HLEN` does not check the type (`:0` for a list) | `WrongTypeTest.everyCommandRejectsEveryOtherType` | 5.3 |
| T4 | `LRANGE` leaves out its last index | `ListRangeTest.indexesMatchRedis` | 5.2 |
| T5 (+L) | `HGETALL` is encoded into one buffer | `HashCommandsTest.aHugeHgetallIsStreamed` | 5.3 |
| T6 | A push copies the whole list into the overlay | `ListCostTest.aPendingPushCopiesNothing` | 5.2 |
| T7 | `WRONGTYPE` against a pending value has no dependency | `WrongTypeTest.errorAgainstAPendingValueDependsOnIt` | 5.2 |
| T8 | A pop removes the element from committed state at execution | `ListVisibilityTest.aFailedPopLeavesTheList` | 5.2 |
| T9 | The overlay ignores the generation | `ListVisibilityTest.aPushAfterAPendingDeleteStartsANewList` | 5.2 |
| T10 | A commit removes the key's whole overlay entry, not only its own run | `ListCommitOrderTest.twoPendingPushesCommitInSeqOrder` | 5.2 |
| T11 | `HSET` replies with the pairs sent, not the new fields | `HashTest.hsetCountsOnlyNewFields` | 5.3 |
| T12 | `HDEL` counts a repeated field twice | `HashTest.hdelCountsAFieldOnce` | 5.3 |
| T13 | `HGETALL` shows a field whose `HDEL` is pending | `HashVisibilityTest.hgetallMergesPendingFields` | 5.3 |
| T14 | A push clears the TTL | `CollectionExpiryTest.writesKeepTheTtl` | 5.3 |
| T15 | A list created again after emptying keeps the old TTL | `CollectionExpiryTest.aListCreatedAgainHasNoTtl` | 5.3 |
| T16 | `DBSIZE` counts committed keys only, with no dependency | `DbSizeTest.countsPendingKeysAndWaits` | 5.4 |
| T17 | `INFO` counts pending keys | `InfoTest.showsCommittedStateOnly` | 5.4 |
| T18 (+L) | A push's credit is its request bytes only | `ListCommandsTest.anInlinePushNeverReturnsMoreThanItTook` | 5.2 |
| T19 | `MGET` fails as a whole on a key of another type | `WrongTypeTest.mgetGivesNilForOtherTypes` | 5.2 |
| T20 | A reused index is resolved by the oldest entry | `ListIndexReuseTest.popAndPushAtTheSameIndexReadsTheNewest` | 5.2 |
| T21 (+L) | A pending write is charged its bytes only | `PendingWriteChargeTest.aSmallSetHoldsAtMostItsCharge` | 5.3 |
| T22 | The start script does not end the process when the heap runs out | `OutOfMemoryExitTest.theServerProcessExitsWhenItsHeapRunsOut` | 5.3 |
| T23 | An `HSET` copies the whole hash into the overlay | `HashCostTest.aPendingHsetCopiesNothing` | 5.3 |

## 11. Manual test at the end of Section 5

Three windows: **Console**, **A** and **B**. Do the steps in order; no step depends on how fast you
type. "Waits" means no reply appears and the prompt does not return. Step 5.5 ran these steps on both layers and
corrected the text. After a wait, `redis-cli` adds a line with the time it waited, for example `(4.20s)`.

**Setup**

1. Console: `./gradlew -q --console=plain :server:manualServer`. Expect the listening line.
2. A: `redis-cli -p 6380`. B: `redis-cli -p 6380`. Expect a prompt in each.

**Lists and hashes**

3. A: `RPUSH l a b c` → `(integer) 3`. A: `LPUSH l z` → `(integer) 4`.
4. B: `LRANGE l 0 -1` → `z`, `a`, `b`, `c`. B: `LRANGE l -2 -1` → `b`, `c`. B: `LRANGE l 5 9` →
   `(empty array)`.
5. A: `LPOP l` → `"z"`. A: `RPOP l 2` → `c`, `b`. A: `LPOP l` → `"a"`. A: `EXISTS l` →
   `(integer) 0`. A: `LPOP l` → `(nil)`.
6. A: `HSET h f 1 g 2` → `(integer) 2`. A: `HSET h f 9 i 3` → `(integer) 1`. B: `HGET h f` → `"9"`.
   B: `HLEN h` → `(integer) 3`. B: `HGETALL h` → f 9, g 2 and i 3, in any order.
7. B: `GET h` and then `LPUSH h x` → each `(error) WRONGTYPE Operation against a key holding the wrong
   kind of value`. B: `MGET h` → `1) (nil)`.

**A read waits for a pending push**

8. Console: `pause`. A: `RPUSH p one` → waits. B: `LRANGE p 0 -1` → waits.
9. Console: `status`. Expect one pending seq, `p` in the overlay, and one held reply on each of two
   connections.
10. Console: `release`. A shows `(integer) 1`; B shows `1) "one"`.

**A pop of a push that fails**

11. Console: `pause`. A: `RPUSH p two` → waits. B: `RPOP p` → waits.
12. Console: `fail`. A shows `(error) UNCERTAIN ... the outcome of this write is unknown`. B shows the
    same error, and not `"two"`.
13. B: `LRANGE p 0 -1` → `1) "one"`. A: `RPUSH p x` → `(error) READONLY ...`.
14. Console: `quit`, then step 1 again (the server was read-only). In A and in B: `PING` → `Error: Server closed the
    connection`, then `PING` → `PONG`. The first command after a restart is lost.

**`WRONGTYPE` waits too**

15. A: `SET k v` → `OK`. Console: `pause`. A: `DEL k` → waits. B: `RPUSH k x` → waits.
16. In a fourth window: `redis-cli -p 6380`, then `GET k` → waits.
17. Console: `release`. A `(integer) 1`; B `(integer) 1`; the fourth window `(error) WRONGTYPE ...`.
    Console: `resume`.

**Expiry**, with the clock stopped

18. Console: `clock freeze`. A: `RPUSH e a b` → `(integer) 2`. A: `EXPIRE e 100` → `(integer) 1`.
    A: `RPUSH e c` → `(integer) 3`. A: `TTL e` → `(integer) 100`.
19. Console: `clock advance 100001` (a warning that the clock jumped follows). B: `LRANGE e 0 -1` → `(empty array)`. B: `RPUSH e new` →
    `(integer) 1`. B: `TTL e` → `(integer) -1`.
20. A: `RPUSH s a` → `(integer) 1`. A: `SET s str` → `OK`. A: `GET s` → `"str"`.

**`DBSIZE`, `INFO` and clients**

21. Console: `quit`, then step 1 again, and `PING` twice in A and in B as in step 14. A: `MSET a 1 b 2` → `OK`. A: `RPUSH c x` → `(integer) 1`.
    A: `DBSIZE` → `(integer) 3`.
22. Console: `pause`. A: `SET d 1` → waits. B: `INFO keyspace` → answers at once with
    `db0:keys=3,expires=0`. B: `DBSIZE` → waits. Console: `release`. A `OK`; B `(integer) 4`.
23. A: `SADD s x` → `(error) ERR unknown command 'SADD', with args beginning with: 's' 'x'`.
24. Console: `quit`. In any window: `scripts/clients.sh` → ends with a line saying both layers passed.
25. Repeat steps 1 to 23 with `--args='--server threads'` added in step 1.

## 12. The cut decision

The plan cuts Section 13 (leveled compaction) first, then Section 19 (live demo and real usage).

**Recommended: cut Section 13 first. If more must go, cut only the demo half of Section 19 and keep the
real usage.** Section 13 is a second strategy behind a switch: nothing later depends on it, and one
working strategy already gives a complete engine. Section 19 holds two different things. The demo page
shows what the tests already prove. The integration produces real usage data, which the plan's
completion list requires and which no other section can replace.

## Decision (summary)

| # | Decision |
|---|---|
| 1 | Element-level records under a header with a generation (option C). Each element keeps its seq and the highest seq wins at an index. Compaction judges elements only by what is in SSTables. |
| 2 | Array ring and `HashMap` in memory; the overlay holds changes, never a copy of the value. |
| 3 | Dependencies are per key; `WRONGTYPE` depends on the pending value it found; pops are gated writes. |
| 4 | TTLs belong to the key; E-5 covers a header with all its elements. |
| 5 | Redis's semantics as observed; `HGETALL` order undefined. |
| 6 | No per-command limit; replies streamed. |
| 7 | `INFO` shows committed state and only what exists; `DBSIZE` is gated. |
| 8 | Jedis and redis-py suites in `scripts/ci.sh`; the upstream redis-py selection before a section closes. |
| 9 | The matrix is a table checked by a test; `CommittedStore` and `StartState` are the new seams. |

## Consequences

- Easier: log records are proportional to the change, not to the value; `DEL` and expiry of any size
  are one small record; the log, the overlay and the SSTables share one model.
- Harder: compaction must look up headers; the overlay merges changes on every read of a pending value;
  the removal rule covers more records.
- Given up: immediate disk space after a `DEL`; Redis's compact memory for small elements; an order for
  `HGETALL`.

## Failure modes

| What goes wrong | What happens |
|---|---|
| The commit of a push or pop fails | The overlay is dropped; the committed value was never changed. |
| A crash after a `DEL` that compaction has not processed | The elements are on disk but dead: their header is a tombstone. |
| Compaction trusts a header that is not yet durable | A list could return without its elements. Forbidden in section 1; to be tested on Day 11. |
| An expired list is dropped while a record still needs it | Elements are lost. Prevented by E-5 (section 4). |
| A record's generation does not match the entry in place | A bug: the server stops (L-5). |
| An older element at a reused index wins over the newer one | A popped element returns and a pushed one is lost. Prevented by L-6 to L-8 (section 1). |
| A client pushes without limit | Memory grows until Section 12's `maxmemory`; nothing is claimed before then. |

## How it is tested

Section 10, with 20 planted bugs. Later sections add: replay of every new effect twice (6); flush and
out-of-order flush of a header and its elements (8); compaction with an undurable `DEL`, and orphaned
elements (11); index reuse in both (section 1).

## Amendments to accepted ADRs (made in step 5.2)

- **ADR-003, section 1:** the overlay maps a key to its latest pending header or value plus pending
  runs or fields. **Section 3:** a commit removes from the overlay the runs and fields of its own seq,
  and the entry when its latest seq is the committed one.
- **ADR-003, section 2:** rows for pops, `HSET`, `HDEL` and `WRONGTYPE` (section 3 above).
- **ADR-003, section 8** says `INFO` will use the executor's `call`. It will be a command instead:
  `call` has no reply slot, so its reply could not keep its place in a pipeline.
- **ADR-009, section 3a:** "entry" means a header with every element of its generation; records that
  need an existing entry are `Expire`, `ListWrite` and `HashWrite`.
- **ADR-009, section 7:** two new effects. `EXPIRE` and `PERSIST` of a list or hash write its header
  instead of an `Expire`.

## Decisions on the questions (owner, 2026-12-21)

All ten recommendations were accepted as written.

| # | Question | Decision |
|---|---|---|
| 1 | How should lists and hashes be stored? | Option C: one small record per change, with a small header per key. Rewriting a big list on every push costs 104 MB each time. |
| 2 | Should reading one hash field wait for a pending write to another field of the same hash? | Yes. It is simpler and never wrong, and the wait is about one commit. |
| 3 | Should `HGETALL` promise an order? | No. Storage will sort fields by name later, so a promise now would have to be broken. |
| 4 | Limit how much one command may read or pop? | No limit (settled 2026-12-22). Step 5.3 measured the real server: no large read or pop delays a `PING` longer than Redis does (section 6); step 5.5 confirmed it on a quiet machine. |
| 5 | Should `INFO` show a `redis_version`? | No. It would claim to be Redis. Some tools may complain; add it only if a tool you need does. |
| 6 | May CI need Python, and PyPI on its first run? | Yes. It is the only way to test redis-py on every commit. After the first run it works offline. |
| 7 | Run redis-py's own tests too? | Yes, but only before a section closes, because they are downloaded from GitHub. |
| 8 | What should a write do when it needs data that is only on disk? | Decide in Section 9's design, not now. It affects `INCR` and `SET NX` as well as hashes. |
| 9 | Add `TYPE`, `FLUSHALL` or other commands that client suites like to use? | No. They are outside the plan, and the suites work without them. |
| 10 | What to cut first if time runs short? | Section 13, then only the demo half of Section 19 (section 12). |
