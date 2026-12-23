# ADR-001: Server (connection handling: virtual threads or event loop)

Purpose: how the connection layer is built in the second server, a NIO event loop, what it shares
with the virtual-thread server, and which of the two is the default (the event loop, section 6).

- Status: Accepted (2026-12-19, approved by the owner)
- Date: 2026-12-18
- Step: 3.1 (design and build); 3.2 (per-turn budgets, from measurements); 3.3 (the measurements and the proposed default, section 6); 3.4 (accepted; the event loop made the default)

## Context

ADR-002 fixes everything above the connection layer: one executor that owns store state, the
reply gate, the commit stage, the credits and their order, the stall rule, and how a connection
ends. It names two connection layers: one reader and one writer virtual thread per connection
(Section 2, built), and a selector event loop (Section 3). Plan Day 3 compares the two with
`redis-benchmark` at 50, 500 and 5,000 clients; that comparison is only fair if the two share
everything except the connection layer.

The virtual-thread server's costs per connection, as built in Section 2 (not yet measured; step
3.3 measures both servers):

- a 16 KiB input buffer and a 64 KiB output buffer, both heap arrays, allocated when the
  connection's threads start and held until it ends: 80 KiB, so about 800 MB at 10,000 idle
  connections;
- two virtual threads, each with a stack that grows on the heap while it is parked;
- a `RespParser`, `ConnectionCredits` and a `Session`.

Two bugs of Section 2 shape this design: the writer (journal, step 2.3) and the executor
(journal, step 2.4) each lost a wake-up because the thread's park permit was their only wake-up
signal, and any other park on that thread (a lock wait, a blocking socket write) could use it up.

Constraints: Java 21; ADR-002's thread rules (the loop must never block, never touch store state);
module rules (`server` only); no `synchronized` (ADR-002, section 5).

## Options

### A. Number of loop threads

1. **One loop thread** (ADR-002's default). Every connection's I/O is serialized on it; the
   executor is already a single thread, so a second loop thread helps only if encoding and
   socket calls, not execution, become the ceiling.
2. **N loop threads, connections spread over them.** More throughput for I/O-bound work, but
   every rule below then holds per loop, and wake-ups must find the right loop.

Chosen: 1. Step 3.3's data may ask for 2.

### B. Who accepts connections

1. **The shared `Acceptor` thread** (ADR-002, section 8), which hands each accepted channel to the
   loop. Its back-off on `EMFILE` is already built and tested.
2. **`OP_ACCEPT` on the loop's selector.** One thread fewer, but when descriptors run out the
   listening socket stays acceptable while every `accept` fails, so the loop would spin, and the
   back-off would have to be rebuilt as a timer inside the loop.

Chosen: 1.

### C. A bug in a loop handler (an exception that is not an `IOException`)

1. **The server stops** (ADR-002, section 1), as it does today for the executor and for a
   connection thread.
2. **Only that connection is closed.** Keeps other clients served, but the loop runs on with
   state a bug may have left wrong, and the bug is easy to miss.

Chosen: 1.

### D. Buffers per connection in the loop

1. **Like the virtual-thread server:** an input and an output buffer per connection. About 800 MB
   at 10,000 idle connections.
2. **One shared input buffer and one shared output staging buffer on the loop;** a connection keeps
   bytes of its own only while a write is incomplete (the unwritten rest) or while a command is
   parked (the unparsed rest of its input).

Chosen: 2. Only one thread uses the shared buffers, so they need no lock.

## Decision

### 1. The seam

Shared by both servers, and unaware of which one runs: the executor, `Session` and `ReplySink`,
`Ticket` and `ConnectionTicket`, `CommandCodec`, `ReplyCodec`, `Credits`, `ConnectionCredits`
(including the stall rule's arithmetic), the `Acceptor`, `ServerConfig`, `ServerLog`,
`ReplyObserver`, and `StrataServer` (the registry, the shutdown order of ADR-002 section 6, and
`fatal`).

What differs is behind two types in `server`:

- `ConnectionLayer` (one per server): makes a connection for an accepted channel, and stops.
  `StrataServer` creates it from `ServerConfig.connectionLayer` and calls nothing else of it.
- `Connection`, an abstract class: id, credits, session, `close(reason)` (any thread), the final
  credit check and deregistration, and the probes tests use. Its two subclasses are
  `ThreadConnection` (the Section 2 reader and writer, unchanged) and `LoopConnection`.

`StrataServer` calls on each connection only `start()`, `stopAdmitting()`,
`awaitAdmissionStopped(limit)`, `wake()` and `close(reason)`.

### 2. The loop

One platform thread, `strata-loop`, owns a `Selector` with every connection's channel. Only the
loop touches selection keys, interest sets, a `LoopConnection`'s buffers and its parsed state.

A **turn** is one `select`, then the service of every connection that is ready (its key was
selected, or it was signalled; section 3), each at most once.

**Reading.** On `OP_READ`: one `read` of at most 16 KiB into the loop's shared input buffer, then
`RespParser.next` until it needs more bytes, admitting each command in order (section 5). When
`next` returns null it has consumed everything; nothing is kept.

**The parked command.** When a credit is missing, the decoded command, its request bytes and its
ticket wait in the connection's parked field, with the stage it waits at: the connection's
credit, then pending-write credit (write-class commands only), then an inbox slot (ADR-002,
section 2). The unparsed rest of the input buffer is copied into a small array of the
connection's own. `OP_READ` is switched off. When the connection is signalled, admission retries
from its stage; once it is admitted, the kept bytes are parsed; only when they are used up is
`OP_READ` switched back on. So a connection holds at most one decoded, unadmitted command, and
its order never changes.

**Writing.** Replies are taken from the session's outbound queue in order. In each turn the loop
fills its shared 64 KiB direct staging buffer with: the connection's unwritten rest from the last
turn, then encoded small replies, then a slice of a large reply (a bulk value is copied from its
own array a slice at a time; any other reply longer than 16 KiB is encoded once into an array
and copied the same way). One `write` of the staging buffer follows. Because the buffer is direct
and at most 64 KiB, the JDK makes no copy of its own: a heap buffer passed to
`SocketChannel.write` is copied whole into a temporary direct buffer on every call, which for a
64 MiB value would mean copying it again on every partial write, and the JDK would keep a 64 MiB
direct buffer cached on the thread. If the socket takes only part, the rest is copied into an
array of the connection's own and written first next time. A reply that does not fit in the
staging buffer this turn waits for the next. A reply's output credit is returned (`outputDone`)
when its last byte is accepted by the socket, or when it is discarded after a close.

**Interest sets.**

- `OP_READ` is on only in the READING state (table below), with no parked command and no kept
  input bytes.
- `OP_WRITE` is on only while the socket is open and the connection has work to write that this
  turn did not finish: an unwritten rest, a large reply in progress, a reply that did not fit, or
  a staging buffer that was filled to the budget. It is switched off in the turn in which the
  last byte goes out.

**Why the loop does not spin.** `select` returns at once only when there is work: a readable
socket is selected only while reading is wanted; a writable socket only while there is something
to write. A connection out of credit, half-closed, past `QUIT` or past a protocol error has
`OP_READ` off, so pending input or an end of stream cannot wake the loop. A connection whose
replies are all written has `OP_WRITE` off.

**The stall rule** (ADR-002, section 4) uses the same `ConnectionCredits` arithmetic as the
virtual-thread server. The loop calls `writeStarted()` when a `write` leaves bytes unwritten (the
socket is not accepting), `outputProgress()` after every `write` that takes any bytes, and
`writeEnded()` when no unwritten rest is left. The loop keeps a set of connections whose stall
timer may be running (reading stopped by the output limit or input ended, and a write
incomplete); the `select` timeout is the time to the earliest deadline among them, if any.
The loop sees progress per byte the socket accepts; the virtual-thread server sees it per piece of
up to 64 KiB (journal, step 2.4). The loop is therefore the more lenient of the two for a very
slow reader.

**The select timeout** (milliseconds) is computed from the time left until the earliest stall
deadline: none means `select()` with no timeout; zero or less means `selectNow()`; anything else
is rounded **up** to whole milliseconds, so it is never 0, which `select(long)` takes as "wait
forever".

**Per-turn budget (fairness).** In one turn a connection gets at most one read of 16 KiB, at most
`loopCommandsPerTurn` commands admitted, and at most 64 KiB written from at most
`loopRepliesPerTurn` replies taken from its outbound queue (both in `ServerConfig`; the values are
chosen from measurements, below). Unfinished work waits for the next turn, after every other
ready connection has been served. A 64 MiB reply therefore takes about 1,024 turns, and every other
ready connection is served between them.

Bytes alone are the wrong unit for reading: what a turn costs depends on the number of commands
(decode, ticket, credits, submit for each), and 16 KiB holds about 2,700 inline `PING`s. The
unanswered-command limit does not bound a turn either, because the executor releases replies,
and so returns command credit, while the loop is still admitting. Review measured turns of 4 to
7 ms from one client pipelining `PING`s.

The command budget counts every command admitted in the turn, a command resumed from parked
included. When it is used up and input is left:

1. The rest of the input is kept: copied once from the shared input buffer into an array of the
   connection's own (as for a parked command); later turns parse that array in place, moving its
   position, so the same bytes are never copied again.
2. `OP_READ` stays off (kept input switches it off, as for a parked command).
3. The connection goes on the loop's leftover list, which only the loop thread touches. The next
   turn's select does not sleep (`selectNow`); that turn serves the selected connections, then the
   signalled ones, then the leftover list, so every other ready connection goes first.

Invariants and failure cases:

- **Order:** nothing new is read while kept input remains, and only the kept input's own parse
  removes bytes from it; commands are admitted in the order they were sent.
- **No lost work:** a connection with kept input either has a parked command (it waits for a
  signal, section 4) or is on the leftover list; the list is the loop's own, so no other thread
  and no wake-up is involved.
- **No spin:** the leftover list is non-empty only while some connection has kept input and no
  parked command; each turn admits up to the budget from it. When the kept input is used up,
  `OP_READ` is switched back on and the loop sleeps in `select` as before.
- **Closed or shut down while on the list:** closing drops the kept input and admission stop
  drops it too; the leftover service then finds nothing to do.

The reply budget exists for the same reason on the writing side: 64 KiB holds about 9,000
`+PONG` replies, and a client that stops reading for a while and then reads fast gets a backlog
written up to 64 KiB per turn. When the budget is used up, the turn stops taking replies and
`OP_WRITE` stays on (as when the staging buffer is filled), so the connection is served again
when its socket is writable, after the other ready connections. A reply in progress (a large one
copied a slice at a time, or a carried unwritten rest) is not cut by the reply budget: it is
already bounded by the 64 KiB. If the budget is used up just as the queue empties, the next turn
finds nothing to write and switches `OP_WRITE` off: one extra turn, not a spin.

**The values: 64 commands and 256 replies per turn**, chosen from step 3.2's measurements
(`scripts/bench-fairness.sh`; every run is in the results log). The server, each flooding client
and one paced client run in separate JVMs on the owner's 8-core Mac. A flooding client pipelines
inline `PING`s back to back; the paced client sends one `PING` every 2 ms and waits for its reply;
3 rounds of 10 s, configurations interleaved. Medians of the 3 rounds:

| Commands per turn | Floods | Flood replies/s | Paced p50 | Paced p99 | Paced PINGs sent of 5,000 |
|---|---|---|---|---|---|
| 64 | 1 | 1.23 M | 0.12 ms | 0.40 ms | 5,000 |
| 256 | 1 | 1.21 M | 0.40 ms | 1.55 ms | 5,000 |
| 1,024 | 1 | 1.30 M | 2.05 ms | 3.20 ms | 4,497–4,786 |
| none | 1 | 1.21 M | 7.71 ms | 10.79 ms | 1,117–1,496 |
| 64 | 8 | 1.29 M | 0.65 ms | 2.16 ms | 4,999–5,000 |
| 256 | 8 | 1.28 M | 3.01 ms | 5.62 ms | 3,170–3,277 |
| 1,024 | 8 | 1.36 M | 12.69 ms | 21.50 ms | 707–854 |
| none | 8 | 1.34 M | 47.45 ms | 70.63 ms | 210–218 |

The paced client's latency follows the budget with one and with eight flooding clients: with eight
and no budget, every flood's turn of about 6 ms comes before it. Throughput is the same within the
run-to-run spread in this table. Over every run of step 3.2 without reader pauses (64 commands
per turn: 14 runs with one flood, 6 with eight; no budget: 6 runs each), mean flood throughput with
the budget was 1.5% higher with one flood and 4.7% lower with eight, where the runs without a
budget also varied less (standard deviation 0.03 M against 0.06 M replies/s): a small cost with
eight floods is possible, not shown. 64, the smallest value measured, was the best for latency;
smaller values were not measured.

For the replies, the flooding clients' readers stop for 300 ms after every 1 MiB, so replies pile up
and are then written in bursts (64 commands per turn throughout):

| Replies per turn | Floods | Flood replies/s | Paced p50 | Paced p99 |
|---|---|---|---|---|
| 64 | 1 | 0.49 M | 0.16 ms | 0.77 ms |
| 256 | 1 | 0.49 M | 0.14 ms | 0.75 ms |
| 1,024 | 1 | 0.49 M | 0.15 ms | 1.63 ms |
| none | 1 | 0.49 M | 0.15 ms | 9.02 ms |
| 64 | 8 | 1.24 M | 1.05 ms | 2.52 ms |
| 256 | 8 | 1.34 M | 0.63 ms | 1.37 ms |
| 1,024 | 8 | 1.25 M | 0.66 ms | 1.51 ms |
| none | 8 | 1.28 M | 0.66 ms | 1.46 ms |

Without a reply budget, a turn of 4,096 replies or more (up to 9,362, a full 64 KiB of `+PONG`)
took 1.66 ms at the median and 5.8 ms at p99 (`scripts/bench/turn-timing.patch`); with 256 there was
none. 64 replies is too few: writing then keeps pace with admission only just, and the backlog
drains slowly (eight floods: p50 1.05 ms against 0.63 ms). Without pauses the reply budget
of 256 changes nothing measurable (4 rounds, one flood: p99 0.32–0.65 ms with it, 0.38–0.45 ms
without).

In the runs above, single PINGs occasionally took 70 to 250 ms (the "max" column of the results
log), with and without budgets. Step 3.3 found two causes (journal, 2026-12-19). On a busy
machine, the machine's load: on a clean machine 64:256 had no such PING. With 1,024 or no command
budget and the 256-reply budget, server GC pauses: GC logs of every JVM and the send time of every
PING over 20 ms show each of the 20 slow PINGs (79–89 ms) inside a young-GC pause of the server
of the same length. Those pauses are long because the server holds a backlog: a turn admits up to
about 2,700 commands but writes at most 256 replies, so the flooding client's replies pile up in its
outbound queue until the output limit stops reading (about 246,700 replies, 61 MB, live in a heap histogram,
about 250 bytes of heap each), and every young GC copies them. With 64:256 the same run has
pauses of at most 1.3 ms. **So the command budget must stay well below the reply budget**: then a
turn's writing keeps up with its admission and no backlog forms.

The reply budget measured alone (step 3.3, on a clean machine, one flood, no command budget, 3
rounds of 10 s, alternating; medians and ranges):

| Budgets | Flood replies/s | Paced p50 | Paced p99 | Paced max | Paced PINGs sent of 5,000 |
|---|---|---|---|---|---|
| none:256 | 1.19 M (1.15–1.27) | 0.58 ms (0.53–0.80) | 0.86 ms (0.83–1.09) | 83–88 ms | 5,000 |
| none:none | 1.34 M (1.30–1.37) | 6.06 ms (5.94–8.34) | 7.13 ms (7.06–9.58) | 7.7–13.2 ms | 1,205–1,677 |

The reply budget alone lowers the paced p50 about tenfold, but not as fairness alone: it slows the
flood's writing, its backlog reaches the output limit, and reading from it stops (flood throughput
11% lower); the price is the 83–88 ms GC pauses above. An earlier comparison (none at 520cdf1, p50
7.71 ms, against none:256 at 5762bfb, p50 0.79 ms) also mixed two machine states; the numbers in
this table come from one session.

**States of one connection.** `OP_WRITE` follows the rule above in every open state.

| State | OP_READ | Entered when | Left when |
|---|---|---|---|
| READING | on | registered; or a parked command admitted and its kept bytes parsed; or kept bytes left by the command budget parsed | a command parks; the turn's command budget used up with input left (`OP_READ` off, on the leftover list); end of input; `QUIT` or protocol error admitted; read error; shutdown |
| PARKED(stage) | off | a credit at that stage is missing | signalled and admitted (back to READING, or PARKED at a later stage) |
| LAST_ADMITTED | off | the `QUIT` or protocol-error command admitted (the protocol error may first wait for an inbox slot in PARKED) | its reply is written: CLOSED |
| INPUT_ENDED | off | `read` returned -1; a partial command is dropped, never counted | every reply written, or the stall rule: CLOSED |
| ADMISSION_STOPPED | off | shutdown (a): a parked command is abandoned (its ticket returns what it holds) and never executes | the executor has stopped and every reply is written, or the shutdown timeout: CLOSED |
| CLOSED | key cancelled | reset or read error, write error, stall rule, after the `QUIT` or protocol-error reply, after the last reply | its count of unanswered commands is 0, its outbound queue is empty and its output credit is back: FREED (deregistered, credits checked) |

While CLOSED, replies the executor still releases are discarded and their output credit returned.

### 3. Wake-ups from other threads

Other threads tell the loop about work through one class, `LoopWakeups`, and nothing else:

- a queue of connections to serve, with a "queued" flag per connection so a connection is in it
  at most once;
- a queue of tasks (register a new channel; shutdown steps);
- one `wakeupPending` flag.

**A producer** (the executor's `ReplySink.released()`; a credit return or grant, section 4; the
`Acceptor`; `StrataServer` at shutdown) first records the work (sets the connection's flag and adds
it, or adds the task), then: `if (wakeupPending.compareAndSet(false, true)) selector.wakeup()`.

**The loop**, after every `select` (of any kind): clears `wakeupPending`, then drains the task
queue, then takes the connections that are in the queue at that moment (a snapshot, so work a
connection re-queues for itself cannot starve the selector), clearing each one's flag before it
serves it.

**Why no wake-up can be lost.** The loop sleeps in exactly one place, `select`. Its wake-up is
the selector's own state: a `wakeup()` made while no `select` is in progress makes the next one
return at once, and nothing but a `select` consumes it; a lock wait or any other park of the loop
thread does not touch it, which is what broke the writer and the executor. Every check comes after
the clear that it pairs with:

- a producer that records its work after the loop cleared `wakeupPending` finds the flag clear,
  sets it and calls `wakeup()`, so the next `select` returns at once;
- a producer that records its work before the clear finds the flag set and does not call
  `wakeup()`, but the loop drains after the clear, so it sees the work;
- the same holds for a connection's "queued" flag: it is cleared before the connection is
  served, so a signal during its service queues it again.

Every `select` is followed by the clear and the drain, so even `selectNow()`, which discards a
pending `wakeup()`, cannot lose work.

### 4. Credits without blocking, and waiting without losing the wake-up

The loop never waits for credit. Each credit has a non-blocking path:

- **The connection's credit:** `ConnectionCredits.tryAcquire(bytes)` returns ADMITTED, CLOSED,
  STALLED, or WAIT. **The failed check and the record "a loop waits here" happen under the
  connection's lock, in one step.** Every change that could let it in (a command or output
  credit returned, output crossing the limit, the connection closing, a write starting) is made
  under the same lock; it clears the record and, after unlocking, calls the connection's listener,
  which signals the loop. If the record were made after unlocking, a return could fall between
  the failed check and the record, see no waiter, and signal nobody, and the loop would wait
  forever: a third lost wake-up. Planted bug Q23 makes exactly that change.
- **Pending-write bytes and inbox slots** (`Credits`): `request(amount, connection, onTurn)`
  either takes the credit at once or adds a waiter to the same first-come-first-served queue the
  virtual-thread readers use; the check and the enqueue are one step under the global lock,
  so the same race cannot happen. A waiter of the loop carries the `onTurn` callback instead of a
  `Condition`.
- **When its turn comes:** `grant()` (under the global lock) marks the head waiters granted while
  each fits, and collects the loop's waiters among them; **their callbacks run after the lock is
  released**, because `selector.wakeup()` can be a system call and the executor, which returns
  most credit, must not make every other thread wait for it. The same holds for every path that
  collects callbacks: a return, a waiter leaving, a connection closing, `close()`.
- **Giving up:** when a connection closes, or at shutdown, its request is cancelled: if it is
  still queued it leaves the queue (and if it was the head, the next waiters are checked at once,
  as for a virtual-thread reader); if it was granted and not yet taken, the credit is given back.

The loop takes the credit locks only to add, subtract and enqueue, as the executor does, so it
waits at most for another thread's few instructions (ADR-002, section 1).

### 5. Admission, ends and errors

Admission follows `ThreadConnection` step for step, with each wait replaced by a park: the
connection's credit, then pending-write credit for a write-class command (at most the
pending-write limit), then an inbox slot, then `executor.submit`. If `submit` throws because the
executor has stopped, the ticket is abandoned.

- **End of input:** the state INPUT_ENDED; every admitted command's reply is written, then the
  connection closes; the stall rule applies meanwhile.
- **`QUIT`:** admitted like any command; nothing after it is parsed; after its `+OK` is written,
  the connection closes.
- **Protocol error:** the error becomes the connection's last command, admitted past the
  connection's limits but counted (`acquireAlways`); it may still wait for an inbox slot, parked.
  Its reply is written after every earlier one; then the connection closes.
- **Reset, read error, write error:** the connection closes at once; admitted commands still
  execute and commit; their replies are discarded.
- **Shutdown** (ADR-002, section 6), through the same `StrataServer.close`: (a) for each
  connection `stopAdmitting()` posts a task to the loop, and `awaitAdmissionStopped` waits for it
  (in place of joining a reader); (b) to (d) `executor.close()`; (e) `wake()` makes the loop check
  each connection, which closes once every reply is written; after the timeout every connection
  is closed; then the layer stops the loop.
- **A bug on the loop** (option C): the loop calls `server.fatal`, closes every channel it owns and
  exits. `close`, `stopAdmitting`, `awaitAdmissionStopped` and the layer's `stop` never wait for a
  loop thread that has exited: closing a channel works from any thread, and every wait on a task
  ends when the loop exits.

### 6. Choosing the server

`ServerConfig.connectionLayer` is `EVENT_LOOP` (the default) or `THREADS`; `Main --server event-loop`
or `--server threads`. Nothing else reads it. The default was decided from step 3.3's measurements by
the rule below, approved by the owner and made the default in step 3.4. The test suite never follows
the default: `:server:test` runs it against `threads` and `:server:testEventLoop` against
`event-loop`, each named by its Gradle task, and a test of one layer's own mechanism names its layer.

#### How the default is decided (written and committed before the first measurement)

**What is measured** (`scripts/bench-servers.sh`): `redis-benchmark` against each server, in a fresh
server process per server per round, at least 5 rounds, the servers alternated within each round.
Cases: `SET` and `GET` with 50, 500 and 5,000 clients; `SET` and `GET` pipelined (`-P 16`, 50
clients). Per case: throughput, p50, p99 and max, as the median and range over the rounds. Memory
per server: RSS, heap used after a full GC, and thread stacks (native memory tracking), at start,
with 5,000 idle connections, and after the load. The real `redis-server` is measured the same way
as a reference, not as a target; it takes no part in the rule.

**What counts as a real difference.** For one case and one metric, the two servers differ only if
both hold: their ranges over the rounds do not overlap, and their medians differ by at least
10% for throughput, 25% for p99 (latencies are near the client's resolution and the tail is noisy),
or 20% for memory. Anything else is "no difference shown". A round with errors (a failed
connection, an error reply, fewer requests completed than asked) is reported and left out of the
medians, never averaged in; a case with fewer than 4 clean rounds for either server is "not
measured". If both servers and `redis-server` are within 10% of each other in a case, the client
(one `redis-benchmark` thread, on the same machine) is the limit there, and the case counts as no
difference.

**The rule.**

1. `threads` stays the default unless the event loop wins, because it is the simpler server
   (straight-line code against a state machine per connection, section 2).
2. The event loop wins on **many connections** if, in the four cases with 500 and 5,000 clients
   (`SET` and `GET`), it has a real advantage in throughput or p99 in at least two, and a real
   disadvantage in none.
3. The event loop wins on **memory** if, with 5,000 idle connections, its heap after a full GC plus
   thread stacks is smaller by a real difference and by at least half. A smaller gap does not
   count: the virtual-thread server's per-connection buffers (80 KiB, allocated at connect) could
   be made lazy without changing its model, which would close a smaller gap.
4. Even if it wins under 2 or 3, the event loop does not become the default if it has a real
   disadvantage in throughput or p99 in any other case (50 clients, or pipelined). Then `threads`
   stays, and the trade is written down here.
5. A tie on the numbers keeps `threads`.

**What else is weighed, and how.** These do not override the numbers. They are written next to
the decision, and the strongest argument against it is stated:

- Code complexity: the lines and states of each connection layer (`ThreadConnection` against
  `LoopConnection`, `EventLoop`, `LoopWakeups` and the non-blocking credit paths).
- Pinning: virtual threads in Java 21 pin their carrier in `synchronized` blocks and native frames.
  Strata uses no `synchronized` and `NoPinningTest` checks the connection threads, but a future
  library or JDK path could pin; the event loop has no such risk.
- Slow clients: both servers pass `FairnessTest`; the loop's turns are bounded by budgets that are
  tested, the virtual-thread server relies on the scheduler. The stall rule sees progress per byte
  in the loop, per 64 KiB piece in the threads server (section 2).

**Known limits of the method.** `redis-benchmark` sends a client's next request only after the reply,
so it understates waiting time (coordinated omission): its p99 is the p99 of requests it managed to
send, not of a fixed arrival rate. Client and server share the machine's 8 cores. Strata saves
nothing to disk yet; `redis-server` runs with persistence off for the same reason.

#### The measurements (step 3.3)

`scripts/bench-servers.sh` on 666a6b5 (the servers' code is that of step 3.2), 5 rounds, the
owner's Mac (Mac15,12, 8 cores, 16 GiB, macOS 27.3, Temurin 21.0.13.1, on AC power), swap 0, load
average 2.0–4.4. Both Strata servers with `-Xms256m -Xmx2g -XX:+UseG1GC
-XX:NativeMemoryTracking=summary` and a GC log; `redis-server` 8.12.2 with `save ""` and
`appendonly no` (its defaults are `save 3600 1 300 100 60 10000`, `appendonly no`). 200,000 requests
per case (1,000,000 pipelined), 3-byte values, one key. Every case of every round passed its checks
(no failed connection, no error reply, every request completed). 7 of the 15 server runs were
flagged BUSY (another process above 20% of a core in a 1 s sample, mostly `mds_stores` or a
browser before the server started); the event loop's ranges, 4 of whose 5 runs were flagged, are
the narrowest, so the flags do not change any comparison below. Every round is in the results log.

Throughput, thousand requests/s, median (range):

| Case | threads | event-loop | redis-server | event-loop vs threads |
|---|---|---|---|---|
| SET, 50 clients | 104.0 (92.0–105.1) | 141.4 (139.5–143.6) | 145.2 (144.9–145.9) | +36%: real |
| GET, 50 clients | 105.0 (102.7–109.3) | 144.0 (140.8–145.6) | 144.8 (144.5–145.9) | +37%: real |
| SET, 500 clients | 104.0 (99.6–108.7) | 141.3 (135.0–142.8) | 142.6 (142.0–143.0) | +36%: real |
| GET, 500 clients | 108.4 (105.9–117.7) | 141.7 (140.6–142.5) | 143.9 (142.6–144.0) | +31%: real |
| SET, 5,000 clients | 94.9 (92.3–97.5) | 118.2 (116.5–119.6) | 124.5 (123.5–125.0) | +25%: real |
| GET, 5,000 clients | 97.4 (95.2–99.8) | 117.6 (117.4–118.6) | 123.0 (122.7–123.8) | +21%: real |
| SET, -P 16, 50 clients | 673 (645–684) | 712 (683–722) | 1,256 (1,252–1,263) | +6%: none shown |
| GET, -P 16, 50 clients | 883 (833–894) | 828 (787–832) | 1,645 (1,600–1,653) | −6%: none shown |

p99 in ms, median (range). These understate waiting time: `redis-benchmark` sends a client's next
request only after its reply.

| Case | threads | event-loop | redis-server | event-loop vs threads |
|---|---|---|---|---|
| SET, 50 clients | 0.479 (0.463–0.607) | 0.503 (0.471–0.527) | 0.199 (0.199–0.199) | none shown |
| GET, 50 clients | 0.455 (0.415–0.543) | 0.255 (0.215–0.487) | 0.199 (0.199–0.199) | none shown (ranges overlap) |
| SET, 500 clients | 5.32 (5.19–5.83) | 3.94 (3.03–6.07) | 2.47 (2.20–2.99) | none shown (ranges overlap) |
| GET, 500 clients | 4.58 (3.92–4.78) | 3.58 (2.71–3.93) | 3.29 (2.82–4.25) | none shown (ranges overlap) |
| SET, 5,000 clients | 158 (141–179) | 166 (163–171) | 161 (156–163) | none shown |
| GET, 5,000 clients | 162 (143–189) | 164 (154–169) | 156 (151–159) | none shown |
| SET, -P 16 | 1.81 (1.54–2.03) | 1.29 (1.22–1.38) | 0.72 (0.71–0.82) | −29%: real |
| GET, -P 16 | 1.01 (0.99–1.17) | 1.16 (1.14–1.18) | 0.58 (0.58–0.59) | none shown |

p50 was lower for the event loop in every case (for example 0.207 against 0.303 ms, SET with 50
clients; 23.8 against 28.0 ms, SET with 5,000). With 5,000 clients all three servers, `redis-server`
included, have a p99 of about 160 ms and maxima of 180 to 660 ms: that case is dominated by
5,000 clients connecting through a listen backlog of 128 (`kern.ipc.somaxconn`) and one client
thread, not by the server. The full table, with p50 and max, is in the results log.

Memory, MiB, median of 5 (the ranges are within a few percent except where shown):

| Server | Point | RSS | Heap used after a full GC | Platform thread stacks (NMT) |
|---|---|---|---|---|
| threads | start | 52.0 | 1.6 | 70.4 (35 threads) |
| threads | 5,000 idle connections | 601 (562–611) | 422.6 | 78.5 (39 threads) |
| threads | after the load | 394 (370–500) | 1.8 | 84.5 |
| event-loop | start | 50.6 | 1.5 | 56.3 (28 threads) |
| event-loop | 5,000 idle connections | 67.2 | 10.5 | 56.3 (28 threads) |
| event-loop | after the load | 268 (263–286) | 1.7 | 56.3 |
| redis-server | 5,000 idle connections | 46.6 | 14.5 (`used_memory`) | n/a |

Per idle connection: about 86 KiB of heap for the threads server (its 16 KiB input and 64 KiB output
buffers, allocated at connect, and two parked virtual threads), about 1.8 KiB for the event loop.
RSS after the load stays high on both (the JVM keeps memory it no longer uses; heap after a full
GC is back to 2 MiB). NMT on macOS counts a thread's whole reserved stack as committed, so the stack
figures are an upper bound.

GC pauses per server process during the load (the full GCs the memory steps ask for left out):
threads 82 pauses (75–90), longest 11.4 ms (8.5–21.4), 200 ms in all; event loop 27 pauses, longest
3.4 ms (3.3–4.5), 23 ms in all. No other full GC in either.

#### Decision: the event loop is the default

Applying the rule above:

1. Many connections: the event loop has a real throughput advantage in all four cases with 500 and
   5,000 clients (+21% to +36%), and a real disadvantage in none. It wins under rule 2.
2. Memory: with 5,000 idle connections, heap after a full GC plus thread stacks is 66.8 MiB against
   501 MiB (−87%), a real difference and more than half. It wins under rule 3.
3. No real disadvantage elsewhere: with 50 clients it is faster (+36%, +37%). Pipelined, its `SET`
   throughput is within the spread (+6%, the ranges overlap) and its p99 for `SET` is lower. For
   pipelined `GET` the ranges do not overlap (833–894 against 787–832 thousand/s): the threads server
   was 6% faster there, below the 10% the rule counts as a real difference. Rule 4 does not apply.
4. No case was client-limited under the rule's definition (all three within 10%). But with 50 and 500
   clients the event loop is within 3% of `redis-server`, which suggests one `redis-benchmark`
   thread is close to its limit there; the event loop's lead in those cases is then a lower bound.

So the rule gives `event-loop`. The owner approved it on 2026-12-19, after a short check of their own
(`scripts/bench-servers.sh --quick` on 6b342d8, 2 rounds, results log): the event loop was again
faster with 50 clients and the threads server again faster for pipelined `GET` (899 against 821
thousand/s, about 9%). Two rounds are fewer than the rule's four, so the rule does not apply to that
check; it confirms the direction, not the decision. From step 3.4 `event-loop` is the default and
`--server threads` runs the virtual-thread server; both stay under the same suite.

**What this decides, and what it does not.** It compares these two implementations, as built at
666a6b5, on one 8-core Mac. It does not show that an event loop is better than virtual threads in
general: the argument below is that much of the gap may be the virtual-thread server's
implementation. If that server is changed (lazy buffers, one thread per connection), the comparison
is to be run again with the same rule.

**The strongest argument against.** Most of what the numbers measure may be the virtual-thread
server's implementation rather than its model. Its per-connection cost (two virtual threads and two
buffers of 80 KiB allocated at connect) explains the memory gap and likely much of the GC
difference (82 pauses against 27); a reader and writer that hand every reply through a queue to a
second thread could explain the throughput gap. Those could be changed (lazy buffers, one thread per
connection) without the event loop's costs: three times the code (1,009 lines in `LoopConnection`,
`EventLoop` and `LoopWakeups`, against 348 in `ThreadConnection`), a state machine per connection,
and non-blocking credit paths with their own lost-wake-up hazards (planted Q18, Q21 and Q23 exist
because each is easy to get wrong). And one loop thread caps all connections' encoding and socket
calls at one core: pipelined, the threads server is already ahead of it for `GET` (`-P 16`: 883
against 828 thousand/s; the ranges do not overlap, so the threads server was 6% faster, below the 10%
the rule counts as real), which is where that cap would show first. Against that: the
event loop has no pinning risk, its fairness under a flooding client is bounded by tested budgets,
and the comparison was made on the code as it is, which is what the rule asks.

Other considerations, as written in the rule: pinning (none found by `NoPinningTest`; a risk for the
threads server only); slow clients (both pass `FairnessTest`; the loop sees stall progress per byte);
the budgets' interaction (the command budget must stay well below the reply budget, section 2).

## Consequences

- Easier: one connection layer can be compared with the other on exactly the same engine, codec,
  credits and shutdown; memory per idle connection in the loop is a parser and a few fields.
- Harder: the loop is a state machine per connection, where the threads server is straight-line
  code; every credit needs a non-blocking path that records its waiter under its lock.
- Given up: with one loop thread, encoding and socket calls for every connection share one core.

## Failure modes

| What goes wrong | What happens |
|---|---|
| A wake-up is lost (a producer's signal, a credit return, a grant) | The connection waits until some other event serves it; a client waiting for its last reply hangs. Prevented by sections 3 and 4; tested by interleaving tests. |
| An interest stays on with nothing to do | The loop spins on one core. Prevented by the interest rules; tested by `EventLoopSpinTest` (planted Q19, Q20). |
| `select(0)` from a timeout rounded down | The loop waits forever, past a stall deadline. Prevented by rounding up. |
| A large heap buffer passed to `write` | The JDK copies all of it on every call and caches a direct buffer as large. Prevented by the staging buffer. |
| One connection with a huge pipeline or reply | Bounded per turn in bytes, commands and replies (section 2); others are served between its turns. Tested by `LoopTurnBudgetTest` and `FairnessTest` (planted Q22a to Q22c). |
| A bug on the loop | The server stops (option C); shutdown does not wait for the dead loop. |

## How it is tested

- The whole server suite runs against both servers (`:server:test` and `:server:testEventLoop`),
  apart from the classes that start no server, `NoPinningTest` (virtual threads only), and
  `EventLoopDeathTest`, `EventLoopSpinTest` and `LoopTurnBudgetTest` (the event loop only: they
  test the loop's own thread, select count and budgets).
- `LoopWakeupsTest`: every interleaving of two producers' steps (record the work, enqueue,
  request the wakeup; or post a task) with two turns of the loop's real `await` (select, clear,
  drain, serve), on a fake selector whose select sleeps until a wakeup. Each must end with all
  work served and the loop not asleep with work waiting. A test point sits inside the poll that
  finds the ready queue empty, so a clear moved anywhere after the drain is caught. Also the select
  timeout's rounding, including a deadline less than 1 ms away (1 ms, never 0).
- `ParkAgainstReleaseTest`: a credit returned (a command released, output released, the
  connection closed; an inbox slot or pending-write bytes) before a failed `tryAcquire` or
  `request` takes its lock, after it releases the lock but before it returns, and after it
  returns: if the answer is "wait", the loop must have been signalled. Also: callbacks run after the
  credit lock is released (a return, the head leaving, a connection closing, `close()`). Planted bug
  Q23 records the wait after the lock is released.
- `ParallelClientsTest` with the history checker, 30 runs against the loop in fresh worktrees
  (results log).
- `LayerBugTest` (both servers): a bug in the connection layer stops the server, and `close()`
  then returns at once. `EventLoopDeathTest`: after the loop's thread died, a connection's
  `stopAdmitting`, `awaitAdmissionStopped` and `close`, the layer's `stop` and the server's
  `close` return at once; so does a server `close` that had already begun when the loop died (step 5.5, journal).
- `BackpressureTest.largeValuesReadNormallyAreNotCutOff` (both servers) samples direct memory while
  four 64 MiB replies are written: it must grow by less than 16 MiB.
- `LoopTurnBudgetTest`: with the loop thread held while the client's bytes reach the server's
  receive buffer (so the count does not depend on timing), one turn admits at most the command
  budget, a resumed parked command included; reads at most 16 KiB of one large request; takes at
  most the reply budget of a backlog of 2,000 replies; and copies a read's leftover once. No
  assertion is on time.
- `EventLoopSpinTest`: the select count stays flat (at most 2 in 300 ms) while connections are
  idle, parked with more input in the socket, half-closed with a reply waiting for a commit,
  writing to a socket that accepts nothing, and after that write has finished.
- `FairnessTest` (both servers): one client pipelines 1,000,000 `PING`s, one reads a 64 MiB `GET`
  slowly, and 50 round trips of a third client are each answered while both are still under way.
- Planted bugs: Q18 (wake-up flag cleared after the drain), Q19 (`OP_WRITE` never switched off),
  Q20 (`OP_READ` on while parked or after end of input), Q21 (a grant does not signal the loop),
  Q22a, Q22b and Q22c (no byte, command or reply budget), Q23; and the event-loop versions of
  Q8, Q9, Q10, Q12, Q15 and Q16 (Q8L to Q16L).
- `scripts/compat.sh` runs against both servers; each must pass, and Strata's outcome of every
  case must be the same on both.
- `MainTest.theDefaultServerIsTheEventLoop`: `ServerConfig.defaults()` and `Main` with no options
  run the event loop; `MainTest.serverOptionChoosesTheConnectionLayer`: `--server threads` still
  runs the virtual-thread server. `TestServer` fails if its Gradle task did not name a layer.
- The budgets' values come from `scripts/bench-fairness.sh` (section 2; results log).
