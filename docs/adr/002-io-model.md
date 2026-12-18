# ADR-002: I/O model

Purpose: which thread may touch what, how a command travels from the socket to its reply, and
what bounds every queue and buffer between them.

- Status: Proposed
- Date: 2026-12-17
- Step: 2.1 (design only; built in steps 2.2 to 2.4, extended in Sections 3, 6, 8 and 9)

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

Chosen: 1, with 3 only as a hard per-connection output limit.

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
| Acceptor | platform, 1 | the listening socket; the connection registry; starts each connection's threads | read or write client data; touch store state |
| Connection reader (Section 2) | virtual, 1 per connection | its socket's input; its input buffer and `RespParser`; command decoding; its connection's credits (take); the executor inbox (add) | touch store state; write to the socket; enter `synchronized`; do file I/O |
| Connection writer (Section 2) | virtual, 1 per connection | its connection's outbound queue (take); reply encoding; its socket's output; its connection's credits (return) | touch store state; read the socket; enter `synchronized`; do file I/O |
| Event loop (Section 3) | platform, 1 (more only if Day 3 data asks for it) | every connection's socket, buffers, parser, outbound queue and credits; the executor inbox (add) | block: no blocking credit take, no blocking socket call, no waiting on the executor; touch store state |
| Executor | platform, 1 | all store state; the commit stage's `submit` (never blocks); connections' outbound queues (add, never blocks); its two inboxes | any I/O (socket or disk); any call that can block (a full queue, a lock held by another thread for longer than a few instructions, `Thread.sleep`); RESP encoding; waiting for the commit stage |
| Commit stage | platform, 1 (Section 6: the WAL group-commit thread, which also fsyncs) | its own submission queue; WAL files (Section 6); the listener calls that post events to the executor's control inbox | touch store state; call executor code directly; wait for the executor or a connection |
| Read pool (Section 9) | platform, fixed size | pinned versions, SSTable files, block cache; posts results to the executor's control inbox | change any state; touch the overlay |
| Background pool (Section 8) | platform, fixed size | flush and compaction on pinned versions; the manifest | touch the overlay or reply gates |
| Control console (tests and the manual server only) | platform, 1 | the controllable commit stage's controls | exist in the production server |

Rules that follow from the table:

- Store state has exactly one owner, the executor. It needs no locks. Other threads communicate
  with it only through its two inboxes, and it communicates with them only through non-blocking
  hand-offs (commit-stage `submit`, outbound queues, wake-ups).
- The executor waits only for its inboxes to be non-empty. Everything it calls returns without
  waiting.
- The executor's **control inbox** (commit progress, commit failure, read results in Section 9,
  timers in Section 4) is served before its **command inbox**, so a flood of commands cannot delay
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
   writes it into the output buffer, and the bytes go to the socket. When a reply's bytes are
   written, its credits are returned.

Only steps 1, 3 (waiting) and 7 (writing) differ between the servers:

| | Virtual-thread server (Section 2) | Event loop (Section 3) |
|---|---|---|
| Reading | the reader blocks in `SocketChannel.read` | on `OP_READ`, one non-blocking read |
| Waiting for credit | the reader parks on `Credits` | `Credits.tryTake` fails: clear `OP_READ`; the credit's return enqueues a resume for the loop and calls `selector.wakeup()` |
| Wake-up after release | `LockSupport.unpark(writer)` | add the connection to the loop's ready set; `selector.wakeup()` |
| Writing | the writer blocks in `SocketChannel.write` | on `OP_WRITE`, non-blocking writes from the output buffer |

The interface the engine sees is one method per connection, `ReplySink.released()`, called on the
executor thread after it adds results to the outbound queue. It must return at once; each server
implements it with the wake-up in the table.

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
  module rules, but would pull the commit point into the storage module. This is open question 6.
- The controllable stage is in `engine`'s test fixtures (Gradle `java-test-fixtures`), used by
  `engine` and `server` tests only. It is never on a production runtime classpath; a test checks
  that (ADR-003, section 8).

### 4. Bounds

Every queue and buffer between a socket and the commit stage has a limit. Defaults are proposals
(open question 4); all are configuration.

| Bound | Proposed default | Counted from → to | When full | Who waits |
|---|---|---|---|---|
| Connections | 10,000 | accept → close | the acceptor replies `-ERR max number of clients reached` and closes (as Redis does) | nobody |
| Unanswered commands per connection | 1,024 | admission → its reply's bytes written to the socket (or discarded at close) | the connection stops reading its socket | that connection only |
| Unanswered request bytes per connection | 16 MiB | same | same. A command is always admitted when the connection has nothing unanswered, so one large request (up to ADR-008's 128 MiB) cannot be stuck | that connection only |
| Output bytes per connection, soft | 16 MiB | a result's size is added when the executor fills its slot (held for commit or released) → its bytes written | the connection stops reading | that connection only |
| Output bytes per connection, hard | 128 MiB (at least the 64 MiB value limit) | same | the executor marks the connection for closing; the connection layer closes it and drops its unwritten replies. A single reply never trips it alone | nobody |
| Executor command inbox | 16,384 commands | admission → taken by the executor | readers wait for a slot | readers of every connection |
| Pending writes overall | 256 MiB (at least the 128 MiB request limit) | admission of a write-class command, by its request bytes → the write commits or fails. A command that turns out to change nothing, or a read, returns its credit at execution; a write returns the surplus over its staged size at execution | readers of write-class commands wait; reads and PING carry on | writers of every connection |
| Executor control inbox | not bounded by count; bounded by construction | — | — | nobody |
| Unsynced bytes under `everysec` | B (ADR-004, Section 6) | — | — | — |

Why the control inbox needs no limit: commit progress is coalesced into one value; failure happens
once; read results (Section 9) are bounded by the reads executed, which the per-connection limits
bound; timers are bounded by the timer set.

Size of a result: a result holds references to values already in memory, so holding it costs
little until the key is overwritten, after which the reply keeps the old value alive. The output
limits therefore count each result's payload length, so a client cannot pin many old copies of a
large value.

**Why nothing can deadlock.** Waits form a chain that always ends at the disk or at a client,
never back at a server thread:

- The executor waits for nothing but its inboxes.
- The commit stage waits only for the disk; its reports go to the control inbox, which never
  refuses.
- A reader waits for, in this fixed order, its own connection's credit (returned by its own
  writer, which waits only for its own client to read), then the pending-write credit (returned by
  commits and failures, which wait only for the disk), then an inbox slot (returned by the
  executor, which always runs). A reader never holds one global credit while waiting for its
  own client, because per-connection credit is taken first.
- A writer waits only for its client.

So a stalled disk stalls new writes until it recovers or fails (and failure returns every
pending-write credit at once, ADR-003). A stalled client stalls only its own connection.

**What a client that never reads its replies can cost.** It sends commands until its
per-connection limits stop its reader. Its writes still execute and commit; they do not hold the
pending-write credit after commit, so other clients are unaffected. The server holds for it at
most: 16 MiB of request bytes; up to the 128 MiB hard output limit (beyond that it is
disconnected); a partial request in the parser of up to 128 MiB (ADR-008); kernel socket buffers;
and two parked virtual threads. That is a few hundred MiB in the worst case, per connection.
Multiplied by 10,000 connections it is far beyond any machine, so these limits protect other
clients' progress, not total memory. Total memory is bounded by `maxmemory` over all accounted
memory, including connection buffers, on Day 12 (plan Section 12). Until then the README must not
claim a memory bound. Whether to also close connections that make no write progress for some time
is open question 5.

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
   in those modules' main sources; and the server's tests record JFR's `jdk.VirtualThreadPinned`
   event in-process and fail if any occurs during the suite (this also catches pinning in
   library code the build check cannot see).

### 6. How a connection ends

| Case | What happens |
|---|---|
| Client closes with replies pending | The reader sees end of input (or a reset) and stops; a partial command is dropped unexecuted (ADR-008). Commands already admitted still execute, writes still get seqs and commit, so their outcome is unknown to the client (the history checker records them as UNCERTAIN). The writer discards released replies once the socket is closed and returns their credits. The connection's state is freed when its last slot has been released. |
| `QUIT` | Goes through the executor like any command; its `+OK` is released after every earlier reply. The reader stops reading after `QUIT`, so nothing after it is executed. After writing `+OK` the writer closes the connection. |
| Protocol error after valid commands | Every command before the bad byte has already been admitted. The reader turns the error into a final command that carries the `-ERR Protocol error: ...` reply, admits it even if the connection is at its limits (it is the connection's last command) and stops reading. That reply is released after every earlier reply, which may wait for a commit (or arrive as errors if the commit fails); then the connection closes. |
| Server shutdown | (1) Stop accepting. (2) Readers stop admitting; a command not yet admitted is never executed. (3) The executor executes everything admitted. (4) The commit stage commits or fails everything submitted. (5) Writers send every released reply. (6) After a shutdown timeout (proposed 10 s) any connection still open is closed, and its unsent replies are lost: those clients see a closed connection, so their writes are UNCERTAIN. (7) Only then is the commit stage closed (Section 6: final fsync, WAL closed). The commit stage is never closed while the executor can still submit to it. |
| Write error on the socket | The writer marks the connection closed and closes the socket, which ends the reader's read. As for a client close. |
| Hard output limit | As for a write error, decided by the executor (section 4). |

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
| A client never reads its replies | Only that connection stops; bounded as in section 4; closed at the hard output limit. |
| A client pipelines without limit | Its reader stops at 1,024 unanswered commands or 16 MiB; TCP pushes back on the client. |
| The disk stalls | Write-class commands stop being admitted once 256 MiB are pending; reads and PING carry on unless they depend on a pending write. Section 6 adds `everysec`'s B and T_stop. |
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
- `BackpressureTest` (server, real sockets): a client that pipelines 10,000 commands and never
  reads stops being read at 1,024; another client's `PING` and `GET` are still answered; the hard
  output limit closes the slow client; a stalled commit stage stops `SET` admission at 256 MiB
  while `GET` of a committed key is answered.
- `ConnectionEndTest` (server): each row of section 6, including pipelined commands after `QUIT`
  that must not execute, and a protocol error after a pending `SET` whose `+OK` must arrive
  before the error.
- `ShutdownTest` (server): admitted commands complete; commit stage closed last.
- `NoPinningTest` (server): JFR `jdk.VirtualThreadPinned` events during a load of 500 connections
  must be zero; and the build check for `synchronized`.
- `ProductionClasspathTest` (server): no test-fixture class on the production runtime classpath.
- Planted bugs for this ADR are listed with ADR-003's (Q8 to Q10), because they need its gate.

## Open questions

To be decided before this ADR is accepted. ADR-002 and ADR-003 share this numbering; each
question has a recommendation.

1. **Does a write that changes nothing get a seq** (`DEL` of a missing key)? Recommended: no; it
   is a read with a dependency on what it observed (ADR-003, option C).
2. **`everysec` after a failed fsync.** Recommended: keep what was acknowledged, fail everything
   not yet written, go read-only, and narrow the process-crash guarantee for `everysec` to "unless
   a sync failure was reported", with the wording in ADR-003, section 5.
3. **The restart trap.** Recommended: writes at or after F that recovery brings back are placed in
   the history at the restart (ADR-003, section 7, option 1); a durable failure marker is a
   possible later hardening, not part of Section 6.
4. **Default bounds** (ADR-002, section 4): 10,000 connections; per connection 1,024 unanswered
   commands, 16 MiB unanswered request bytes, 16 MiB soft and 128 MiB hard output; 16,384
   commands in the executor inbox; 256 MiB of pending writes. Recommended: these, revisited with
   Day 3's measurements.
5. **Close connections that make no write progress** for some time, besides the hard output
   limit? Recommended: no timeout for now (Redis has none for normal clients by default); the hard
   output limit bounds the cost.
6. **Where the commit-stage interface lives.** Recommended: `engine`, with Section 6's WAL file
   code in `storage` and an adapter in `engine` (ADR-002, section 3).
7. **Error codes.** Recommended: `-UNCERTAIN` for writes and replies caught by a failure, and
   `-READONLY` for writes rejected in read-only mode (ADR-003, section 2). Clients treat both as
   errors. `READONLY` is the code Redis replicas use; redis-py raises its `ReadOnlyError` for it,
   which its Sentinel support treats as "reconnect to the primary". That is acceptable, because no
   Sentinel is involved.
8. **Client test tools.** Recommended: Jedis as a test dependency of `server` (a new dependency),
   and a redis-cli test that fails, not skips, when `redis-cli` is missing, because CI may not
   skip tests and CI runs on a machine that has it.

## Work split

- **Step 2.2 (engine, no network):** the executor with its two inboxes; `ReplySink`; the
  `Session` that the reply gate belongs to; the production commit stage that commits at once; the
  test-fixture stage; `ExecutorThreadTest`; the build check for `synchronized`.
- **Step 2.3 (server):** acceptor, reader and writer threads; `CommandCodec`, `ReplyCodec`;
  `Credits` with every bound in section 4; connection ends and shutdown; the JFR pinning test;
  the production-classpath test; the manual server.
- **Step 2.4 (end to end):** `BackpressureTest` and the plan's Day 2 checks with redis-cli and
  Jedis; planted bugs Q8 to Q10; bounds and their defaults written into the README.
- **Section 3:** the event loop implements the same connection-layer interface; the shared suite
  runs against both servers.
