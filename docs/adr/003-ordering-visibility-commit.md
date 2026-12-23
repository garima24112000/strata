# ADR-003: Ordering, visibility and commit

Purpose: the order in which commands execute, what each command can see, when its reply may
leave, and what happens when a write cannot be persisted.

- Status: Accepted (2026-12-18)
- Date: 2026-12-17
- Step: 2.1 (design only; built in steps 2.2 to 2.4; the WAL joins in Section 6, cache-miss reads
  in Section 9); 4.1 (amended by [ADR-009](009-expiry-counters-mset.md), section 13: time and expiry); 5.2
  (amended by [ADR-010](010-lists-hashes.md): lists and hashes); 6.2 (amended by [ADR-004](004-write-ahead-log.md): `--durability`, section 8)
- Issues: B1 (ordered execution, gated replies, pending overlay), B2 (persistence failure)

## Context

Commands execute on one executor thread (ADR-002) and never wait for the disk. A write is
persisted later, by the commit stage. Two things must still hold:

- **Pipelining keeps its meaning.** A client that sends `SET k v2` and `GET k` back to back must
  get `v2`, even though the `SET` is not yet persisted when the `GET` executes.
- **No client sees a value whose write later fails** (B1, B2). If another client could read `v2`
  before it is persisted, and persisting it then fails, that client would have seen a value that
  never existed.

Execution therefore cannot wait, but replies can. This ADR defines the order, what each command
reads, the dependency that makes its reply wait, and the failure cascade. It must be built and
tested before any SSTable code (B1 gates Section 6; B2's core gates Section 8). It also settles
two open questions from the decision log: how commit gating is tested before the WAL exists
(section 8), and what "a value whose write later fails" means under `everysec` (section 5).

Two rules from elsewhere apply: ADR-002 gives the executor sole ownership of everything defined
below; ADR-005 (Day 7) will check histories in seq order with outcomes OK, REJECTED and
UNCERTAIN, so this ADR must say what position each command has in that order.

## Options

### A. Visibility of a write that is not yet committed

1. **Pending overlay plus gated replies** (the plan's choice). Writes go into an overlay above
   committed state; every read sees both and records what it saw; a reply leaves only when what
   it saw is committed. Pipelines keep their meaning; nothing uncommitted reaches a client; a
   failure discards the overlay. Cost: a read of a hot key with a pending write waits about one
   commit, and replies on one connection queue behind each other.
2. **Write straight into committed state; gate replies only.** Simpler reads, but then committed
   state holds values that may fail, so failure needs an undo log, and Section 8 would flush
   uncommitted data into SSTables.
3. **Execution waits for commit.** Correct and simple, but one fsync stalls every client: the
   design ADR-002 exists to avoid.
4. **Each connection sees its own pending writes; others see committed state only.** Another
   client's `GET` would return `v1` at once instead of waiting. But a connection with its own
   pending write at seq 12 must also see another's pending write at seq 11 (its read sits after
   both in seq order), so the overlay is needed anyway, and every read's position in the history
   becomes connection-dependent. Rejected for its complexity; option 1's extra latency is
   measured instead (plan's measurement plan: "read latency added by commit gating").

### B. What a read depends on

1. **The highest pending seq among the entries it actually read** (chosen). A read of a key with
   no pending write leaves at once.
2. **The highest seq assigned so far.** Simpler, but every read behind any pending write waits,
   so a hot write key would slow reads of every other key.

### C. Does a write that changes nothing get a seq? (question 1, decided)

1. **No.** `DEL` of a missing key is treated as a read: its reply depends on what it observed.
   No log record and no commit wait. In read-only mode it is still rejected, because it is a
   write-class command (section 6).
2. **Yes.** Every write-class command gets a seq and a log record. Uniform, but it logs and waits
   for nothing, and a no-op caught by a failure gets an "outcome unknown" error for an outcome
   that is in fact known.

Chosen: 1.

### D. How several pending writes to one key are held

1. **A seq-ordered pending log plus a per-key index of the latest entry** (chosen). Commits apply
   log entries in seq order; reads use the index. Each step is O(1).
2. **Only the latest pending value per key.** Wrong: with seq 11 `v2` and seq 12 `v3` pending, a
   commit through 11 must put `v2` into committed state, and if 12 then fails, `v2` must remain.
3. **A per-key queue of pending values.** Correct, but a commit has to find each key's queue,
   and multi-key writes (Day 4) span several queues.

### E. Failure scope

1. **Prefix failure** (chosen, plan): failing seq F fails F and everything after it. The log
   stays a prefix of seq order, so recovery replays a prefix.
2. **Fail only the write that failed.** Later writes could commit past a hole, so recovered state
   would not be any prefix of seq order, and a later write could depend on the failed one.

The restart question (option set in section 7) and the commit levels (section 5) have their own
options below.

## Decision

### 1. Definitions

All of these are owned and changed by the executor thread only (ADR-002). No other thread reads
them; other threads learn about them only through replies and events.

| Term | Definition | Changed when |
|---|---|---|
| **seq** | A 64-bit number given to each command that changes data, at execution, equal to the previous one plus 1. Section 6 continues from the last recovered seq. A command that changes nothing gets none. "Changes data" means visible data: removing an expired entry changes none and gets no seq (ADR-009, section 3). | Each data-changing write is executed. |
| **time** (T) | The executor's time when a command executes: one floored clock reading per command (ADR-009, section 1). Never decreases in execution order; fixed at execution, like the position. | Each command is executed. |
| **expiry** (`at`) | An absolute time in epoch milliseconds stored with a value, or none. A value with expiry `at` is live at time t when t ≤ `at`, and expired when t > `at`. | A write sets or clears it. |
| **last assigned** (L) | The highest seq given so far. | With each seq. |
| **position** | Where a command sits in the history (ADR-005). A write's position is its seq. Any other command's position is L at the moment it executed. | Fixed at execution. |
| **commit point** (C) | The highest seq such that every write with seq ≤ C has been reported committed by the commit stage, and the executor has moved those writes into committed state. Never decreases. | The executor processes a "committed through" report. |
| **failure point** (F) | The first seq that failed; unset until a failure. Once set it never changes, and C = F − 1 forever. | The executor processes a "failed from" report. |
| **committed state** | The data that results from applying every write with seq ≤ C, in seq order. Section 2: a hash map; Section 6 on: memtables, then SSTables. Memtables never hold anything else. | C advances. |
| **pending log** | The writes with C < seq ≤ L, in seq order; each entry holds its seq, its command's time, its effects (`Put` of a value with its expiry, `Delete`, `Expire` of an existing string, `ListWrite` or `HashWrite`; ADR-009, section 7; ADR-010, section 1) and its size. Record times never decrease along the log (ADR-009, E-4). | A write executes (append); C advances (remove from the head); failure (cleared). |
| **pending overlay** | An index over the pending log: for each key that a pending write touches, the latest pending entry for it (seq and value or tombstone). For a list or hash the entry is the latest seq, the resulting header, and the pending pushes (runs) or changed fields, each with its own seq, over the committed value (ADR-010, section 2). | Same as the pending log. |
| **dependency** (d) | The seq that must be committed before a command's reply may leave as a success: for a write, its own seq; for anything else, the highest seq among the overlay entries it read, **including entries it found expired** (ADR-009, section 2), or none (0). | Fixed at execution. |
| **reply slot** | One per admitted command: its result (or "not yet filled", for Section 9's cache-miss reads), its dependency, and its kind (write, read, other). | Created and filled at execution. |
| **reply gate** | Per connection: its slots in command order. The head slot is released when it is filled and either d ≤ C (its result is sent) or F is set and d ≥ F (an error is sent). Release stops at the first slot that cannot go. | A slot is filled; C advances; F is set. |
| **read-only mode** | Set together with F. Write-class commands are rejected without a seq. | F is set. |

"State at position p" means committed state plus the pending writes with seq ≤ p, in seq order.
"State at (p, t)" is that state with every value expired at time t removed (ADR-009, section 1).
After a failure at F, every write with seq ≥ F is removed from the history, so the state at any
position p ≥ F is the state at F − 1 (but see section 7 for what a restart may bring back).

Every command executes against committed state plus the overlay at its time T, which is exactly the
state at (L, T). So **every result equals the state at its command's position and time**.

### 1a. Keys and values

**Keys** are a wrapper class, `Key`, around a byte array: equality and hash code are by content
(the hash is computed once), and `Key` is `Comparable<Key>` (unsigned lexicographic order, equal
exactly when the contents are equal). The comparison matters for safety, not ordering: Java's
`HashMap` turns a bucket with many colliding keys into a balanced tree ordered by `compareTo` when
the keys are mutually comparable. A client that chooses keys whose hashes collide therefore gets
O(log n) lookups in that bucket instead of a list scanned in O(n). The committed map, the overlay
and every later key index use `Key`.

**Who may hold or change key and value arrays.**

- The server creates each key and value array fresh from the parser's output (ADR-008: values are
  copies, never slices of the input buffer) and hands it to the engine in a `Command`. From then
  on the engine owns it: the server keeps no reference that it reads or writes again.
- Nothing ever changes a key or value array after it has been handed over. The engine does not
  copy them; the same value array is shared by the overlay, the pending log, committed state, the
  commit record and every reply that returns it.
- Replies expose value arrays to the connection layer for reading only: it encodes from them and
  never writes to them. `Key` does not expose its array at all (only a copy).
- Section 6's WAL serializes from these arrays on the commit thread; that is reading, so it is safe
  without locks, because nothing writes them.

### 2. The dependency of each kind of command

| Command | Gets a seq? | Dependency | Success reply | If the reply's dependency is at or after F |
|---|---|---|---|---|
| A write that changes data (`SET k v`; `DEL k` where `k` exists, committed or pending) | yes, s | s | `+OK`, `:1` | `-UNCERTAIN` (the write's outcome is unknown) |
| `DEL k1 k2 ...` where at least one key exists | yes, one seq for the whole command (one log record from Section 6) | s | `:n` | `-UNCERTAIN` |
| A read of a key with a pending write (`GET k`, overlay has seq p) | no | p | the pending value | `-UNCERTAIN` (it depended on a failed write) |
| A read of a committed key with no pending write | no | none | the committed value | — (never depends on F) |
| A read of a key with a pending delete (overlay has a tombstone at seq t) | no | t | nil (`$-1`; `EXISTS` counts 0) | `-UNCERTAIN` |
| A multi-key read (`EXISTS k1 k2`) | no | the highest pending seq among the keys it read, or none | `:n` | `-UNCERTAIN` |
| A write that changes nothing (`DEL k`, `k` absent and no pending entry) | **no** | none | `:0` | — |
| `DEL k` where `k` is absent only because of a pending delete at seq t | no | t | `:0` | `-UNCERTAIN` |
| A command that touches no data (`PING`, `ECHO`, `QUIT`, unknown command, wrong arity) | no | none | `+PONG`, the echo, `+OK`, `-ERR ...` | — |
| Any write-class command in read-only mode | no | none | — | `-READONLY` (rejected; never executed) |
| A pop that removes something (`LPOP`, `RPOP`; ADR-010, section 3) | yes, s | s | the element, or an array | `-UNCERTAIN`: the popped value is not sent |
| `HSET` (always), `HDEL` that removes a field, a push | yes, s | s | `:n` | `-UNCERTAIN` |
| A pop of an absent key or with count 0, `HDEL` of absent fields | no | the key's pending seq, or none | nil, an empty or null array, `:0` | `-UNCERTAIN` |
| Any command that finds a value of another type (`WRONGTYPE`) | no | the key's pending seq, or none: the error is a fact about that value | `-WRONGTYPE ...` | `-UNCERTAIN` |
| A write-class command that changes nothing: `SET NX` on a live key, `SET XX` on an absent one, `EXPIRE`/`PEXPIRE`/`PERSIST` of an absent key, `PERSIST` of a key without expiry, a counter that fails (ADR-009, section 2c) | no | the highest seq among the overlay entries it consulted, or none | nil, `:0` or the error | `-UNCERTAIN` |

Why a no-op write may skip the seq: its result equals the state at its position (as for any
read), and it changed nothing, so there is nothing to persist and nothing that can fail. Its
reply waits only for the write it observed, if any. For the history checker (ADR-005), an OK
write-class command without a seq is a read at its position.

Why a read of a committed key may leave at once even if writes to other keys are pending: its
result is the state at every position from C to L for that key, because no pending write
touches it. If a pending write fails, that is still the state at F − 1. So no failure can make
the result wrong.

Error texts (question 7, decided):

- `-UNCERTAIN persistence failed at seq <F>; the outcome of this write is unknown` (writes at or
  after F);
- `-UNCERTAIN persistence failed at seq <F>; this reply depended on a write at or after it`
  (other replies with d ≥ F);
- `-READONLY persistence failed at seq <F>; no writes are accepted until restart` (rejected).

### 3. Several pending writes to the same key

Seq 11 `SET k v2`, seq 12 `SET k v3`, seq 13 `DEL k` all pending, C = 10, committed `k = v1`:

| | Pending log | Overlay | Committed | `GET k` returns, depends on |
|---|---|---|---|---|
| After execution | 11: k→v2; 12: k→v3; 13: k→tombstone | k → (13, tombstone) | k = v1 | nil, 13 |
| Committed through 11 | 12: k→v3; 13: k→tombstone | k → (13, tombstone) | k = v2 | nil, 13 |
| Committed through 13 | empty | empty | k absent | nil, none |
| Or: failed from 12 (after 11 committed) | empty | empty | k = v2 | v2, none |

The rule when C advances to S: while the head of the pending log has seq ≤ S, remove it, apply
each of its effects to committed state (an `Expire` effect needs the key's committed entry to exist,
which ADR-009's removal rule guarantees; its absence is a bug that stops the server), and remove a
key from the overlay only if the overlay's
entry for that key has this same seq (a later pending write to the key keeps it there). If a later
pending write keeps a list or hash there, the runs or fields that carry this seq are removed from it:
they are now read from committed state (ADR-010, section 2). Then
return the entry's pending-write credit (ADR-002). A multi-key entry is applied as one step, so no
reader ever sees half of it (the executor is the only reader in Section 2; Section 9's pinned
versions are published only between steps).

### 4. The reply gate on one connection

Replies on one connection leave in command order, because RESP2 has no request ids: the client
matches replies to commands by position. So a fast reply waits behind a slow one on the same
connection:

```
connection A sends:  SET k v2   PING    GET other    (other is committed, no pending write)
executes as:         seq 11     —       —
slots:               [d=11]     [d=0]   [d=0]
C = 10:              held       held    held         PONG and the value are ready but wait
C = 11:              +OK        +PONG   value        all three leave, in order
```

Across connections there is no such wait: connection B's `PING` leaves at once. The wait on A is
head-of-line blocking that the protocol forces; with a commit stage that commits within one
group-commit interval, it costs about one commit.

The executor finds the gates to release without scanning every connection: it keeps the
connections whose head slot is waiting in a priority queue by that slot's dependency, and on each
advance of C pops those with dependency ≤ C.

### 5. Commit levels

The commit point means different things at different levels. The executor does not know which;
the commit stage decides when to report.

| Level | "Committed through s" means | Exists from |
|---|---|---|
| none (Sections 2 to 5) | The commit stage has accepted s. Nothing is written anywhere; a restart loses everything. | Section 2 |
| `always` | The WAL record of every write ≤ s is written and fsynced. | Section 6 |
| `everysec` | The WAL record of every write ≤ s has been written to the operating system (`write` returned). It is fsynced later; ADR-004 tracks the durable point D ≤ C and caps the unsynced bytes at B. | Section 6 |

**The question: under `everysec` a reply leaves before fsync. What if that fsync fails?**

By then the write is committed (C ≥ its seq): its `+OK` has left, and other clients may have read
its value. That cannot be undone. Options:

1. **Keep what was acknowledged; stop.** A failed fsync is a failure from C + 1: every write not
   yet written gets `-UNCERTAIN`, and the node goes read-only. The acknowledged writes in (D, C]
   stay readable until restart, but may be missing after it. The guarantee says so plainly.
2. **Hold reads of unsynced keys until fsync.** This makes `everysec` reads wait for fsync, which
   gives up most of what `everysec` is for.
3. **Stop serving reads as well after a failed fsync.** Stops values from spreading further but
   cannot recall those already read, and costs availability.

Decided: 1. "No client ever observes the value of a failed write" then means: under `always`,
a write that failed to be written or synced; under `everysec`, a write that failed to be written.
A failed fsync under `everysec` is a durability failure of acknowledged writes, limited to B
bytes, not a visibility failure.

Wording for `guarantees.md`. **Not claimed there yet**: a claim needs its passing test,
which comes with the WAL in Section 6.

- **`always`:** "A write is acknowledged only after its log record has been written and synced to
  disk. If writing or syncing the record of the write at seq F fails, that write and every later
  write receive an error saying their outcome is unknown, every reply that depended on any of
  them is an error, no client receives a value written at or after F, and the server accepts no
  writes until it is restarted. Writes before F are not affected."
- **`everysec`:** "A write is acknowledged, and other clients can read its value, once its log
  record has been written to the operating system; the record is synced to disk later. If writing
  the record of the write at seq F fails, the same holds as under `always`. If a later sync
  fails, writes not yet written receive the outcome-unknown error and the server accepts no
  writes until it is restarted. Writes already acknowledged stay readable until the restart, but
  up to B bytes of them may be missing after it, even if only the process restarted. Clients may
  therefore have read values that are missing after the restart."

The `everysec` wording narrows the plan's process-crash guarantee ("no acknowledged write lost
under always or everysec"): after a failed fsync, a process restart alone can lose acknowledged
`everysec` writes, because the operating system may have dropped the unsynced pages. That
narrowing was decided as question 2.

### 6. Failure at seq F

The commit stage reports "failed from F" with F = (the highest seq it reported committed) + 1, so
F is the lowest seq whose commit is not known. The executor checks that the highest progress it
has read is exactly F − 1 (anything else stops the server; see below), moves C to F − 1 if it is
not there yet, then:

| What | Outcome |
|---|---|
| Writes with seq < F | Committed (C = F − 1). Their replies leave as successes, in gate order. |
| The write at F, and every write after it already executed | Removed from the pending log and overlay, never applied. Reply `-UNCERTAIN`. History: UNCERTAIN (seq assigned, outcome unknown; ADR-005). |
| Replies that depend on F or later (reads of pending keys, no-ops that observed a pending delete) | `-UNCERTAIN` (the depended-on variant). They carry no value. |
| Replies with no dependency, or a dependency below F | Unaffected; they leave as computed, in gate order. |
| Commands admitted but not yet executed (in the executor inbox) | Executed after the failure, in read-only mode: write-class commands get `-READONLY` with no seq (history: REJECTED); reads see committed state at F − 1 with no dependency. |
| Later commands | The same, until restart. |
| Pending-write credit (ADR-002) | Returned for every discarded write at once, so waiting readers move on and get `-READONLY`. |
| The commit stage | Reports nothing more. Any later report is a contract violation: the server stops. |

After a failure, every slot has d ≤ F − 1 = C or d ≥ F, so every held reply leaves at once.

**Coalescing never hides or reorders a failure.** The control inbox keeps commit progress as one
value (the highest "committed through" reported), but a failure in a separate field that is set
once and never overwritten or merged with progress. Each time the executor looks at the control
inbox it reads the failure field first and the progress value second, and always acts in the same
order: if a failure F is present, it applies the progress value it has read, then the failure;
otherwise it applies the progress value. A stage reports "failed from F" only after its last
"committed through", and F is that value plus 1 (contract, section 8). Because the failure is read
before the progress value, every progress report made before the failure is visible by the time
the failure is seen, so the progress value read must be exactly F − 1. Coalescing can drop
intermediate progress values, which are implied by later ones, but it can never drop the failure,
never let C pass F − 1, and never make the executor see the failure before the progress that
preceded it.

The executor never derives commits from a failure report. If the progress value read is not exactly
F − 1, that is a contract violation and the server stops: a value at or above F claims a commit the
failure denies, and a value below F − 1 would mean writes between it and F that no stage reported
committed. Treating those as committed would acknowledge writes whose outcome is unknown. Example:
5 writes, "committed through 1", then "failed from 4": writes 2 and 3 were never reported committed,
so the server stops instead of sending `+OK` for them. (A failure at the first seq after the commit
point, with no progress reported since, is the case F − 1 = C and is accepted.)

A failed write is never retried as success: the stage never reports a seq as committed after
reporting it failed, and the executor would stop if it did (invariant 7).

### 7. The restart trap

After a failure at F, read-only mode serves the state at F − 1: a `GET k` returns `v1` even
though the client's own `SET k v2` at F was executed. But the bytes of F (and later writes) may be
on disk: the write may have succeeded and only the fsync failed, or the error may have been
reported for a record that reached the disk. A restart that replays the WAL can then bring F back,
and `GET k` returns `v2`.

Is that consistent with "reads match the state at their position"? Not if the positions are taken
literally: a read served in read-only mode has a position p ≥ F (L at its execution), and the
state at p would then include F after all. Options:

1. **Accept it and say where recovered writes sit in the history.** Writes at or after F that
   recovery brings back are placed at the restart, after every read served in read-only mode, not
   at their seq. This is legal for an UNCERTAIN write, which may take effect at any time after it
   was sent, including after later reads. ADR-005's checker needs one rule for this: after a
   failure, positions in the read-only period mean "state at F − 1", and recovered writes ≥ F are
   serialized at the restart. Costs nothing at run time; the surprise is documented.
2. **Make the failure durable so recovery never brings F back.** On failure, write a marker
   "failed from F" (in the manifest or a separate file, synced), and have recovery stop before F.
   But the disk has just failed; the marker write may fail too, and then option 1 applies anyway.
   It also discards records that may be perfectly intact.
3. **Refuse reads after a failure.** No read can then contradict a later recovery, but the node
   is fully unavailable instead of read-only, against the plan's failure policy.
4. **Refuse to start after a failure until an operator decides** (truncate at F, or keep). Safe,
   but needs the failure recorded durably (option 2's problem) and manual work every time.

Decided: 1 now, recorded in ADR-005 when it is written, with option 2 as a possible later
hardening (question 3, decided). Either way the restart itself is visible: the node was read-only, and
clients that got `-UNCERTAIN` were told the outcome was unknown.

### 8. The commit stage, and how tests and the manual test control it

The interface (in `engine`, ADR-002), which the WAL implements in Section 6:

```java
public interface CommitStage extends AutoCloseable {
    /** Once, before the first submit. */
    void start(CommitListener listener);
    /** Executor thread only. Records arrive in seq order with no gaps. Never blocks. */
    void submit(CommitRecord record);
    /** After the executor's last submit (shutdown, ADR-002). Commits or fails what was submitted. */
    void close();
}

/** Implemented by the executor. Called on the stage's thread; must not block (posts to the control inbox). */
public interface CommitListener {
    void committedThrough(long seq);
    void failedFrom(long seq, Throwable cause);
}

/** seq, its command's executor time (ADR-009), the write's effects (engine types, no RESP), and its size in bytes. */
public record CommitRecord(long seq, long time, List<Effect> effects, long bytes) { }
```

The contract every implementation must meet, checked by one shared contract test
(`CommitStageContract`), which Section 6 runs against the WAL too:

1. Reports are in increasing order: `committedThrough` values strictly increase.
2. `committedThrough(s)` only for s ≤ the highest seq submitted.
3. `failedFrom(F)` at most once, with F = the last committed report + 1; nothing after it.
4. `submit` never blocks and never calls the listener on the caller's thread.
5. If every record can be committed, every submitted record is eventually reported.

Implementations:

| Implementation | Where | Use |
|---|---|---|
| `ImmediateCommitStage` | `engine` main | Production in Sections 2 to 5: one platform thread reports "committed through" the latest submitted seq each time it wakes. Persists nothing; the README says so. |
| `ControllableCommitStage` | `engine` test fixtures | Tests and the manual server. Never on a production classpath. |
| WAL commit stage | `engine` adapter over `storage` (Section 6) | Production from Section 6. |

`ControllableCommitStage` controls. Controls report to the listener on the calling thread (the test
thread or the console) before they return, so a test that then calls the executor's `call` sees
their effect; automatic commits in running mode are reported on the stage's own thread, because
`submit` must not call the listener on the executor's thread (contract 4). All reports are made
under the stage's lock, so they keep one order whichever thread makes them.

- `pause()` / `resume()`: hold every submitted record / go back to committing each batch as it
  arrives (the default).
- `releaseThrough(seq)`: commit every submitted record up to seq (records not yet submitted are
  committed when they arrive, up to that seq).
- `delay(Duration)`: in running mode, wait this long before reporting each batch.
- `failAt(seq)`: when commits reach seq, report "committed through seq − 1", then "failed from
  seq". `failNow()` fails from the lowest record not yet committed.
- For tests: `awaitSubmitted(seq, timeout)`, `highestSubmitted()`, `highestReported()`.

Tests also need to know when the executor has processed everything sent to it. The executor gets
`call(task)`, which runs a read-only task on the executor thread and returns its result. It goes
through the command inbox, so it runs after every command submitted before it, and after every
control event posted before it (the executor reads the control inbox after taking an item and
before running it). It is production code and changes nothing. (`INFO` was to use it; it is an
ordinary command instead, because `call` has no reply slot and could not keep its place in a pipeline:
ADR-010, section 7.)

**The manual test.** A launcher in `server`'s test code, like the parser playground:

```
./gradlew -q --console=plain :server:manualServer          # listens on 127.0.0.1:6380
```

It starts the real server wired to a `ControllableCommitStage`, and reads control lines from the
terminal:

```
status            commit point, last assigned seq, failure point, pending seqs,
                  overlay keys, and held replies per connection
pause | resume
release <seq>     commit up to <seq>;  release   commits everything submitted
delay <ms>
fail <seq>        fail from <seq>;     fail      fails from the lowest uncommitted seq
quit
```

Then, in other terminals, `redis-cli -p 6380`. For example: `pause`; client A runs
`SET k v2` (it waits); client B runs `GET k` (it waits); `status` shows seq 11 pending and both
replies held; `release 11`, and both answer. Or `fail 11` instead, and both get `-UNCERTAIN`.

**No such control in the production server.** The production `main` wires `ImmediateCommitStage`
(Section 6: the WAL) and has no flag, command, port or environment variable that selects
anything else; the controllable stage and the manual launcher are not on its classpath, so it
could not load them. `ProductionClasspathTest` checks that no test-fixture or test class is on
the `server` runtime classpath.

**Amended by ADR-004:** the production server does get one flag that selects its commit stage: `--durability always`, `everysec` or `none` (step 6.3; the default is `always`).
`none` is `ImmediateCommitStage` and warns loudly at start. The purpose of the rule stays: the controllable stage cannot be selected, and is not on the classpath.

### 9. Invariants

| # | Invariant | Checked by (proposed names) |
|---|---|---|
| 1 | Seqs are given only to commands that change data, at execution, each the previous plus 1; they reach the commit stage in that order with no gap. | `SeqTest`; `OrderingProperties.modelAgrees` |
| 2 | Committed state equals the result of applying every write with seq ≤ C in seq order, compared on the visible state at the executor's time (expiry cleanup removes expired entries without a seq; ADR-009). | `OrderingProperties` (the executor's `checkInvariants()` after each step, compared with the model) |
| 3 | The pending log holds exactly the writes with C < seq ≤ L, in seq order; the overlay maps each key to its latest pending entry; both are empty after a failure. | `OrderingProperties` (`checkInvariants()`); `CommitOrderTest` |
| 4 | Every result equals the state at its command's position, and its dependency is the highest overlay seq it read, or none. | `OrderingProperties.modelAgrees`; `VisibilityTest` |
| 5 | No reply leaves as a success while its dependency is above C. | `ReplyGateTest.setReplyWaitsForCommit`; `VisibilityTest.otherSessionsGetWaitsForCommit`; property |
| 6 | On each connection, replies leave in command order. | `ReplyGateTest.pingWaitsBehindPendingSet`; property |
| 7 | C never decreases; once F is set, C = F − 1 and F never changes; a report that breaks this stops the server. A failure report is accepted only when the reported progress is exactly F − 1, so no write is ever acknowledged that was not reported committed. | `FailureTest.reportsAfterFailureStopTheServer`; `FailureTest.failureAfterCoalescedProgressAppliesTheCommittedPrefixFirst`; `FailureTest.failureBeyondTheReportedProgressStopsTheServer`; `FailureTest.failureWithNoProgressReportedBeforeItStopsTheServerUnlessItIsTheFirstSeq`; property |
| 8 | After a failure at F, every write with seq ≥ F and every reply with dependency ≥ F gets an error; nothing at or after F reaches committed state. | `FailureTest.writesAtAndAfterFailedSeqGetErrors`; property |
| 9 | No value written at seq ≥ F is ever sent to any client. | `FailureTest.failedValueIsNeverSent`; end to end in `FailureEndToEndTest` (step 2.4) |
| 10 | In read-only mode, write-class commands are rejected without a seq and reads are served from committed state. | `FailureTest.readOnlyReadsSeeCommittedState`; `FailureTest.writesAreRejectedWithoutSeq` |
| 11 | If the commit stage commits or fails everything submitted, every admitted command's reply is released. | `OrderingProperties` (after "release all", no slot is held) |
| 12 | The executor never blocks (ADR-002). | `ExecutorThreadTest` |
| 13 | Every commit stage meets the contract in section 8. | `CommitStageContract` for `ImmediateCommitStage` and `ControllableCommitStage` (and the WAL in Section 6) |
| 14 | Keys are equal exactly when their contents are equal, and colliding hashes do not degrade the maps to linear scans. | `KeyTest` |
| 15 | Stopping never loses work silently: once the executor is closed or has died, nothing more enters its inbox; every `call` future completes (with an error if the task never ran); every `submit` that returned normally is either executed or, if the executor died, counted in `abandonedSubmissions()` before `fatalError()` completes. A `submit` or `call` after the stop throws `IllegalStateException`. | `ExecutorStopTest` |

`OrderingProperties.modelAgrees` (jqwik, new seed each run, a time limit per try): random
scripts over one to four connections and three keys, mixing `SET`, `GET`, `DEL`, `EXISTS`, `PING`
with control steps (release through a random seq, release all, fail at a random seq at most once).
A plain sequential model applies the writes in seq order and computes, for each command, its
expected result, dependency and outcome. The property checks every released reply against it,
the order on each connection, that nothing is released early, and invariants 2 and 3 after each
step.

### 10. Worked timelines

Start: committed `k = v1`; C = 10, L = 10; F unset; overlay empty. Client A (connection 1) sends
`SET k v2` and `GET k` in one packet. Client B (connection 2) sends `GET k`; its command reaches
the executor after A's two.

**(a) The commit succeeds**

| # | Thread | What happens | L / C | Overlay | Held: A | Held: B | Sent |
|---|---|---|---|---|---|---|---|
| 1 | A's reader | parses both commands, takes credits (SET also takes pending-write credit), adds both to the inbox | 10 / 10 | — | — | — | — |
| 2 | B's reader | parses `GET k`, takes credit, adds it to the inbox | 10 / 10 | — | — | — | — |
| 3 | executor | A `SET k v2`: seq 11; pending log [11]; overlay k→(11, v2); `submit(11)`; slot [OK, d=11] | 11 / 10 | k→11 | OK (d=11) | — | — |
| 4 | executor | A `GET k`: reads the overlay: `v2`, d=11; slot behind the SET | 11 / 10 | k→11 | OK, v2 | — | — |
| 5 | executor | B `GET k`: reads the overlay: `v2`, d=11; slot held | 11 / 10 | k→11 | OK, v2 | v2 (d=11) | — |
| 6 | commit stage | commits 11; posts "committed through 11" | 11 / 10 | k→11 | OK, v2 | v2 | — |
| 7 | executor | applies 11: committed k = v2; removes k from the overlay; returns credit; C = 11; releases A's two slots and B's slot to their outbound queues; wakes both writers | 11 / 11 | — | — | — | — |
| 8 | A's and B's writers | encode and write: A gets `+OK` then `$2 v2`; B gets `$2 v2` | 11 / 11 | — | — | — | A: OK, v2; B: v2 |

B's `GET` waited for the commit and never saw an uncommitted value. Had B's `GET` reached the
executor before A's `SET`, it would have read `v1` with no dependency and left at once.

**(b) The commit fails**

Steps 1 to 5 as above. Then:

| # | Thread | What happens | L / C / F | Overlay | Held: A | Held: B | Sent |
|---|---|---|---|---|---|---|---|
| 6 | commit stage | fails 11; posts "failed from 11" | 11 / 10 / — | k→11 | OK, v2 | v2 | — |
| 7 | executor | F = 11 (C stays 10); clears pending log and overlay; returns credit; read-only on. Slots: A's SET (d=11 ≥ F) becomes the outcome-unknown error; A's GET and B's GET (d=11) become the depended-on error. All release | 11 / 10 / 11 | — | — | — | — |
| 8 | writers | A gets `-UNCERTAIN ... outcome of this write is unknown` then `-UNCERTAIN ... depended on ...`; B gets `-UNCERTAIN ... depended on ...` | | | | | errors only |
| 9 | executor | later, B `GET k`: committed `v1`, no dependency, sent at once | 11 / 10 / 11 | — | — | — | B: v1 |
| 10 | executor | later, A `SET k v3`: write-class in read-only mode: `-READONLY`, no seq | 11 / 10 / 11 | — | — | — | A: READONLY |

No client received `v2`. The SET is UNCERTAIN in the history; the later SET is REJECTED. A
restart may still bring `v2` back (section 7).

### 11. Planted bugs the tests must catch

Patch files in `scripts/planted/`, listed in `bugs.tsv` with the test that must fail (step 2.2
for Q1 to Q7, step 2.3 for Q11 to Q14, step 2.4 for Q8 to Q10 and Q15 to Q17). Each must fail its test, not break compilation.

| Bug | What the patch does | Must fail |
|---|---|---|
| Q1 | Reply sent before commit: the gate releases a filled slot without checking its dependency. | `ReplyGateTest.setReplyWaitsForCommit` |
| Q2 | A read from the overlay records no dependency. | `VisibilityTest.otherSessionsGetWaitsForCommit` |
| Q3 | Commit point advanced past a failed seq: on "failed from F", C is set to L. | `FailureTest.writesAtAndAfterFailedSeqGetErrors` |
| Q4 | Replies released out of order: any satisfied slot is released, not only the head. | `ReplyGateTest.pingWaitsBehindPendingSet` |
| Q5 | Overlay not discarded after a failure. | `FailureTest.readOnlyReadsSeeCommittedState` |
| Q6 | A commit applies each key's latest pending value instead of the committed entry's own. | `CommitOrderTest.twoPendingWritesToOneKeyCommitInSeqOrder` (commit 11, fail 12, `GET` must return `v2`) |
| Q7 | A pending delete is not treated as a pending entry: a read of the key returns nil with no dependency. | `VisibilityTest.readOfPendingDeleteWaitsForCommit` |
| Q8 | The executor blocks: outbound queues get a fixed capacity and a blocking `put`. | `BackpressureTest.clientThatNeverReadsDoesNotStopOthers` (time limit) |
| Q9 | The per-connection limit on unanswered commands is not enforced. | `BackpressureTest.readerStopsAtUnansweredLimit` |
| Q10 | The protocol-error reply is written at once, ahead of held replies. | `ConnectionEndTest.protocolErrorReplyComesAfterPendingSet` |
| Q11 | A failure report below the reported progress + 1 is accepted, and the writes in between are treated as committed. | `FailureTest.failureBeyondTheReportedProgressStopsTheServer` |
| Q12 | A ticket's `released()` returns nothing for a closed connection, so its credit leaks (ADR-002, section 4). | `ConnectionEndTest.clientClosingWithRepliesPendingReturnsEveryCredit` |
| Q13 | Shutdown in the old order: the executor stops once everything admitted has executed, before the commit stage closes (ADR-002, section 6). | `ShutdownOrderTest.closeReleasesEveryHeldReplyWhenCommitsAreDelayed` |
| Q14 | When the head of the pending-write queue leaves, the next waiter is not checked (ADR-002, section 4). | `CreditsTest.whenTheHeadWaiterLeavesTheNextAreAdmittedAtOnce` |
| Q15 | End of input closes the connection at once and drops the replies of admitted commands (ADR-002, section 6; journal, step 2.4). | `ConnectionEndTest.halfCloseStillGetsEveryReplyThenTheConnectionCloses` |
| Q16 | The stall timer runs while replies are only held by the gate for a commit (ADR-002, section 4; journal, step 2.4). | `BackpressureTest.repliesHeldByASlowCommitDoNotTriggerTheStallRule` |
| Q17 | The executor parks on the thread's permit alone, so a commit report made while a ticket callback waits for a lock is never applied (journal, step 2.4). | `ExecutorWakeupTest.aReportMadeWhileACallbackWaitsForALockIsApplied` |

`OrderingProperties` should also catch Q1 to Q7; `planted.sh` names one test per bug, so each also
has an example test that fails deterministically.

## Consequences

- Easier: pipelines keep their meaning; nothing uncommitted ever reaches a client; a failure has
  one simple rule (everything from F on fails) that matches what recovery can replay; the commit
  stage is swappable, so all of this is tested before the WAL exists.
- Harder: every reply goes through a gate; a hot key with pending writes makes its readers wait
  about one commit; a slow reply delays later replies on the same connection; the history checker
  needs positions and the restart rule of section 7.
- Given up: availability for writes after any persistence failure (read-only until restart);
  under `everysec`, durability of acknowledged writes after a failed fsync (up to B bytes).

## Failure modes

| What goes wrong | What happens |
|---|---|
| The commit stage stalls | Replies with pending dependencies wait; new writes stop at the pending-write limit (ADR-002); reads of committed keys continue. Section 6 adds `everysec` age alerts and T_stop. |
| The commit stage fails at F | Section 6 of this ADR. |
| The commit stage breaks its contract (reports out of order, after a failure, past what was submitted) | The executor stops the server rather than release a wrong reply. |
| A connection closes with held replies | Its commands still execute and commit; its replies are discarded (ADR-002). |
| A read's dependency is computed too low (a bug) | An uncommitted value could leave early: planted Q2 and Q7 prove the tests catch it. |
| A restart after a failure brings F back | Section 7: allowed, as an UNCERTAIN write taking effect at the restart. |
| A failed fsync under `everysec` | Acknowledged writes stay readable until restart; up to B bytes may be missing after it (section 5). |

## How it is tested

Sections 9 and 11. All engine tests run against the controllable stage without any network;
step 2.3 repeats the two timelines over real sockets; step 2.4 runs the plan's Day 2 checks with
redis-cli and Jedis.

## Decisions on the open questions (owner, 2026-12-18)

ADR-002 and ADR-003 share this numbering.

1. **A write that changes nothing gets no seq**; it is a read with a dependency on what it observed
   (ADR-003, option C).
2. **`everysec` after a failed fsync:** keep what was acknowledged, fail everything not yet
   written, go read-only; the process-crash guarantee for `everysec` is narrowed to "unless a sync
   failure was reported", with the wording in ADR-003, section 5.
3. **The restart trap:** writes at or after F that recovery brings back are placed in the history
   at the restart (ADR-003, section 7, option 1); a durable failure marker is a possible later
   hardening, not part of Section 6.
4. **Bounds:** as in ADR-002, section 4, changed from the proposal: the command and request-byte
   limits count until the gate releases a reply, not until it is written; output counts held and
   released replies with 64 bytes of overhead each, and stops reading at 16 MiB; there is no hard
   output limit that disconnects on size; pending-write credit is first come, first served.
5. **Stall rule instead of a size limit:** a connection whose reading is stopped by the output
   limit and whose socket accepts no reply bytes for 60 s is closed and the reason logged; any
   progress resets the timer (ADR-002, section 4).
6. **The commit-stage interface lives in `engine`**, with Section 6's WAL file code in `storage` and
   an adapter in `engine` (ADR-002, section 3).
7. **Error codes:** `-UNCERTAIN` for writes and replies caught by a failure, and `-READONLY` for
   writes rejected in read-only mode (ADR-003, section 2).
8. **Client test tools:** Jedis as a test dependency of `server`, and a redis-cli test that fails,
   not skips, when `redis-cli` is missing.

Also decided at acceptance: the server listens on `127.0.0.1` unless configured otherwise
(ADR-002, section 7); accept errors back off instead of stopping or spinning the acceptor
(ADR-002, section 8); keys are a `Comparable` wrapper with content equality (ADR-003, section 1a);
coalescing commit progress never hides or reorders a failure (ADR-003, section 6).

## Work split

- **Step 2.2 (engine):** `Command`, `Result`, seq, committed map, pending log, overlay,
  dependencies, `Session` and the reply gate, read-only mode, `CommitStage`, `CommitListener`,
  `CommitStageContract`, `ImmediateCommitStage`, `ControllableCommitStage` (test fixtures), the
  executor's `call`; `SeqTest`, `VisibilityTest`, `ReplyGateTest`, `CommitOrderTest`,
  `FailureTest`, `OrderingProperties`; both timelines as example tests; planted Q1 to Q7.
- **Step 2.3 (server):** error replies in RESP (`-UNCERTAIN`, `-READONLY`); the commands `PING`,
  `ECHO`, `GET`, `SET`, `DEL`, `EXISTS`, `QUIT`; the manual server and its console; both
  timelines over sockets; `ProductionClasspathTest`; `compatibility.md` rows.
- **Step 2.4 (end to end):** the plan's Day 2 checks with redis-cli and Jedis (pipelined `SET`
  then `GET` computes the new value while the `SET` is pending and receives it after the commit;
  another client's `GET` waits and never sees an uncommitted value); `FailureEndToEndTest`; planted
  Q8 to Q10; `scripts/planted.sh` passing; the guarantees wording stays unclaimed until
  Section 6.
