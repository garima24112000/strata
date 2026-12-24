# ADR-002: I/O model

Purpose: which thread may touch what, how a command travels from the socket to its reply, and
what bounds every queue and buffer between them.

- Status: Accepted (2026-12-18)
- Date: 2026-12-17
- Step: 2.1 (design only; built in steps 2.2 to 2.4, extended in Sections 3, 6, 8 and 9); 3.4 (known limit of the reply overhead, section 4); 4.1 (amended by [ADR-009](009-expiry-counters-mset.md), section 13: timed park, streamed arrays, write credit); 5.3 (the fixed charge per pending write, section 4); 6.2 (amended by [ADR-004](004-write-ahead-log.md): up to three log threads, section 1; the value of B, section 4)

## Context

Strata executes commands on one executor thread, in arrival order (ADR-003). The executor must
never wait on a disk or a socket: one slow `fsync`, one cold SSTable read or one client that does
not read its replies would otherwise stall every client. So all disk work runs on dedicated
pools, and all socket work runs in a connection layer.

This ADR fixes the thread rules before any storage exists, so that the WAL (Section 6), flushes
(Section 8) and cache-miss reads (Section 9) slot into an existing structure instead of changing
it. It also fixes the bounds: ADR-008 (section 11) notes that capping the output buffer does not
bound commands whose replies are held back until commit, and leaves the per-connection limit to
this ADR.

Two servers will exist: a virtual-thread server now (Section 2) and a NIO event loop
(Section 3); ADR-001 chooses between them from measurements. A fair comparison needs both to share
everything except the connection layer.

Constraints:

- Java 21. Virtual threads are pinned to their carrier inside `synchronized` (fixed only in
  Java 24 by JEP 491).
- Module rules already enforced by `verifyModuleGraph`: `engine` depends only on `storage`;
  `protocol` and `storage` depend on nothing; `server` may depend on `protocol`, `engine` and
  `replication`; `faults` is never on a production runtime classpath.
- ADR-003 defines what the executor does with a command (seq, overlay, dependency, reply gate).
  This ADR defines where it runs and how data reaches it and leaves it.

## Options

### A. Where commands execute

1. **One executor thread that touches memory only; disk work on pools** (the plan's model).
   Execution order is a single total order, so seq = execution order needs no lock. Cost: every
   disk result comes back as an event, and replies must wait in ordered queues.
2. **Each connection thread executes its own commands against a concurrent store.** Natural with
   virtual threads and uses every core. But seq order would no longer be execution order without a
   global lock around "assign seq and apply", which is option 1 with contention; and the pending
   overlay (ADR-003) would need concurrent readers.
3. **One thread that also does the disk work** (Redis with `appendfsync always`). Simplest, but
   one slow fsync stalls every client: the stall the plan's measurement plan exists to show.

Chosen: 1.

### B. Who writes replies to the socket (virtual-thread server)

1. **A second virtual thread per connection, the writer.** The reader blocks in `read`; replies
   are released asynchronously when the commit point moves, so someone else must write them.
   Virtual threads are cheap, so two per connection cost little.
2. **The reader writes replies between reads.** It cannot: while it is blocked in `read`, a reply
   released by a commit would wait until the client sends more bytes. A client that pipelines and
   then waits would deadlock with the server.
3. **The executor writes to sockets.** Forbidden: a client that does not read would block it.

Chosen: 1.

### C. How load is bounded

1. **Credits taken by the connection layer before a command is handed to the executor.** The
   executor never waits; a connection that is out of credit stops reading its socket, which
   pushes back on that client through TCP.
2. **A bounded executor queue only.** One fast pipelining client fills it and every other client
   waits behind it; and nothing bounds replies held for commit.
3. **Disconnect clients that exceed limits** (Redis's `client-output-buffer-limit`). Good as a last
   resort for memory, bad as the normal mechanism: a client that pipelines legitimately would be
   disconnected instead of slowed down.

Chosen: 1. Option 3 survives only as the stall rule (section 4): a connection is closed when its
socket accepts no reply bytes for a long time while its output is at the limit, never for its size
alone.

### D. Commands that touch no data (PING, ECHO, QUIT, errors)

1. **Every command goes through the executor**, so one path keeps replies in command order.
2. **The connection answers them itself**, saving a thread hop, but it would then have to merge
   its own replies into the reply gate in the right place, which is a second ordering mechanism.

Chosen: 1. The cost of the hop is measured on Day 3.

### E. Kind of thread for the executor and the commit stage

1. **Platform threads.** A long-lived loop gets its own OS thread and does not occupy a carrier
   that connection threads need; its latency does not depend on the virtual-thread scheduler.
2. **Virtual threads.** One fewer kind of thread, but the scheduler is not preemptive: a busy
   executor would hold a carrier for as long as it has work.

Chosen: 1. Virtual threads are used only for the connection layer.

## Decision

### 1. Threads and what each may touch

"Store state" means the committed state, the pending overlay, the pending log, the seq counter,
the commit point, the failure point and every connection's reply gate (all defined in ADR-003).

| Thread | Kind, count | May touch | Must never |
|---|---|---|---|
| Acceptor | platform, 1 | the listening socket; the connection registry; starts each connection's threads | read or write client data; touch store state; exit or spin on an accept error (section 8) |
| Connection reader (Section 2) | virtual, 1 per connection | its socket's input; its input buffer and `RespParser`; command decoding; its connection's credits (take); the executor inbox (add) | touch store state; write to the socket; enter `synchronized`; do file I/O |
| Connection writer (Section 2) | virtual, 1 per connection | its connection's outbound queue (take); reply encoding; its socket's output; its connection's credits (return) | touch store state; read the socket; enter `synchronized`; do file I/O |
| Event loop (Section 3) | platform, 1 (more only if Day 3 data asks for it) | every connection's socket, buffers, parser, outbound queue and credits; the executor inbox (add) | block: no blocking credit take, no blocking socket call, no waiting on the executor; touch store state |
| Executor | platform, 1 | all store state; the commit stage's `submit` (never blocks); connections' outbound queues (add, never blocks); its two inboxes | any I/O (socket or disk); any call that can block (a full queue, a lock held by another thread for longer than a few instructions, `Thread.sleep`); RESP encoding; waiting for the commit stage |
| Commit stage | platform, 1; with the log (Section 6) up to 3, amended below | its own submission queue; WAL files (Section 6); the listener calls that post events to the executor's control inbox | touch store state; call executor code directly; wait for the executor or a connection |
| Read pool (Section 9) | platform, fixed size | pinned versions, SSTable files, block cache; posts results to the executor's control inbox | change any state; touch the overlay |
| Background pool (Section 8) | platform, fixed size | flush and compaction on pinned versions; the manifest | touch the overlay or reply gates |
| Control console (tests and the manual server only) | platform, 1 | the controllable commit stage's controls | exist in the production server |

**Amended by ADR-004 (section 4):** the commit stage has up to three threads once the log exists. The **log thread** writes, and under `always` also syncs; only it reports
commits. Under `everysec` a **sync thread** syncs, so that a slow sync does not hold up replies. A **watching thread** does no I/O and raises the alert when the disk stalls, because the
other two may be stuck in it. The last two columns apply to all three.

Rules that follow from the table:

- Store state has exactly one owner, the executor. It needs no locks. Other threads communicate
  with it only through its two inboxes, and it communicates with them only through non-blocking
  hand-offs (commit-stage `submit`, outbound queues, wake-ups).
- The executor waits only for its inboxes to be non-empty. Everything it calls returns without
  waiting. When keys with an expiry exist, its park has a time limit so that it can run active
  expiry (ADR-009, section 4); there are no timer events and no timer thread. The timed park keeps
  the wake-request loop below: it ends when the flag is set or the deadline passes, never on the
  permit alone.
- The executor's **control inbox** (commit progress, commit failure, read results in Section 9) is
  served before its **command inbox**, so a flood of commands cannot delay
  the releases that free credit. Commit progress is coalesced: the inbox keeps only the highest
  seq reported, so it cannot grow without bound.
- An uncaught exception on the executor or the commit stage is a bug. The server stops (closes
  all connections, exits non-zero) instead of running on with a dead owner thread.

### 2. How a command travels

Shared by both servers (the names are sketches; the code fixes them in steps 2.2 and 2.3):

1. **Bytes to value** (connection layer): read into the connection's 16 KiB input buffer;
   `RespParser.next` gives one `RespValue` per call (ADR-008).
2. **Value to command** (`server`, shared): `CommandCodec.decode` turns the `RespValue` into an
   engine `Command` (name resolved, arity checked, arguments as `byte[]`), or into a client error
   such as an unknown command. Errors still travel as commands, so their replies keep their place.
   The command's class says whether it may write data; that decides which credits it needs.
3. **Admission** (connection layer, with shared `Credits`): take the connection's credits, then,
   for a command that may write, the global pending-write credit, then an inbox slot
   (section 4). The virtual-thread reader waits for each; the event loop tries and, on failure,
   stops reading that connection until the credit is returned.
4. **Execution** (executor): ADR-003. The command executes against store state, gets a seq if it
   changes data, and produces a `Result` with a dependency. Writes are handed to the commit stage
   with `submit`, in seq order. The result goes into a slot at the tail of the connection's reply
   gate.
5. **Commit** (commit stage): accepts submissions in seq order and reports progress to the
   executor's control inbox: "committed through seq S" or "failed from seq F" (ADR-003, section
   8). Section 2's production stage commits at once without persisting anything; Section 6's is
   the WAL.
6. **Release** (executor): when the commit point moves, or a slot is filled, the executor releases
   every slot at the head of a gate whose dependency is satisfied, in order, into the connection's
   outbound queue, and wakes the connection layer.
7. **Reply** (connection layer): `ReplyCodec` turns each `Result` into a `RespValue`, `RespEncoder`
   writes it into the output buffer, and the bytes go to the socket. A large bulk string is written
   from its own array, and an array reply is streamed element by element (ADR-009, section 7a): no
   buffer is ever sized by a whole reply, and reply lengths are `long`. When a reply's bytes are
   written, its output credit is returned (its command and request-byte credit already returned
   when the gate released it; section 4).

Only steps 1, 3 (waiting) and 7 (writing) differ between the servers:

| | Virtual-thread server (Section 2) | Event loop (Section 3) |
|---|---|---|
| Reading | the reader blocks in `SocketChannel.read` | on `OP_READ`, one non-blocking read |
| Waiting for credit | the reader parks on `Credits`, holding the parsed command | `Credits.tryTake` fails: the command waits in the connection's parked-command field (below); clear `OP_READ`; the credit's return enqueues a resume for the loop and calls `selector.wakeup()` |
| Wake-up after release | a wake-request flag set, then `LockSupport.unpark(writer)`; the writer clears the flag before it looks at its queue and parks only while the flag is clear | add the connection to the loop's ready set; `selector.wakeup()` |
| Writing | the writer blocks in `SocketChannel.write` | on `OP_WRITE`, non-blocking writes from the output buffer |

**Waking a parked thread.** Every thread that parks waiting for work (the executor, each writer)
is woken by setting a wake-request flag and then unparking it; it clears the flag before it looks
for work and parks only while the flag is still clear. The park permit alone is not enough: a
thread that waits for a lock, or blocks in a socket write on a virtual thread, parks too, and that
consumes the permit, so a wake-up given meanwhile would be lost (journal, step 2.3 for the writer
and step 2.4 for the executor).

**Where a parsed command waits in the event loop.** Each connection has one parked-command field.
A command that cannot get its credit is kept there, already decoded, and the loop neither reads the
socket nor calls `RespParser.next` for that connection again until the command is admitted; bytes
after it stay unparsed in the connection's input buffer (ADR-008: `next` stops after each value).
When credit returns, the parked command is admitted first, then parsing resumes from the input
buffer, and only then is the socket read again. So a connection holds at most one decoded command
that is not yet admitted, and its order is never changed.

The interface the engine sees has two parts, both called on the executor thread and both required
to return at once:

- per connection, `ReplySink.released()`, called after the executor adds results to the outbound
  queue; each server implements it with the wake-up in the table;
- per command, a `Ticket` given with `submit`, which tells the connection layer where the command
  is, so that each credit is returned exactly once (section 4, "How credit returns").

Errors found by the codec travel as an engine command too (`Command.Reject`), so their replies keep
their place.

Encoding happens on connection threads (or the event loop), never on the executor: the executor
produces engine `Result`s that hold references to immutable values, and copying 64 MiB of
payload into an output buffer is the connection's cost, not every client's.

### 3. Module boundaries

| Module | Contains | Depends on |
|---|---|---|
| `protocol` | `RespParser`, `RespEncoder`, `RespValue` (ADR-008). Nothing about commands. | nothing |
| `engine` | `Command`, `Result` (engine types: `byte[]` keys and values, no RESP); the executor; store state; the reply gate (`Session`, `ReplySink`); the commit-stage interface (`CommitStage`, `CommitListener`) and Section 2's production stage that commits at once; the controllable stage in engine's **test fixtures** | `storage` (from Section 6) |
| `server` | the connection layers; `CommandCodec` and `ReplyCodec` (the RESP conversion); `Credits`; configuration; `main`; the manual server in test code | `protocol`, `engine` |
| `storage` | Section 6: the WAL file format and file I/O, with no notion of overlay or reply | nothing |

- **The engine may not depend on `protocol`** (already enforced). So RESP conversion lives in
  `server`, the only module that sees both sides.
- **The commit-stage interface lives in `engine`**, because ordering and the commit point are the
  engine's concern. In Section 6 the WAL's file code lives in `storage` and an adapter in `engine`
  implements `CommitStage` with it. Putting the interface in `storage` would also respect the
  module rules, but would pull the commit point into the storage module. Decided as question 6 (below).
- The controllable stage is in `engine`'s test fixtures (Gradle `java-test-fixtures`), used by
  `engine` and `server` tests only. It is never on a production runtime classpath; a test checks
  that (ADR-003, section 8).

### 4. Bounds

Every queue and buffer between a socket and the commit stage has a limit. The defaults below are
configuration; they are revisited with Day 3's measurements.

| Bound | Default | Counted from → to | When reached | Who waits, and who frees it |
|---|---|---|---|---|
| Connections | 10,000 | accept → close | the acceptor replies `-ERR max number of clients reached` and closes, as Redis does (checked by scripts/compat.sh, `max-clients-reached`) | nobody |
| Unanswered commands per connection | 1,024 | admission → its reply is **released by the gate** (not written) | the connection stops reading its socket | that connection; freed by execution and commit progress, never by the client |
| Unanswered request bytes per connection | 16 MiB | same | same. A command is always admitted when the connection has nothing unanswered, so one large request (up to ADR-008's 128 MiB) cannot be stuck | same |
| Output bytes per connection (soft) | 16 MiB | each reply's payload length plus a fixed 64 bytes per reply, added when the executor fills its slot (held for commit or released) → its bytes written to the socket | the connection stops reading; the stall rule below starts | that connection; freed by the client reading |
| Executor command inbox | 16,384 commands | admission → taken by the executor | readers wait for a slot | readers of every connection; freed by the executor |
| Pending writes overall | 256 MiB (at least the 128 MiB request limit) | admission of a write-class command, by the larger of its request bytes and the most it can stage, the fixed charge included (amended below) → the write commits or fails. A read, or a write that turns out to change nothing, returns its credit at execution; a write returns the surplus over its staged size at execution | readers of write-class commands wait, **first come, first served**; reads and PING carry on | writers of every connection; freed by the commit stage |
| Executor control inbox | not bounded by count; bounded by construction | — | — | nobody |
| Unsynced bytes under `everysec` | B = 32 MiB of log bytes ([ADR-004](004-write-ahead-log.md), section 6) | acknowledged (`write` returned) → synced | the log thread writes no further record, so commits stop and the pending-write credit above fills | writers of every connection; freed by the next completed sync |

There is no limit that disconnects a connection on output size alone: a connection that asks for
several large values and reads them normally is never cut off.

**How credit returns.** The engine reports each step of a command's life to its `Ticket` (on the
executor thread), and the connection layer returns the matching credit:

| Ticket call | When | Credit returned |
|---|---|---|
| `taken()` | the executor takes the command from its inbox | 1 inbox slot (global) |
| `executed(result, stagedBytes)` | the command executed and its reply's slot was filled, held or not | none; output bytes are **counted** now (payload + 64, per connection; an array's payload is its encoded length, as a `long`: ADR-009, section 7a). Pending-write credit is returned except `stagedBytes` (all of it for a read, `PING`, a write that changed nothing, a rejection in read-only mode, an error) |
| `settled()` | a write with a seq committed, or a failure discarded it | the remaining `stagedBytes` of pending-write credit (global) |
| `released()` | the reply gate released the reply (not when it is written) | 1 command and its request bytes (per connection) |
| (writer) | the reply's bytes were accepted by the socket, or discarded because the connection is closed | the output bytes counted at `executed` (per connection); the writer returns exactly the amount counted |
| `abandoned()` | the executor died before finishing the command | everything the ticket still holds |

For one ticket the calls come in the order of the table; `settled` comes before `released` for a
write. Each ticket keeps the amount it holds of each credit, and every return takes that amount
and sets it to zero in one step, so a second path that returns the same credit returns nothing.

Paths where credit could leak, and what returns it:

- **Connection closed early** (client gone, `QUIT`, protocol error, write error, stall rule): the
  connection's place among the 10,000 returns at socket close. Its admitted commands still execute
  and commit, so `taken`, `executed`, `settled` and `released` still come and return the global
  credits and its count. The writer discards released replies and returns their output bytes. The
  connection leaves the registry only when its socket is closed and every one of its tickets has
  been released.
- **A reader stopped in the middle of admission** (its connection closed, or shutdown, while it
  waits for pending-write credit or an inbox slot): it leaves the queue it waits in and returns
  what its ticket already holds. If `submit` throws because the executor has stopped, the reader
  returns the whole ticket itself.
- **Failure:** `settled()` for every discarded write at once (ADR-003, section 6), then `released()`
  for the errors. Commands still in the inbox execute in read-only mode with `stagedBytes = 0`.
- **Read-only rejections and writes that change nothing:** no seq, so `stagedBytes = 0` and all
  their pending-write credit returns at `executed`.
- **Executor death:** `abandoned()` for every ticket in its inbox, in its hand, in a reply gate or in
  the pending log, once each.
- **Shutdown:** section 6. Everything admitted is executed, settled and released before the
  executor stops.

**The protocol-error command counts like any other.** It is admitted even when the connection is
at its count, request-byte or output limit (it is the connection's last command), but it still takes
a count, its request bytes (those consumed since the previous command) and an inbox slot, and its
ticket returns them like any other.

**Returns never exceed what was taken.** `Credits` checks every return against what is in use (per
connection and global). A return that would make more credit available than the limit is a bug:
the server stops (section 1), as for any other bug, rather than run on with wrong limits. If a
ticket callback throws, for this or any other reason, the executor completes the step it is in (one
command, or one batch of commit reports), so its own state is never left half-updated, then stops
as for any fatal error; the callback's exception is the cause.

**Note for Section 4** (multi-key writes): a write returns the surplus of its request bytes over its
staged size at `executed`. That only works while the staged size is at most the request size, which
holds for `SET` and `DEL` (the staged size counts key and value bytes, which are part of the
request). A command whose staged size can exceed its request bytes (one that expands its input, such
as an increment that stores a longer number) must take its staged size as credit at execution
instead; until then the ticket keeps the smaller of the two and never returns more than it took.
**Amended by ADR-009 (section 6):** instead of taking more at execution, which would make the
executor wait, the codec takes as write credit the larger of the request bytes and the most the
command can stage (for example key + 20 digits + 8 bytes of expiry for a counter), so the staged size
never exceeds what was taken and the surplus is returned at `executed` as before.

**Amended in step 5.3: a fixed charge per pending write.** "Staged bytes" above now means the write's
bytes plus a charge for the objects that hold them until it commits or fails: 832 B per write, 384 B
per key it changes, and 48 B per list element it pushes. Hash fields have their own figure, in ADR-010, section 2,
with the measurements. The order of taking and returning does not change: credit is taken at admission
for the most the command can stage, the surplus returns at `executed`, the rest at `settled`.

- **Why.** Bytes alone do not bound memory: a one-byte `SET` kept 2 to 9 B of credit and held 445 to 530 B
  of heap, so with commits stopped the default 4 GiB heap ran out with 18 to 238 of the 256 MiB in use.
- **Before and after**, with commits stopped: of the 8 floods measured before, 6 left a server that did not
  answer; all 12 run now, those 8 among them, leave it answering.
- **The margin** is checked by a test, not only stated: `PendingWriteChargeTest` measures the live heap
  per pending write on both layers and fails if it exceeds the charge. The tightest case has 29% to spare.
- **Still not bounded by this credit:** reads held behind a pending write (306 B each); requests already
  parsed that wait for credit (most of the 2 GiB live in the `MSET` flood); and replies a client does not
  read, beyond the output limit's overhead below. So this bounds pending writes, not the server's memory.
  Section 12 owns the rest, with `maxmemory`.
- **If the heap still runs out**, the start script's `-XX:+ExitOnOutOfMemoryError` ends the process with exit code 3.
  Before, the handler for a fatal error could itself run out of memory, leaving a process that
  accepted connections and answered nobody (`OutOfMemoryExitTest`).

**Locks.** Per-connection credits and global credits have separate locks, so one connection's
traffic does not contend with every other connection's. No thread ever holds two credit locks at
once: a reader takes its connection's credit and releases that lock before it asks for global
credit, and every return touches one credit object at a time. Were two ever needed together, the
order would be the connection's lock, then the global lock. The executor takes these locks only to
add or subtract a number and signal a waiter, never to wait for credit, so it waits at most for
another thread's few instructions under the same lock (section 1).

**First come, first served, also when a waiter leaves.** If the writer at the head of the
pending-write queue gives up (its connection closed, or shutdown), the next waiters are checked at
once: otherwise credit could be free while every waiter sleeps.

**The fixed overhead per reply** (64 bytes, meant as roughly what a queued reply object costs; it
costs about four times that, see the known limit below) makes millions of tiny replies count:
1,000,000 `+PONG` replies count as 1,000,000 × (5 + 64) bytes, about 66 MiB, not 5 MiB.

**Pending-write credit is first come, first served.** Waiting writers form one queue. A write is
admitted only when it is at the head of that queue and its bytes fit; a later small write never
overtakes an earlier large one, so a large write cannot be starved. The cost is that small writes
wait behind a large one. Because the limit (256 MiB) is at least the largest request (128 MiB),
the head of the queue always fits once enough earlier writes commit.

**Why the control inbox needs no limit:** commit progress is coalesced into one value; failure
happens once; read results (Section 9) are bounded by the reads executed, which the per-connection
limits bound. There are no timer events: active expiry uses a timed park (ADR-009, section 4).

**Size of a reply:** a reply holds references to values already in memory, so holding it costs
little until the key is overwritten, after which the reply keeps the old value alive. The output
count therefore uses each reply's payload length, so a client cannot pin many old copies of a
large value without them counting.

**How far output can overshoot the soft limit.** A reply's size is known only when the command
executes, but the reader admits commands before that. When the limit is crossed, the commands
already admitted and not yet executed still execute and add their replies. So output can exceed
16 MiB by the replies of at most 1,023 commands (the unanswered-command limit, less the one that
crossed it), and by their request bytes' worth for the 16 MiB request limit. With ordinary values
that is small; in the worst case it is 1,023 replies of up to 64 MiB each. Those replies mostly
share value arrays with the store, so the extra memory is far below the counted bytes unless the
values are overwritten while the replies wait. The hard bound on memory is `maxmemory` (Day 12),
not this limit.

**The stall rule.** If a connection's reading is stopped by the output limit and its socket accepts
no reply bytes for 60 s, the server closes the connection and logs why (connection, counted output
bytes, unanswered commands, time stalled). Reply bytes accepted by the socket reset the timer: the
writer writes in pieces of up to 64 KiB and a blocking write returns only when its whole piece is
accepted, so in practice each completed piece resets it, and a client must take at least 64 KiB per
stall time once the writer is blocked (journal, step 2.4).
**The timer runs only while there are released reply bytes that the socket is not accepting**, that
is, while the writer is in a socket write; it starts at the latest of: reading stopped, that write
began, the socket last accepted bytes. Replies held by the gate also count as output and can stop
the reader, but while only they hold it the timer does not run: a slow commit is not the client's
fault (journal, step 2.4). When the counted output crosses the limit, a waiting reader is woken to
re-evaluate. After the client ends its input (section 6), the reader keeps applying this rule.
Its admitted commands still execute and commit (so their outcome is unknown to the client, as for
any closed connection). The 60 s is configuration; tests use a short value.

**Deadlocks.** Inside the server, waits form a chain that always ends at the disk or at a client,
never back at a server thread:

- The executor waits for nothing but its inboxes.
- The commit stage waits only for the disk; its reports go to the control inbox, which never
  refuses.
- A reader waits for, in this fixed order, its own connection's credit, then the pending-write
  credit, then an inbox slot. The first is freed by execution and commit (the count and request
  bytes) or by its own client reading (the output bytes); the second by the commit stage; the third
  by the executor. A reader never holds a global credit while it waits for its own connection's.
- A writer waits only for its client.

With the client the picture is different, and the limits are what decide it. A client that sends a
whole pipeline before reading any reply stops reading while it waits for its own sends to drain.
If the server stops reading too, both wait for each other. The count and request-byte limits cannot
cause this, because they are freed when replies are released, which the server does on its own.
Only the output limit can: **a client whose unread replies exceed 16 MiB (plus what the kernel
socket buffers hold) must read while it sends.** Such a client is closed by the stall rule after
60 s instead of hanging forever. Redis does not have this limit for normal clients (it buffers
without bound by default), so it is a difference from Redis, recorded in
[compatibility.md](../compatibility.md).

So a stalled disk stalls new writes until it recovers or fails (and failure returns every
pending-write credit at once, ADR-003). A stalled client stalls only its own connection, and is
closed by the stall rule if its replies are what it is stalled on.

**What a client that never reads its replies can cost.** It sends commands until the output limit
stops its reader. Its writes still execute and commit; they do not hold the pending-write credit
after commit, so other clients are unaffected. Until the stall rule closes it, the server holds for
it: its counted output (16 MiB plus the overshoot above); up to 16 MiB of request bytes; a partial
request in the parser of up to 128 MiB (ADR-008); kernel socket buffers; and two parked virtual
threads. Multiplied by 10,000 connections it is far beyond any machine, so these limits protect
other clients' progress, not total memory. Total memory is bounded by `maxmemory` over all
accounted memory, including connection buffers, on Day 12 (plan Section 12). Until then the README
must not claim a memory bound.

**Known limit: the reply overhead understates a small reply's heap (step 3.4; work for Section 12).**
A queued small reply is counted as 64 bytes plus its payload, but takes about 250 bytes of heap: a
heap histogram of one flooding connection at its output limit held about 246,700 replies (`+PONG`)
in 61 MB of live heap (results log, 4fce3ba; journal, 2026-12-19). So one connection at its output
limit of 16 MiB counted can hold about 60 MB of heap, and there is no limit over all connections
together. The 64 is not changed now, because it also decides how large a pipeline is accepted before
reading stops: at 64 bytes, about 243,000 `PING`s fit under the 16 MiB; counted at their real heap
cost, about 66,000 would. That changes which pipelining clients the output limit stops and the
stall rule may close, which `BackpressureTest`, `JedisTest` and compatibility.md describe for 64. Section 12 (memory accounting) is to count
queued replies at their measured cost and add a bound over all connections, and to change the
output limit and the pipelines it accepts together, with tests.

### 5. Java 21: virtual threads and pinning

On Java 21 a virtual thread that blocks inside a `synchronized` block or method, or in
`Object.wait`, stays pinned to its carrier thread; with enough of them the carriers run out and
every virtual thread stops.

The rule:

1. **No `synchronized` and no `Object.wait`/`notify` in the main code of `protocol`, `engine` and
   `server`.** Locks and waiting use `java.util.concurrent` (`ReentrantLock`, `Condition`,
   `LockSupport`, concurrent queues), which unmount a virtual thread instead of pinning it. The
   rule applies to the whole of those modules, not only to code that runs on virtual threads
   today, so that moving code between threads cannot break it.
2. **No file I/O and no native calls on virtual threads.** Disk work belongs to pools anyway.
   Socket I/O goes through `SocketChannel`, which does not pin on Java 21. `java.io` streams that
   lock internally (`BufferedOutputStream`, `PrintStream`) are not used on connection threads.
3. **Virtual threads are never pooled or reused**, and carry no `ThreadLocal` caches.
4. **Enforced twice:** a build check fails on the word `synchronized` (and `.wait(`/`.notify`)
   in those modules' main sources and test fixtures; and `NoPinningTest` records JFR's
   `jdk.VirtualThreadPinned` event in-process, with no threshold, while 500 connections run
   commands, and fails if any occurs (this also catches pinning in library code the build check
   cannot see). A control case pins on purpose and must be recorded.

### 6. How a connection ends

| Case | What happens |
|---|---|
| Client ends its input (half-close, or a plain close) | End of input means **no more commands**, not "the client is gone": the server cannot tell a half-close from a close. The reader stops admitting; a partial command is dropped unexecuted and was never counted (ADR-008). Every admitted command still executes, writes still get seqs and commit, and **every reply is written**, in order; after the last one the writer closes the connection. Meanwhile the reader stays and applies the stall rule (section 4), so a client that half-closes and never reads is closed like any other stalled client. If the client had in fact closed fully, the writes to its socket either succeed or fail; a write error ends the connection as below. (Until step 2.4 the server closed at once and discarded the replies, which was recorded as what Redis does without being checked; it is not: journal, step 2.4.) |
| Client resets the connection, or a read fails | The reader stops and the connection is closed at once. Commands already admitted still execute and commit, so their outcome is unknown to the client (the history checker records them as UNCERTAIN). The writer discards released replies and returns their credits. The connection's state is freed when its last slot has been released. |
| `QUIT` | Goes through the executor like any command; its `+OK` is released after every earlier reply. The reader stops reading after `QUIT`, so nothing after it is executed. After writing `+OK` the writer closes the connection. |
| Protocol error after valid commands | Every command before the bad byte has already been admitted. The reader turns the error into a final command that carries the `-ERR Protocol error: ...` reply, admits it even if the connection is at its limits (it is the connection's last command; it still takes and returns its credits like any other, section 4) and stops reading. That reply is released after every earlier reply, which may wait for a commit (or arrive as errors if the commit fails); then the connection closes. |
| Server shutdown | (a) **Stop the acceptor**, then **wake the readers**: a reader blocked in `SocketChannel.read` is woken by `shutdownInput()` on its channel, which makes the read return end of input while the socket stays open for the remaining replies (checked on Java 21 for a virtual thread before this was written); a reader waiting for credit is woken by `Credits.close()`, which wakes every waiter. Each stops admitting and returns the credits of its unfinished admission; a command not yet admitted is never executed. (b) to (d) are one engine method, `CommandExecutor.close()`, so that no caller can order them wrongly: (b) the executor executes everything admitted, **and keeps running**; (c) the commit stage is closed, and commits or fails everything submitted, **while the executor still applies its reports** (releasing held replies and returning pending-write credit); (d) the executor applies the last reports, checks that the pending log and every reply gate are empty, and only then stops. If they are not empty the stage broke its contract and the server stops as for any fatal error. (e) Writers send every released reply, then the sockets close. The overall shutdown timeout (10 s) applies to all of it: any connection still open then is closed and its unsent replies are lost (those clients see a closed connection, so their writes are UNCERTAIN). The executor never stops before the stage has closed: replies to writes the stage reports during its close would otherwise never be released (journal, step 2.3: with a 1 ms commit delay, 4,000 of 4,000 replies were lost). |
| Write error on the socket | The writer marks the connection closed and closes the socket, which ends the reader's read. As for a client close. |
| Stall rule | The connection layer closes the connection and logs why (section 4). As for a write error from then on. |

### 7. Listening address

There is no authentication and no TLS (plan scope). The server therefore listens on `127.0.0.1`
by default. Listening on any other address needs an explicit setting (`bind`), and the server then
logs a warning at start that it accepts unauthenticated commands from that network. It never
listens on all interfaces by default.

### 8. Accept errors

`accept` can fail without anything being wrong with the listening socket: too many open files
(`EMFILE`, `ENFILE`), a connection aborted before it was accepted, a transient network error. The
acceptor must neither die (no more connections ever) nor spin (an accept loop that fails at once
burns a core while descriptors stay exhausted). The rule:

- Any `IOException` from `accept` other than the listening socket being closed (which means
  shutdown) is logged, at most once per second with a count of failures since the last log, and
  the acceptor waits before the next attempt: 10 ms after the first failure, doubling up to 1 s,
  back to no wait after the next success.
- Other exceptions are bugs and stop the server (section 1), like the executor's.

**File-descriptor limits on macOS, for Section 3's 5,000 clients.** Each connection is one
descriptor in the server, and each client one in `redis-benchmark`. The JVM raises its own soft
limit at start (it reported 1,048,576 on the development Mac even with `ulimit -n 256`), but the
kernel's `kern.maxfilesperproc` (61,440 there) still caps it, and `redis-benchmark` gets the soft
limit of the shell that starts it, which is 256 for processes launched from the macOS defaults
(`launchctl limit maxfiles`). Section 3 must check `ulimit -n` in the benchmark's shell and
`kern.maxfilesperproc`, raise the shell's limit for the run, and record both in the results log.

## Consequences

- Easier: one owner for all store state, so ordering and visibility (ADR-003) need no locks; disk
  work in Sections 6, 8 and 9 adds events to an existing inbox instead of new paths; the two
  servers differ in one layer, so Day 3 compares connection handling only.
- Harder: every disk result is an event, and every reply goes through a gate and a hand-off;
  three credits per command; two threads per connection in the virtual-thread server.
- Given up: using more than one core for execution. The executor is a single-threaded ceiling on
  throughput; Day 3 and Day 14 measure where it sits. Per-connection fairness beyond "a slow
  client slows only itself" is not attempted.

## Failure modes

| What goes wrong | What happens |
|---|---|
| A bug makes the executor block (for example a full outbound queue) | Every client stops. Prevented by design (outbound queues are bounded only through admission, so adding never blocks); caught by planted bug Q8 (ADR-003). |
| A client never reads its replies | Only that connection stops; bounded as in section 4; closed by the stall rule after 60 s without progress. |
| A client sends a whole pipeline before reading, and its replies exceed the output limit | It and the server wait for each other until the stall rule closes it (section 4). Documented in compatibility.md. |
| Accept fails (too many open files, aborted connection) | The acceptor logs, backs off and keeps accepting (section 8). |
| A client pipelines without limit | Its reader stops at 1,024 unreleased commands, 16 MiB of request bytes or 16 MiB of output; TCP pushes back on the client. |
| The disk stalls | Write-class commands stop being admitted once 256 MiB are pending (in arrival order); reads and PING carry on unless they depend on a pending write. Section 6 adds `everysec`'s B and T_stop. |
| The commit stage fails | ADR-003, section 6; every pending-write credit is returned. |
| The executor or commit stage throws | The server stops (section 1), rather than running with a dead owner. |
| A library pins a virtual thread | The JFR check fails the server suite. |
| Too many connections | Refused at accept with an error. |
| Memory exhausted by many large connections | Not prevented before Day 12 (`maxmemory`); stated, not claimed. |

## How it is tested

Planned, by step (section "Work split" below). Test names are proposals.

- `ExecutorThreadTest` (engine): the executor never blocks: with a stopped commit stage and a
  connection whose outbound side is never drained, the executor still processes commands from
  other sessions and control events.
- `CreditsTest` (server): each bound in section 4 stops admission at its limit and resumes when
  credit returns; the "first command always admitted" rule; acquisition order.
- `BackpressureTest` (server, real sockets, step 2.4): a client that pipelines commands and never
  reads stops being read at the output limit while another client's `PING` and `GET` are still
  answered (`clientThatNeverReadsDoesNotStopOthers`); a stalled commit stage stops `SET` admission
  at the pending-write limit while `GET` of a committed key is answered
  (`aStalledCommitStageStopsWritesButNotReadsOfCommittedKeys`, with the limit lowered to 64 KiB).
- `BackpressureTest.millionCommandsBeforeReadingFinishOrAreClosed` (server, real sockets): a
  client sends 1,000,000 commands before reading any reply. With the stall rule set to a few
  seconds, the test passes if the client either receives every reply or sees the connection closed
  by the stall rule (and the log says why); it fails if neither happens within its time limit.
  Other clients are answered throughout. Built in step 2.3 as two tests: small replies with 4 MiB
  socket buffers must all arrive; 1 MiB replies must be closed by the stall rule, logged.
- `BackpressureTest.repliesHeldByASlowCommitDoNotTriggerTheStallRule` (server, step 2.4): output
  limit 1,000 bytes, stall time 1 s, commit stage paused; `SET k`, 20 `GET k`, the reader stopped
  by the output limit, 1.5 s, 20 more `GET k`, then the commit: every reply arrives, no stall.
  `CreditsTest.outputHeldForACommitDoesNotRunTheStallTimer` checks the same rule on the credits.
- `ConnectionEndTest.halfClose*` (server, step 2.4): `SET` and `GET` then `shutdownOutput()`, 200
  times: both replies, then end of input; with the `SET` held by a paused stage and part of a
  further command sent, the held reply still arrives and the partial command never runs; a reset
  after the half-close ends cleanly with every credit back.
- `BackpressureTest.heldWritesDoNotStopTheReaderForever` (server, step 2.4): a client pipelines 5,000 `SET`s
  with the commit stage paused, then the stage resumes: reading resumes as replies are released,
  before the client reads anything.
- `BackpressureTest.stallTimerResetsOnProgress` (server, step 2.4): a client that reads 64 KiB at a
  time with pauses shorter than the stall time, its writer blocked in between (small socket
  buffers), is not closed. It first checks that its replies are at least three times the client's
  socket buffers, so the server's writer must block.
- `BackpressureTest.millionLargeRepliesAreClosedByTheStallRuleWhileOthersAreServed`,
  `stallRuleClosesAClientWhoseSendingBlocks` and `stallRuleClosesAClientThatSentEverythingAndReadsNothing`
  (server, step 2.3, rewritten in step 2.4): a client that pipelines large replies and reads nothing
  is closed by the stall rule, and the log names it. The client reads nothing until that log line
  appears, within the stall time plus a margin; meanwhile another client keeps getting answers.
  Its sending may complete (the kernel buffered every request) or fail; the second and third tests
  force each path with the client's socket buffer size and the number of commands. Either way, the
  connection then ends with fewer replies than commands sent.
- `BackpressureTest.largeValuesReadNormallyAreNotCutOff` (server, step 2.4): a client pipelines
  four `GET`s of a 64 MiB value and reads normally; all four arrive.
- `CreditsTest.pendingWriteCreditIsFirstComeFirstServed` (server): with the limit nearly used, a
  waiting 100 MiB write is admitted before small writes that arrived after it, as soon as enough
  credit returns.
- `CreditsTest.whenTheHeadWaiterLeavesTheNextAreAdmittedAtOnce` (server): a large write at the head
  of the queue gives up (its connection closes); the small writes behind it, which fit, are admitted
  without any other credit returning.
- `CreditsTest`: a return beyond what was taken is rejected as a bug.
- `TicketTest` (engine): each path of "How credit returns" calls the ticket in order, once.
- `ShutdownOrderTest` (engine): with a 1 ms commit delay, every reply is released before `close()`
  returns; a stage that closes with a write unreported stops the executor as fatal.
- A credit check after every server test: all credits are back at their limits and no connection
  is registered.
- `ListenAddressTest` (server): the default listener is bound to `127.0.0.1`; an explicit other
  address is used and logs the warning.
- `AcceptorTest` (server): with an accept source that fails with "Too many open files" a number of
  times, the acceptor keeps running, accepts the next connection, does not exceed the back-off's
  number of attempts in a time window, and logs at most once per second.
- `ConnectionEndTest` (server): each row of section 6, including pipelined commands after `QUIT`
  that must not execute, and a protocol error after a pending `SET` whose `+OK` must arrive
  before the error.
- `ShutdownTest` (server): admitted commands complete; a reader blocked in `read` and a reader
  waiting for pending-write credit are both woken and stop; commit stage closed last.
- `NoPinningTest` (server): JFR `jdk.VirtualThreadPinned` events during a load of 500 connections
  must be zero; and the build check for `synchronized`.
- `ProductionClasspathTest` (server): no test-fixture class on the production runtime classpath.
- Planted bugs for this ADR are listed with ADR-003's (Q8 to Q10, Q12 to Q16), because they need
  its gate.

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

- **Step 2.2 (engine, no network):** the executor with its two inboxes; `ReplySink`; the
  `Session` that the reply gate belongs to; the production commit stage that commits at once; the
  test-fixture stage; `ExecutorThreadTest`; the build check for `synchronized`.
- **Step 2.3 (server):** acceptor (with section 8's back-off), reader and writer threads;
  `CommandCodec`, `ReplyCodec`; `Credits` with every bound in section 4, first-come-first-served
  pending-write credit and the stall rule; the listening address (section 7); connection ends and
  shutdown; the JFR pinning test; the production-classpath test; `ListenAddressTest`,
  `AcceptorTest`, `CreditsTest`; the manual server.
- **Step 2.4 (end to end):** `BackpressureTest` and the plan's Day 2 checks with redis-cli and
  Jedis; planted bugs Q8 to Q10; bounds and their defaults written into the README.
- **Section 3:** the event loop implements the same connection-layer interface; the shared suite
  runs against both servers.
