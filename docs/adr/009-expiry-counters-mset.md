# ADR-009: Expiry, counters and atomic multi-key writes

Purpose: how time enters the engine, how expiry interacts with commit gating (ADR-003), how expired
keys are removed without stalling the executor, the exact command semantics of Section 4, and how
`MSET` stays one logical write.

- Status: Proposed
- Date: 2026-12-19
- Step: 4.1 (design only; built in steps 4.1 to 4.3, section 9)
- Issues: none new. Builds on B1 and B2 (ADR-003).

## Context

Section 4 adds `SET` with `EX`, `PX`, `NX`, `XX`; `EXPIRE`, `PEXPIRE`, `TTL`, `PTTL`, `PERSIST`;
lazy and sampled active expiry; an injected clock; `INCR`, `DECR`, `INCRBY`; `MGET`; and `MSET`.
Section 6 makes each `MSET` one WAL batch record, so a crash leaves every key of it or none, and
expiry must be recorded so that replay and replicas agree (plan, Days 4 and 6).

Constraints from accepted ADRs:

- **ADR-002.** One executor thread owns all store state and never blocks. Active expiry runs on
  it, so its work per turn must be bounded, and its idle wake-up must not add a lost wake-up.
  Pending-write credit returns the surplus of request bytes over staged bytes at execution, which
  only works while staged bytes never exceed what was taken (ADR-002, section 4, note for
  Section 4).
- **ADR-003.** Every result equals the state at its command's position; a read depends on the
  highest pending seq it read; no client receives a value (or, here, an absence) produced by a write
  whose commit fails; a write that changes nothing gets no seq; multi-key writes are one record,
  applied as one step.

Time is new. ADR-003's "state at position p" did not depend on when a command ran; with expiry it
does. This ADR adds time to that definition (section 1) and states, for every command, what its
reply depends on (section 2).

Behaviour described as Redis's below was observed on redis-server 8.12.2 on the development Mac
during this step, by sending the commands with `redis-cli` and a raw-socket client (results log,
2026-12-19). It is to be locked in by new `scripts/compat.sh` cases (section 10).

## Options and decisions

Each subsection gives the options, then the choice (Proposed) and why.

### 1. The clock

**Who reads it, and when.**

1. **One reading per command, taken by the executor just before it executes the command**
   (chosen). Every key the command touches (`MGET`, `EXISTS`, `DEL`, `MSET`) is judged at the same
   instant, and a relative time (`EX 10`) becomes an absolute one from that same reading. Redis does
   the same (it caches the time per command). Costs one clock call per command.
2. One reading per key lookup. Two keys that expire at the same millisecond could be judged
   differently inside one `EXISTS a b`; the result would match no single instant. Planted bug E2.
3. One reading per executor turn (a batch of commands). Cheaper, but a turn has no fixed length
   in this design, so the time could lag by an unbounded amount under load.

**What the clock is.**

1. **Wall-clock milliseconds since the epoch, behind a `Clock` interface, with a never-decreasing
   floor kept by the executor** (chosen). `now = max(previous now, clock.millis())`. The absolute
   expiry times stored in records are epoch milliseconds, so replay (Section 6) and replicas
   (Day 16) interpret them the same way.
2. A monotonic clock anchored at start (`startWall + (nanoTime − startNano)`). Immune to jumps
   within one process, but it drifts from the wall clock, and after a restart or on another node the
   same absolute time means something different. Rejected: absolute times must mean the same thing
   everywhere.
3. The raw wall clock with no floor. A backwards jump would bring back keys that clients were
   already told are gone. Planted bug E7.

Production wires `SystemClock` (`System.currentTimeMillis()`). Tests and the manual server wire
`ManualClock` from engine's test fixtures: `set`, `advance`, `back` (to test the floor), and a mode
that adds 1 ms on every reading (to catch option 2). Like the controllable commit stage, it is never
on the production classpath (`ProductionClasspathTest`).

**When the system clock jumps backwards** by J ms while the process runs: the floor holds the
executor's time still until the wall clock passes it again. Nothing that was expired comes back, and
nothing that was live expires early. TTLs stop counting down for up to J ms, so keys live up to J ms
longer than asked. A jump is logged when the wall clock reads more than 1 s below the floor (once
per jump).

**When it jumps forwards** by J ms: keys whose expiry falls within the jump expire at once. This is
correct by the clock and cannot be told apart from a stalled process. Active expiry may then find a
large backlog; section 4 bounds the work per turn so this cannot stall clients. A forward jump is
logged when the wall-clock advance between two readings exceeds the monotonic advance by more than
1 s.

**Across a restart** (Section 6) the floor is lost. If the clock reads earlier after the restart
than before it, a key a client saw as expired can be live again until the clock catches up.
Proposed for Section 6 (ADR-004's scope, question Q10): each WAL record carries the executor time of
its command, and recovery starts the floor at the highest time it replays. That still leaves reads
made after the last logged write; the remainder is documented, not prevented.

**Definitions added to ADR-003, section 1** (an amendment proposed with this ADR):

| Term | Definition |
|---|---|
| **time** (T) | The executor's time when a command executes: one floored clock reading per command. Never decreases in execution order. A command's time is fixed at execution, like its position. |
| **expiry** (`at`) | An absolute time in epoch milliseconds stored with a value, or none. A value with expiry `at` is **live at time t when t ≤ at**, and expired when t > at (Redis's rule: it answers `PTTL` 0 for a key in its last millisecond; observed 60,743 times in the results-log run). |
| **state at (p, t)** | Committed state plus the pending writes with seq ≤ p, in seq order, with every value expired at t removed. |

Every command executes against the state at (L, T). So **every result equals the state at its
command's position and time**.

### 2. Expiry and commit gating (ADR-003)

**The rule.** A command's dependency is the seq of every overlay entry it **consulted**, whether
that entry turned out to be live or expired. An expired pending entry is still a pending entry: the
absence it shows exists only if its write commits. Reads of committed entries, live or expired,
have no dependency: committed state cannot fail. In ADR-003's terms the dependency remains "the
highest seq among the overlay entries it read"; this ADR makes explicit that "read" includes an
entry found expired.

**Timelines.** Start: committed `k = v1` with no expiry; C = L = 10; overlay empty; the stage holds
commits (paused). Times are executor times in ms.

**(a) `GET` of a pending value that expired before its commit**

| # | Time | What happens | Overlay | Reply, dependency |
|---|---|---|---|---|
| 1 | 1000 | A: `SET k v2 PX 10`: seq 11, `at` = 1010; record `Put(k, v2, at=1010)` | k → (11, v2, 1010) | A: `+OK`, d=11 (held) |
| 2 | 1020 | B: `GET k`: consults (11, v2, 1010); 1020 > 1010, so expired: nil | same | B: nil, d=11 (held) |
| 3a | | commit through 11: committed k = (v2, 1010); the overlay entry leaves | — | A `+OK`; B nil. Correct: the state at (11, 1020) has no k |
| 3b | | or: failed from 11: the overlay is discarded; committed k = v1 | — | A `-UNCERTAIN ... outcome of this write is unknown`; B `-UNCERTAIN ... depended on a write at or after it` |
| 4b | 1030 | B: `GET k` again (read-only mode) | — | `v1`, no dependency |

If B's nil had no dependency, B would leave at step 2 with nil, and after 3b `k = v1` would have
been the truth all along: B would have observed the effect of a write that failed. Planted bug E1.

**(b) The same start, other commands at time 1020**

| Command at 1020 | Sees | Gets a seq? | Reply, dependency | If seq 11 fails |
|---|---|---|---|---|
| `EXISTS k` | expired pending entry | no | `:0`, d=11 | `-UNCERTAIN` (depended) |
| `TTL k` / `PTTL k` | expired pending entry | no | `:-2`, d=11 | `-UNCERTAIN` (depended) |
| `SET k v3 NX` | absent, so it sets | yes, 12 | `+OK`, d=12 | 12 ≥ F: `-UNCERTAIN` (outcome unknown). Prefix failure covers it: 12 cannot commit without 11 |
| `INCR k` | absent, so 0 + 1 | yes, 12: `Put(k, "1", at=none)` | `:1`, d=12 | `-UNCERTAIN` (outcome unknown) |
| `DEL k` | absent | no (changes nothing) | `:0`, d=11 | `-UNCERTAIN` (depended) |
| `EXPIRE k 100` | absent | no | `:0`, d=11 | `-UNCERTAIN` (depended) |

Writes need no extra rule: a write's own seq is above every seq it observed, and the prefix rule
fails it with them.

**(c) Commands that change nothing.** Each is a read of what it consulted (ADR-003, option C):

| Command | Why it changes nothing | Reply | Depends on |
|---|---|---|---|
| `SET k v NX` | k is live | nil | the overlay entry it consulted for k, else none |
| `SET k v XX` | k is absent (missing, deleted, or expired) | nil | same |
| `EXPIRE k s` / `PEXPIRE` | k is absent | `:0` | same |
| `PERSIST k` | k is absent, or live with no expiry | `:0` | same |
| `INCR k` that fails | the value is not an integer, or the result overflows | `-ERR ...` | same (the error is a fact about the value it read: planted bug E8) |
| `DEL k ...` | every key absent | `:0` | the highest seq consulted, as in ADR-003 |

**(d) A reply computed before an expiry and released after it.** At time 1000, `GET k` reads a
pending `(11, v2, at=1005)`: `v2`, d=11. The commit is slow and arrives at time 2000; `v2` is sent
then, although k expired at 1005. Also: `TTL k` computed as 5 and released 3 s later.

1. **The result is fixed at execution, at its position and time** (chosen). It is the state at
   (11, 1000), as ADR-003 requires. Releasing it late is the same as a slow network: the client
   learns about the past. The history checker judges each read at its recorded time, not at the
   time the client received it.
2. Re-evaluate at release. The result would then belong to no position; the gate would need
   store access; and a read could change from a value to nil after the value had been chosen.
   Rejected.

So the plan's "expired keys never appear in reads" means: never in a read executed after the key
expired. A reply can arrive after the expiry time; `compatibility.md` will say so.

**What the overlay and pending log hold.** A pending log entry holds its effects; the overlay
holds, per key, the latest pending seq and the full resulting entry (value reference and `at`).
Lazy and active expiry never remove an overlay entry, and never remove a committed entry whose key
has an overlay entry (section 3).

### 3. Is an expiry a write?

1. **No. The absolute time in the record is the expiry** (chosen). An entry with `at` < now is
   absent to every reader on every node. Removing it from memory changes no visible state, so it
   gets no seq and no record. This is safe because the executor's time never decreases (section 1):
   once expired, always expired.
2. Every removal is a logged delete (Redis's approach: it propagates `DEL` to the AOF and
   replicas). Replay and replicas then need no clock to agree on removals. But a `GET` that finds
   an expired key would become a write: it would get a seq, wait for its commit, and be refused in
   read-only mode. A mass expiry would write a million records.
3. Removals are logged in batches by active expiry only; lazy expiry stays a pure read. Halfway: a
   replica still needs its clock for the keys not yet removed, so it gains little over option 1.

Why option 1 holds in each later section:

- **Recovery (Day 6).** Records carry absolute times. Replay applies them without consulting the
  clock (invariant E-3 below); afterwards, readers filter by the clock. The restart clock risk is in
  section 1.
- **Flush and compaction (Days 8, 11).** An expired entry may still shadow an older version of
  the key in a lower SSTable. **An expired entry must be treated as a tombstone**: flush may write
  it as one, and compaction may drop it only where a tombstone may be dropped (no older version
  below it and no pinned version that needs it). Dropping it anywhere else brings the older value
  back. To be recorded in ADR-004 / Day 11's design, with a planted bug.
- **Followers (Day 16).** They apply the same records in seq order without a clock and remove
  expired entries on their own; removal is never replicated. A follower serving reads judges
  expiry by its own clock, so its answer can differ from the leader's by the clock difference.
  ADR-006 already assumes bounded drift; Day 16 decides whether followers serve reads at all.
- **Cache-miss reads (Day 9).** A read that goes to the read pool uses its command's time, fixed
  at execution, not the time the disk read returns.

**The invariants this adds:**

- E-1. Commit application never consults the clock. Applying a record gives the same committed
  entries whatever the time (so a `Put` whose `at` has already passed is applied, not skipped: a
  later `EXPIRE` in the log may depend on the entry being there).
- E-2. Expiry cleanup (lazy or active) removes only committed entries that are expired at the
  executor's time and whose key has no overlay entry.
- E-3. Replay and followers apply records exactly as the executor's commit does (E-1).

### 4. Active expiry

Expired keys that nobody reads would stay in memory forever. Active expiry removes them, on the
executor thread (ADR-002: it owns the maps).

**How expiring keys are found.**

1. **A volatile set: an array of the committed entries that have an expiry, sampled at random**
   (chosen; Redis's approach). Each entry with an expiry knows its slot in the array, so adding,
   removing (swap with the last) and sampling are O(1). The random source is seeded and injectable.
2. A priority queue or timing wheel by `at`. Removes keys in exact order, but every `EXPIRE` on a
   key needs a decrease-key or leaves a stale node behind, and stale nodes grow with traffic, not
   with keys.
3. Sampling the whole keyspace. Java's `HashMap` offers no random access; it would mean writing our
   own hash table.

**A slice is the unit of work, and its cost is bounded by what it costs.** One slice picks at most
**32 random entries** from the volatile set and removes those that are expired (E-2), so it does at
most 32 lookups and 32 removals: a few microseconds. That bound holds however many keys expired at
once: a million keys expiring together is a million / 32 slices, never one long step.

**When slices run.**

- **While commands are waiting:** one slice after every 100 commands executed, if the last slice
  removed more than 25% of what it examined, or if the 100 ms tick (below) is due. A command
  therefore waits at most one slice for active expiry. Under steady load, removal proceeds at up to
  32 keys per 100 commands.
- **While the executor is idle and the last slice removed more than 25%:** slices run back to back,
  but the executor checks both inboxes between every two slices, so an arriving command waits at
  most one slice.
- **While idle and the last slice removed 25% or less:** the executor parks with a time limit of
  100 ms (Redis's default `hz 10`), then runs one slice. With no keys in the volatile set, it parks
  with no time limit, exactly as today.

**How the idle wake-up works without spinning and without a new lost wake-up.**

1. **A timed park inside the existing wake-request loop** (chosen). Today the executor clears
   `wakeRequested`, looks for work, and parks only while the flag is clear (ADR-002, section 2;
   journal, step 2.4). The change: when the volatile set is non-empty, it parks with a deadline,
   and leaves the loop when the flag is set **or** the deadline passes. No new party wakes the
   executor, so no wake-up can be lost that is not lost today. The deadline is real time
   (`System.nanoTime()`); which keys are expired is decided by the injected clock. Planted bug E6:
   an untimed park, so an idle executor never removes anything.
2. A timer thread that posts an "expiry due" event to the control inbox (the "timers in Section 4"
   that ADR-002, section 1 lists among control events). One more thread, one more posting party.
   Not needed while one executor exists. **This departs from ADR-002's list** and is noted there if
   this ADR is accepted.
3. Run slices from the command loop only. Then an idle server never removes anything.

Tests do not wait for the 100 ms tick: the executor offers `expireSlices(n)` through `call` (runs n
slices now, returns how many keys each examined and removed). Only the test of the idle wake-up
itself waits on real time (E6), with a 10 ms tick configured, and that is the thing it tests.

**Read-only mode.** Active and lazy expiry continue after a failure: they are not writes.

**Memory per key.** Today the committed map stores the value array directly.

1. **Only keys with an expiry get a wrapper** (chosen). The committed map's value is either the
   `byte[]` (no expiry) or an `ExpiringValue` (value, `at`, key, volatile-set slot). A key without
   expiry costs nothing extra. A key with one costs about 32 bytes for the wrapper plus 4 to 8 bytes
   for its slot in the volatile array (compressed references; estimates, measured in step 4.1 with
   a heap histogram and entered in the results log). One `instanceof` per lookup.
2. A wrapper for every key: about 32 bytes more for every key, expiring or not. Simpler.
3. A separate `expires` map as in Redis: about 50 to 60 bytes per expiring key (map node, boxed
   `long`), plus the sampling array, and two lookups per read of an expiring key.

Overlay entries gain an `at` field (8 bytes per pending entry).

### 5. Command semantics (as observed on redis-server 8.12.2)

**Integers in arguments** (times and increments) and **integer values** (for `INCR`) use Redis's
strict rule, observed: an optional `-`, then digits with no leading zero (except `0` itself), no
`+`, no spaces, not `-0`, not empty, within a signed 64-bit range. Rejected by Redis and by Strata:
`007`, `" 1"`, `"1 "`, `+1`, `-0`, `""`, `-`, `1e3`, `0x10`, `1.0`, `"1\n"`,
`9223372036854775808`. Accepted: `0`, `-9223372036854775808`, `9223372036854775807`.

**`SET key value [NX | XX] [EX seconds | PX milliseconds]`**

| Case | Redis (observed) | Strata |
|---|---|---|
| No options on a key with a TTL | TTL cleared (`TTL` → -1) | same: `Put(key, value, at=none)` (planted E4) |
| `XX` on a key with a TTL | sets, TTL cleared | same |
| `NX` on a live key / `XX` on an absent key | nil, nothing changes | same; no seq (section 2c) |
| `NX` on an expired key | sets; no TTL unless given | same |
| Option names | case-insensitive; any order (`NX EX 10` = `EX 10 NX`) | same |
| Repeated option | `NX NX` and `XX XX` accepted; `EX 10 EX 20` accepted, last wins (TTL 20) | same |
| `NX` with `XX`; `EX` with `PX`; `EX` with `KEEPTTL` | `-ERR syntax error` | same |
| `EX` or `PX` without a number; unknown option | `-ERR syntax error` | same |
| Number not an integer (`abc`, `1.5`, `+10`, `010`, `" 10"`, `-0`) | `-ERR value is not an integer or out of range` | same |
| `EX`/`PX` 0 or negative | `-ERR invalid expire time in 'set' command` | same |
| `EX s` with s × 1000 + now beyond 2^63 − 1; same for `PX` | `-ERR invalid expire time in 'set' command` (`EX 9223372036854775` fails; `EX 9223372036854` is accepted) | same; the exact boundary depends on now and is tested with `ManualClock` |
| Order of checks | all options are scanned for syntax first: `EX abc NX XX` and `EX 0 FOO` are syntax errors | same, then Strata's unsupported-option check, then the number, then its range |
| `KEEPTTL`, `GET`, `EXAT`, `PXAT` | supported | **not supported**: `-ERR SET option KEEPTTL is not supported` (the option's name as sent, escaped as in ADR-008, section 9). Listed in `known-differences.tsv` |

The reply is `+OK` or nil, after the commit as for any write.

**`EXPIRE key seconds` / `PEXPIRE key milliseconds`**

| Case | Redis (observed) | Strata |
|---|---|---|
| Key live | `:1`; `at` = now + time | same: `Expire(key, at)` effect (planted E12: stored relative) |
| Key absent | `:0` | same, no seq |
| Time ≤ 0, or `at` ≤ now | `:1` and the key is deleted (`EXPIRE k 0`, `EXPIRE k -5`, `PEXPIRE k 0` all observed) | same: a `Delete(key)` effect |
| `EXPIRE`: seconds > (2^63 − 1) / 1000 or < −2^63 / 1000, or `at` overflows | `-ERR invalid expire time in 'expire' command` (`9223372036854775`, `-9223372036854776`, `-9223372036854775808` fail; `-9223372036854775` is accepted and deletes) | same; boundaries tested with `ManualClock` |
| `PEXPIRE` with `at` overflow | `-ERR invalid expire time in 'pexpire' command` (`9223372036854775807`); `-9223372036854775808` is accepted and deletes | same |
| Not an integer | `-ERR value is not an integer or out of range` | same |
| Unknown option (`EXPIRE k 10 FOO`, `EXPIRE k 1 2 3`) | `-ERR Unsupported option FOO`, `-ERR Unsupported option 2` | same |
| `NX`, `XX`, `GT`, `LT` | supported; combinations give `-ERR NX and XX, GT or LT options at the same time are not compatible` or `-ERR GT and LT options at the same time are not compatible` | **not supported**: `-ERR EXPIRE option NX is not supported` (or `PEXPIRE`) for the first of them; listed |
| Order of checks | options first: `EXPIRE nokey 10 FOO` gives the option error; `EXPIRE nokey abc` the integer error | same |
| Wrong number of arguments | `-ERR wrong number of arguments for 'expire' command` | same |

**`TTL key` / `PTTL key`**

| Case | Redis (observed) | Strata |
|---|---|---|
| Absent (missing or expired) | `:-2` | same |
| Live, no expiry | `:-1` | same |
| Live with expiry | `PTTL` = `at` − now (0 in the last millisecond); `TTL` = (`at` − now + 500) / 1000, rounded half up: `PX 499` → `TTL` 0; `PX 500` → 1; `PX 1500` → `TTL` 1 with `PTTL` 1499 one millisecond later; `PX 1501` → 2 (pipelined, so no time passed) | same (planted E15: floor) |

**`PERSIST key`**: `:1` if the key is live with an expiry (an `Expire(key, none)` effect); `:0`
if it is absent or has none (no seq). Extra arguments: arity error.

**Effects on an existing TTL** (observed): `GET` does not change it; `INCR`, `INCRBY`, `DECR`
keep it (`TTL` stays 100); `SET` (with or without `NX`/`XX`) and `MSET` clear it; `EXPIRE`
replaces it; `PERSIST` removes it.

### 6. Counters: `INCR`, `DECR`, `INCRBY`

| Case | Redis (observed) | Strata |
|---|---|---|
| Key absent | treated as 0; result stored with no expiry (`INCR` → 1, `DECR` → -1, `INCRBY k 7` → 7) | same |
| Stored value not a strict integer (section 5 list), or longer than 20 bytes (`12345678901234567890123`) | `-ERR value is not an integer or out of range`; value unchanged | same |
| Increment argument not a strict integer, or beyond 64 bits | `-ERR value is not an integer or out of range` | same |
| Result above 2^63 − 1 or below −2^63 (`INCR` of `9223372036854775807`; `DECR` of `-9223372036854775808`; `INCRBY` of `-1` by `-9223372036854775808`) | `-ERR increment or decrement would overflow`; value unchanged | same (planted E9: unchecked `+`) |
| `INCRBY 0 -9223372036854775808` | `:-9223372036854775808` | same |
| Existing TTL | kept | same: `Put(key, digits, at = the entry's at)` |
| Value of another type | `-WRONGTYPE ...` | not reachable until lists and hashes exist (Day 5) |
| Reply | the new value as an integer; `GET` returns its decimal digits | same |

**A failed `INCR` changes nothing**: no seq, no record; its error reply depends on the entry it
consulted (section 2c). `DECRBY` is not in scope (question Q11).

**Credit for a write whose staged bytes can exceed its request** (ADR-002, section 4, note for
Section 4). `INCR k` sent inline is 8 request bytes; it can stage 1 + 20 digits + 8 bytes of
expiry. Options:

1. **The codec computes each write's credit as the larger of its request bytes and the most it
   can stage** (chosen): for a counter, key + 20 + 8; for `SET` with a time, key + value + 8; for
   `EXPIRE`/`PERSIST`, key + 8. The executor still never waits, and returns the surplus at
   execution as today. Planted E16: request bytes only, so the return exceeds the take and
   `Credits` stops the server.
2. Take the extra credit at execution. The executor would have to wait for credit, which ADR-002
   forbids, or overdraw it.

**Staged bytes** become: key + value (if any) + 8 if the effect carries an `at`.

### 7. `MSET` as one logical write

1. **One command, one seq, one `CommitRecord` with one `Put(key, value, at=none)` per distinct
   key, one reply** (chosen). The executor executes it in one step: all overlay entries are set
   before any other command runs; the commit applies the whole record as one step (ADR-003,
   section 3, already true for multi-key `DEL`). Section 6 writes the record as one WAL batch with
   one checksum.
2. One seq per key, applied in a row. A failure between two of them leaves part of the `MSET`
   committed. Planted bug E3.

**`CommitRecord` already supports several keys**: it holds a list of `Effect`s, and multi-key
`DEL` uses it. What changes is `Effect`: it becomes a sealed type with `Put(key, value, at)`,
`Delete(key)` and `Expire(key, at)` (`at` = none for `PERSIST`). `Expire` carries no value, so an
`EXPIRE` on a 64 MiB value logs a few bytes, not 64 MiB. Its application needs the entry to exist
when it is applied in seq order, which E-1 and E-2 guarantee: the entry existed in the state at
its position, nothing before it in seq order removed it, and cleanup never removes a key with an
overlay entry.

**Duplicate keys** (`MSET a 1 b 2 a 3`): Redis keeps the last (`MGET a` → 3, observed). Strata
puts one effect per distinct key, with its last value, in the order of last occurrence (planted
E14: first value kept).

**Odd argument count, or none**: `-ERR wrong number of arguments for 'mset' command` (observed for
`MSET a`, `MSET a 1 b`, `MSET`).

**Size**: at most 524,287 pairs (ADR-008's 1,048,576 elements, less the name) and 128 MiB per
request. Staged bytes never exceed request bytes, and the 256 MiB pending-write limit is above the
largest request, so an `MSET` is always admissible.

**Concurrent readers never see half of it.** The executor is the only thread that reads store
state, and it executes and commits an `MSET` each in a single step. An `MGET` either runs before
the `MSET` (all old values) or after (all new, pending: dependency = the `MSET`'s seq). If its
commit fails, the `MSET` gets `-UNCERTAIN ... outcome of this write is unknown`, every reply that
read any of its keys gets `-UNCERTAIN ... depended on ...`, and every later read sees all old values.

**`MSET` always gets a seq**, like `SET`, even if every value is unchanged. In read-only mode it is
rejected with `-READONLY`. Its reply is `+OK`.

**`MGET key [key ...]`**: one reading of the time; for each key the value or nil (absent or
expired); a key named twice appears twice (observed); dependency = the highest seq among the overlay
entries consulted (planted E13: only the first or last key's). A failed dependency turns the whole
reply into the error: RESP2 cannot carry a per-element error here. The result needs a new
`Result.Array` of bulk strings and nils. Day 5 adds that a key of another type gives nil (observed
in Redis).

### 8. Fairness of large multi-key commands

A command with many keys holds the executor for all of them. Measured on the current code
(13c3b5b, event loop, results log 2026-12-19): one `EXISTS` with 1,048,575 keys (a 14.7 MB
request) delayed a `PING` on another connection by 57 to 153 ms; one `DEL` of 1,048,575 existing
keys by 135 to 369 ms. `redis-server` 8.12.2 with the same client: 148 to 359 ms and 217 to 386 ms.
The delay includes the event loop parsing the 14.7 MB request on the thread that also serves the
`PING` connection; garbage collection was not separated.

`MGET` with as many keys costs about what `EXISTS` costs, plus building a 1,048,575-element reply
(on the connection layer, not the executor). `MSET` with 524,287 pairs costs about what `DEL` of
that many keys costs: one overlay entry each at execution, one apply each at commit.

1. **No new limit now** (proposed). The worst case is a single client's deliberate request, it
   costs Strata no more than it costs Redis, and the 1,048,576-element and 128 MiB limits already
   bound it. Recorded as a known limit in compatibility.md; step 4.2 commits the measurement as
   `scripts/bench-multikey.sh` and repeats it for `MGET`, `MSET` and the threads layer.
2. A per-command key limit (for example 65,536). Bounds the stall to a few milliseconds, but
   refuses requests Redis accepts.
3. Split large commands into executor slices. Breaks atomicity for `MSET` and `DEL`, which is the
   point of Section 4. Rejected.

Question Q7 asks the owner to choose between 1 and 2.

## Decision (summary)

| # | Decision |
|---|---|
| 1 | One clock reading per command, by the executor; wall-clock ms behind `Clock`, floored so it never decreases; jumps logged. |
| 2 | A read depends on every overlay entry it consulted, live or expired. No-op writes and failed counters are reads of what they consulted. Results are fixed at execution and never re-evaluated at release. |
| 3 | Expiry is not a write: the absolute time in the record is the expiry. Commit application is clock-free (E-1); cleanup touches only committed, expired keys with no overlay entry (E-2). Expired entries are tombstones for flush and compaction (Days 8, 11). |
| 4 | Active expiry: random sampling of a volatile set; slices of at most 32 entries; one slice per 100 commands under load, back to back with inbox checks between them while idle and productive, a 100 ms timed park otherwise. |
| 5 | Command semantics as in section 5's tables; `KEEPTTL`, `GET`, `EXAT`, `PXAT` and `EXPIRE`'s `NX`/`XX`/`GT`/`LT` are refused with a clear error. |
| 6 | Strict integers as Redis; overflow at both ends is an error that changes nothing; write credit = max(request bytes, most staged bytes). |
| 7 | `MSET`: one seq, one record, one reply; duplicates keep the last value. `Effect` becomes `Put`/`Delete`/`Expire`. |
| 8 | No per-command key limit now, if the owner agrees (Q7). |

## Consequences

- Easier: replay, followers and compaction need no clock to apply records; one time per command
  makes multi-key results consistent; the failure rules of ADR-003 extend to expiry with one
  sentence ("consulted includes expired").
- Harder: every read path takes a time argument; the history checker needs each command's time;
  `Effect` is no longer a plain key/value pair; compaction must treat expired entries as tombstones.
- Given up: exact removal order of expired keys (sampling leaves some expired keys in memory until
  sampled or read; memory only, never visible); immunity to a backwards clock across restarts
  (section 1).

## Failure modes

| What goes wrong | What happens |
|---|---|
| The system clock jumps backwards | The floor holds executor time; keys live longer by up to the jump; logged. |
| The system clock jumps forwards | Keys expire early, as the clock says; active expiry works off the backlog in bounded slices; logged. |
| The clock is earlier after a restart | Keys seen as expired before can be live again until it catches up (Section 6 narrows this, Q10). Documented. |
| A million keys expire at once | Each slice handles at most 32; commands wait at most one slice; reads never see them meanwhile; memory is freed over many slices. |
| A pending write expires before its commit, then fails | Every reply that consulted it gets `-UNCERTAIN`; nobody saw its absence as a success (section 2a). |
| An expired entry is dropped by compaction above an older version | The older value comes back. Prevented by the tombstone rule (section 3), to be tested on Days 8 and 11. |
| A counter would overflow | Error, nothing changes, no seq. |
| A client sends a 1,048,575-key command | Other clients wait for it (section 8), as in Redis. |

## How it is tested

Section 9 (per step), section 10 (compatibility), section 11 (history checker), section 12
(planted bugs). Amendments to ADR-002 and ADR-003 are in section 13.

## 9. Build split and tests

Engine tests use `ManualClock` and `ControllableCommitStage`; none waits on real time except E6's
own test. Server tests run on both layers (`:server:test`, `:server:testEventLoop`). Every
property uses a new seed per run and a time limit per try; a failing input becomes an example test.

### Step 4.1: clock and expiry

Code: `Clock`, `SystemClock`, `ManualClock` (test fixtures); the executor's floored time, one
reading per command, jump logging; `Effect` as a sealed type; `ExpiringValue`, the volatile set and
slices; the timed park; `SET` options; `EXPIRE`, `PEXPIRE`, `TTL`, `PTTL`, `PERSIST`; the codec's
strict integer parser and option grammar; the credit rule of section 6 for `SET`/`EXPIRE`/`PERSIST`;
`StoreView` gains `now()`, `volatileCount()`, and entries with `at`; the manual console gains
`clock` controls (below); compat cases; history checker time.

Tests:

- `ClockTest`: one reading per command (`ManualClock` in tick-per-reading mode; `EXISTS a b` on
  two keys expiring at the same ms gives 2); the floor (`aKeySeenExpiredStaysExpiredWhenTheClockGoesBack`,
  with the key pending so lazy removal cannot hide the bug); jump logs.
- `ExpiryVisibilityTest`: every row of section 2 (a), (b), (c) as an example test, each with commit
  and with failure: `readOfAnExpiredPendingValueDependsOnItsWrite`, `existsTtlAndNoOpsOnAnExpiredPendingValueDependOnIt`,
  `setNxOnAnExpiredPendingValueSets`, `aReplyComputedBeforeExpiryIsReleasedUnchanged`.
- `SetOptionsTest`, `ExpireTest`, `TtlTest`, `PersistTest`: section 5's tables, boundaries exact
  with `ManualClock` (overflow at now ± 1, `at` = now, `at` = now − 1, TTL rounding at 499/500/1499/
  1500/1501 ms), `plainSetClearsTheTtl`, `expiryIsStoredAsAnAbsoluteTime` (the submitted record's
  `at` = time + ms).
- `ActiveExpiryTest`: `oneSliceExaminesAtMostTheBudget` (100,000 keys expired at once; one slice
  removes ≤ 32); `commandsAreServedBetweenSlicesDuringAMassExpiry` (a command submitted during a
  1,000,000-key backlog executes after at most one slice, counted by the executor, not timed);
  `aKeyWithAPendingWriteIsNeverRemoved`; `commitApplicationIgnoresTheClock` (a `Put` already
  expired at commit is applied, a following `Expire` finds it); `anIdleExecutorRemovesExpiredKeys`
  (10 ms tick, the test's own timed wait); `noTimedParkWithoutExpiringKeys`.
- `ExpiryProperties.modelAgrees` (jqwik): `OrderingProperties`' scripts extended with `SET`
  options, `EXPIRE`, `PEXPIRE`, `PERSIST`, `TTL`, `PTTL`, clock steps (advance 0 to 5,000 ms, jump
  back 0 to 5,000 ms) and expiry-slice steps. A sequential model keeps (value, `at`) per key and its
  own floored time; it predicts every result, dependency and release, and the property also checks
  E-1 and E-2 and ADR-003's invariants (invariant 2 compared on the visible state).
- `CommitRecordTest`: staged bytes and credit for each new effect.
- Server, both layers: `ExpiryCommandsTest` (each command over sockets, errors keep the connection
  usable); `ExpiryTimelinesSocketTest` (section 2a over sockets, with the manual clock and the
  paused stage); `RedisCliTest` and `JedisTest` cases for `SET ... EX`, `TTL`, `PERSIST`;
  `CreditsTest.aSetWithAnExpiryNeverReturnsMoreThanItTook`.
- A heap histogram with 1,000,000 keys with and without expiry; numbers to the results log.

### Step 4.2: counters and `MGET`

Code: `INCR`, `DECR`, `INCRBY`; the credit reserve for counters; `Result.Array`, `MGET`, its
`ReplyCodec` encoding; `scripts/bench-multikey.sh`.

Tests:

- `IntegerParsingTest.onlyRedisCanonicalIntegersAreAccepted` (every string in section 5, both as an
  argument and as a stored value).
- `CounterTest`: section 6's table; `incrementsThatOverflowFailAndChangeNothing` (both ends);
  `incrErrorOnAPendingValueDependsOnIt`; `incrKeepsTheTtl`; `incrOfAnExpiredKeyStartsAtZeroWithoutTtl`.
- `MgetTest`: `mgetDependsOnTheHighestPendingSeqItRead`; repeated keys; expired keys; whole-reply
  error after a failure.
- `ExpiryProperties.modelAgrees` extended with counters and `MGET`.
- Server, both layers: `CounterCommandsTest`, `MgetCommandsTest`, `CreditsTest.anIncrementThatGrowsItsValueNeverReturnsMoreThanItTook`
  (inline `INCR k` on a 19-digit value); redis-cli and Jedis cases.
- `bench-multikey.sh`: section 8's measurement for `EXISTS`, `DEL`, `MGET` on both layers and
  Redis; numbers to the results log.

### Step 4.3: `MSET`

Code: `MSET` in the codec and executor; duplicate handling; compat cases; docs; the section's
closing runs.

Tests:

- `MsetTest`: `oneSeqOneRecordOneReply`; `aKeyNamedTwiceTakesItsLastValue`;
  `failureInsideAnMsetLeavesNoKeySet` (fail at the `MSET`'s seq: every key old, and fail at seq + 1:
  every key new); `msetClearsTtls`; `readOnlyRejectsMset`.
- `MsetConcurrentReadersTest` (engine): random sessions interleave `MSET` of 2 to 10 keys (all with
  one unique value id) and `MGET` of the same keys, with random releases and one failure; every
  `MGET` reply is all one id, or `-UNCERTAIN`; counted steps, no real time.
- `MsetConcurrentReadersSocketTest` (server, both layers): 4 writer and 4 reader connections, 5,000
  operations each, a commit delay of 1 ms and one failure at a random seq; every `MGET` reply holds
  one id for all keys, or is an error; bounded by operation counts, with a time limit.
- `ExpiryProperties.modelAgrees` extended with `MSET`.
- Jedis `mset`/`mget`; redis-cli; history-checked runs with a failure in the middle of an `MSET`.
- Closing: `scripts/planted.sh` full run, `scripts/compat.sh` on both layers, `scripts/ci.sh
  --publish`.

### Manual console additions

```
clock                 the executor's time and the wall clock
clock freeze          stop the manual clock at its current time
clock advance <ms>    move it forward
clock back <ms>       move it backward (to watch the floor hold)
clock real            follow the wall clock again (the default)
expire                run expiry slices now and print what they removed
```

`status` also prints the volatile-set size and each overlay entry's `at`.

## 10. Comparing with Redis without flaky tests (scripts/compat.sh)

- **TTL equality only where rounding absorbs the delay**: `SET k v EX 1000` then `TTL k` is 1000 on
  both as long as less than 500 ms pass between the two commands; cases are a single pipelined
  write.
- **PTTL never compared byte for byte**: a case may declare an integer reply "within [x − 1000,
  x]", and `CompatCompare` compares such replies by range. Everything else stays byte for byte.
- **Expiry that must have happened**: `SET k v PX 1`, a 50 ms pause step in the case, then `GET`,
  `EXISTS`, `TTL` (-2). Deterministic once the key is past its time on both servers.
- **Overflow cases far from the time-dependent boundary**: `EX 9223372036854775` (fails on both) and
  `EX 9223370000000` (accepted on both); the exact boundary is tested only in the engine with
  `ManualClock`.
- **No case depends on a key expiring between two commands of the same case**; the last-millisecond
  rule (`PTTL` 0) is tested in the engine only.
- New cases: every row of sections 5 and 6 that does not depend on time, the unsupported options
  (listed as differences), `MSET`/`MGET` arity, duplicates and replies.

## 11. History checker changes

- `HistoryChecker.Op` gains `time`, the command's executor time; the executor reports it in the
  reply slot next to `position` (test hook only).
- The state is per key (value, `at`). A write computes `at` from its command and its own time
  (relative times are resolved with the write's time, never the read's). A read at (p, t) is judged
  on the state at (p, t).
- New check: in execution order (position, then client order), times never decrease.
- "What it read was last written at or after F" counts the last write to the key whether or not
  it has expired by the read's time: a nil from an expired write at or after F is as forbidden as
  its value.
- New commands: `SET` with options, `EXPIRE`, `PEXPIRE`, `PERSIST`, `TTL`, `PTTL`, `INCR`, `DECR`,
  `INCRBY`, `MGET`, `MSET`. A write-class command without a seq is legal only when the model says it
  changes nothing at its (p, t) (`NX`/`XX` not met, absent key, nothing to persist, counter error).
- `MSET`: one seq; all its keys change at that seq.
- Self-tests (`HistoryCheckerTest`): hand-written histories that must be rejected: a nil from an
  expired write at or after F; an `MGET` with mixed old and new `MSET` values; times that decrease;
  an `INCR` result computed from a value at a different position.

ADR-005 (Day 7) inherits this: its "injected clock for expiry" is this `ManualClock` and these times.

## 12. Planted bugs

Patch files in `scripts/planted/`, listed in `bugs.tsv` (E for expiry and Section 4). "L" variants
run the same patch against the event loop where the test is a server test.

| Bug | What the patch does | Must fail | Step |
|---|---|---|---|
| E1 | A read of an expired pending entry records no dependency (it returns nil as if the overlay were empty) | `ExpiryVisibilityTest.readOfAnExpiredPendingValueDependsOnItsWrite` | 4.1 |
| E2 | The clock is read once per key lookup instead of once per command | `ClockTest.oneCommandSeesOneTime` | 4.1 |
| E3 | `MSET` is executed as one write per key (one seq each) | `MsetTest.failureInsideAnMsetLeavesNoKeySet` | 4.3 |
| E4 | A plain `SET` keeps the key's existing `at` | `SetOptionsTest.plainSetClearsTheTtl` | 4.1 |
| E5 | Active expiry has no budget: a slice runs until no expired key is left | `ActiveExpiryTest.oneSliceExaminesAtMostTheBudget` | 4.1 |
| E6 | The idle executor parks with no time limit even when keys can expire | `ActiveExpiryTest.anIdleExecutorRemovesExpiredKeys` | 4.1 |
| E7 | No floor: the executor uses the raw clock reading | `ClockTest.aKeySeenExpiredStaysExpiredWhenTheClockGoesBack` | 4.1 |
| E8 | A failed `INCR` replies with no dependency | `CounterTest.incrErrorOnAPendingValueDependsOnIt` | 4.2 |
| E9 | Increments use unchecked `+` | `CounterTest.incrementsThatOverflowFailAndChangeNothing` | 4.2 |
| E10 | The integer parser accepts a leading `+` and leading zeros | `IntegerParsingTest.onlyRedisCanonicalIntegersAreAccepted` | 4.2 |
| E11 | Cleanup removes an expired committed entry even when its key has an overlay entry | `ActiveExpiryTest.aKeyWithAPendingWriteIsNeverRemoved` | 4.1 |
| E12 | `EXPIRE` stores the relative time | `ExpireTest.expiryIsStoredAsAnAbsoluteTime` | 4.1 |
| E13 | `MGET`'s dependency is its last key's, not the highest | `MgetTest.mgetDependsOnTheHighestPendingSeqItRead` | 4.2 |
| E14 | `MSET` with a repeated key keeps the first value | `MsetTest.aKeyNamedTwiceTakesItsLastValue` | 4.3 |
| E15 | `TTL` rounds down | `TtlTest.ttlRoundsToTheNearestSecondLikeRedis` | 4.1 |
| E16 (+L) | Counter credit is the request bytes only | `CreditsTest.anIncrementThatGrowsItsValueNeverReturnsMoreThanItTook` | 4.2 |
| E17 | `SET NX` treats an expired pending entry as present | `ExpiryVisibilityTest.setNxOnAnExpiredPendingValueSets` | 4.1 |
| E18 | Commit application skips a `Put` whose `at` has passed | `ActiveExpiryTest.commitApplicationIgnoresTheClock` | 4.1 |
| E19 (+L) | The codec turns `MSET` into one `SET` command per pair (server variant of E3) | `MsetConcurrentReadersSocketTest.everyMgetSeesOneMset` | 4.3 |

`ExpiryProperties.modelAgrees` should also catch E1, E2, E4, E7, E11, E15, E17 and E18; each still
has its deterministic example test, because `planted.sh` names one test per bug.

## 13. Amendments to accepted ADRs, if this ADR is accepted

- **ADR-003, section 1:** add *time* and *state at (p, t)* (section 1 above); "every result equals
  the state at its command's position" becomes "... position and time".
- **ADR-003, section 2:** "the highest pending seq among the entries it actually read" includes
  entries found expired; rows for no-op `SET NX`/`XX`, `EXPIRE`, `PERSIST` and failed counters.
- **ADR-003, invariant 2:** committed state is compared with the model on the visible state at the
  executor's time, because cleanup removes expired entries without a seq.
- **ADR-003, section 1 ("seq"):** "each command that changes data" means visible data; removing an
  expired entry changes none.
- **ADR-002, section 1:** the control inbox gets no timer events; active expiry uses a timed park
  (section 4).
- **ADR-002, section 4:** write credit is the larger of request bytes and the most the command can
  stage (section 6).

## 14. Manual test at the end of Section 4

Three terminals: the manual server (console), window A and window B (`redis-cli -p 6380`).

1. Console: `./gradlew -q --console=plain :server:manualServer`. Wait for the listening line.
2. A: `SET k v EX 100`, then `TTL k`. Expect `OK`, then `100`. `PTTL k` gives a number just under
   100000.
3. A: `SET k v2`, then `TTL k`. Expect `-1` (a plain `SET` clears the TTL).
4. A: `SET k v PX 100`; wait a second; B: `GET k`, `EXISTS k`, `TTL k`. Expect nil, `0`, `-2`.
5. Console: `clock freeze`. A: `SET t v EX 10`. Console: `clock advance 9000`. B: `TTL t` → `1`.
   Console: `clock advance 1001`. B: `GET t` → nil. Console: `clock back 5000`. B: `GET t` → still
   nil (the floor). Console: `clock real`.
6. **Expired before its commit.** A: `SET k v1`. Console: `pause`. A: `SET k v2 PX 10` (A waits).
   Wait a second. B: `GET k` (B waits too: it read the pending write, though it has expired).
   Console: `status` shows the pending seq, the overlay entry with its `at`, and one held reply on
   each connection. Console: `fail`. A gets `(error) UNCERTAIN ... outcome of this write is
   unknown`; B gets `(error) UNCERTAIN ... depended on ...`. B: `GET k` → `"v1"`. Restart the manual
   server before going on (it is read-only now).
7. **Counters.** A: `SET n 5 EX 100`, `INCR n` → 6, `TTL n` → about 100, `INCRBY n -10` → -4,
   `SET big 9223372036854775807`, `INCR big` → `(error) ERR increment or decrement would overflow`,
   `GET big` → unchanged. `SET s 007`, `INCR s` → `(error) ERR value is not an integer or out of
   range`.
8. **MSET is one write.** Console: `pause`. A: `MSET a 1 b 1 c 1` (waits). B: `MGET a b c` (waits).
   Console: `status`: one pending seq with three keys. Console: `release`. A gets `OK`; B gets 1, 1,
   1. Then console `pause`; A: `MSET a 2 b 2 c 2`; B: `MGET a b c`; console `fail`. Both get
   `UNCERTAIN` errors; B: `MGET a b c` → 1, 1, 1 (none of the 2s).
9. **Duplicates and arity.** A: `MSET x 1 y 2 x 3`, `MGET x y x` → 3, 2, 3. `MSET x` → `(error) ERR
   wrong number of arguments for 'mset' command`.
10. **Unsupported options.** A: `SET k v KEEPTTL` → `(error) ERR SET option KEEPTTL is not
    supported`; `EXPIRE k 10 NX` → `(error) ERR EXPIRE option NX is not supported`; `SET k v NX XX`
    → `(error) ERR syntax error`.
11. **Active expiry.** Console: `clock freeze`. A sends, with
    `redis-cli -p 6380 --pipe` or a loop, 100,000 `SET e:<i> v PX 1000`; console `clock advance
    2000`; `status` shows the volatile-set size; type `expire` a few times and watch it fall by at
    most 32 per slice; meanwhile B: `PING` answers at once. Console `clock real`; within a few
    seconds `status` shows the set shrinking on its own.
12. Repeat steps 2 to 9 with `--args='--server threads'`.

## Questions for the owner

| # | Question | Recommendation |
|---|---|---|
| Q1 | Is removing an expired key a write (seq and log record)? | No. The absolute time in the record is enough; logging removals would turn reads into writes. |
| Q2 | Which clock? | Wall-clock ms with a floor that never goes back, plus logs on jumps. A monotonic clock does not mean the same thing after a restart or on another node. |
| Q3 | Is a key live in its last millisecond (`PTTL` 0)? | Yes, as Redis: live while now ≤ `at`. |
| Q4 | How does active expiry wake an idle executor? | A timed park in the existing loop. No timer thread, no new wake-up path. |
| Q5 | Budgets for active expiry? | 32 keys per slice; a slice every 100 commands under load; a 100 ms tick when idle. All configuration. |
| Q6 | Credit for writes that can grow (counters)? | Take the most they can stage at admission, so the executor never waits. |
| Q7 | Limit the number of keys per command now? | No. One 1M-key command stalls others for about as long as it does in Redis; write it down as a known limit and measure again in step 4.2. |
| Q8 | Error text for unsupported options? | `-ERR SET option KEEPTTL is not supported`, `-ERR EXPIRE option NX is not supported`, after Redis's own syntax checks. |
| Q9 | Memory layout for TTLs? | A wrapper only for keys with a TTL (about 36 to 40 bytes each, measured in 4.1); keys without one cost nothing extra. |
| Q10 | Guard against an earlier clock after a restart (Section 6)? | Yes, partly: each WAL record carries its command's time and recovery starts the floor at the highest one. Decide in ADR-004. |
| Q11 | Add `DECRBY` (one line on top of `INCRBY`)? | Not in Section 4; it stays an unknown command, so the scope stays as planned. |
