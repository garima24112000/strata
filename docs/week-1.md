# Week 1: a RESP2 server and its I/O model

Purpose: what Sections 1 to 5 built, what was measured, why it is built this way, and what is missing.
Written at the end of Section 5 (2026-12-23).

Since then Section 6 has added a log on disk: see [section-6.md](section-6.md). What follows describes the state before it.

**Strata does not save anything to disk yet.** Every key is lost when the server stops, for any reason. The log
starts in Section 6. Until then nothing here is a claim about durability, and [guarantees.md](guarantees.md) is
still empty.

Numbers come only from the [results log](../results/results-log.md); the commit named beside a number finds its row.
All of them were taken on one 8-core Mac, with the client on the same machine.

## What was built

| Section | What exists now | Design |
|---|---|---|
| 1. Protocol | An incremental RESP2 parser that keeps its state when a request arrives in pieces, and an encoder | [ADR-008](adr/008-resp2-parser.md) |
| 2. Server and I/O model | One executor thread owns all data and never waits for the disk. A write goes into a pending overlay; each reply waits until what it depends on is committed. Every queue has a limit | [ADR-002](adr/002-io-model.md), [ADR-003](adr/003-ordering-visibility-commit.md) |
| 3. Second server | A NIO event loop beside the virtual-thread server, both under the same tests, and a measured choice of the default | [ADR-001](adr/001-server.md) |
| 4. Time and several keys | Expiry with a clock that never goes back, counters, `MGET`, and `MSET` as one write | [ADR-009](adr/009-expiry-counters-mset.md) |
| 5. Lists and hashes | Eleven list and hash commands, `WRONGTYPE`, `INFO`, `DBSIZE`, the interface that storage will plug into, and tests with two client libraries | [ADR-010](adr/010-lists-hashes.md) |

The server knows 30 commands. [compatibility.md](compatibility.md) has one row for each, with its differences from Redis
and its tests; a test fails if the table and the code disagree. `redis-cli`, Jedis 7.5.3 and redis-py 8.2.1 work with
these commands.

**What "committed" means today.** The engine already treats a commit as something that can be slow or can fail: replies
wait, and a failed commit gives `-UNCERTAIN` and then a read-only server. In the production server the commit stage
says "committed" at once and stores nothing. The waiting and the failures are tested with a stage that the tests control.

## How it was checked

| Check | Result | Commit |
|---|---|---|
| History check: 8 clients send random commands of every type while commits are released at random and one fails; every reply is compared with the history rebuilt afterwards | 2,000 of 2,000 runs correct: on each server 500 with the failure at an `MSET` and 500 inside a pop | bfa1183 |
| Comparison with redis-server 8.12.2, byte for byte (`scripts/compat.sh`) | 177 cases: 151 the same, 26 different, all 26 listed with a reason; both servers gave the same outcome in all 177 | bfa1183 |
| redis-py's own tests that use only Strata's commands (`scripts/clients.sh --upstream`) | 79 on each server: 59 pass, 20 differ as listed (options Strata refuses, and `redis_version`) | bfa1183 |
| Planted bugs: known bugs put in one at a time, each of which a named test must catch (`scripts/planted.sh`) | 96 of 96 caught, each by its named test; the unmodified code passed first | bfa1183 |
| CI on every step (`scripts/ci.sh`): all tests, and redis-py's suite, on both servers | passed at the end of step 5.4 with 840 tests, and 80 redis-py tests on each server | decfd8b |

These checks show that known mistakes are caught and that no wrong reply was found. They do not prove that there is
none.

## What was measured

**Which server is the default** (666a6b5; medians of 5 rounds, before Sections 4 and 5 were built; redis-server with persistence off, for
reference only).

| Case | Virtual threads | Event loop | redis-server |
|---|---|---|---|
| `SET`, 50 clients, thousand/s | 104.0 | 141.4 | 145.2 |
| `GET`, 50 clients, thousand/s | 105.0 | 144.0 | 144.8 |
| `SET`, 5,000 clients, thousand/s | 94.9 | 118.2 | 124.5 |
| `GET`, 5,000 clients, thousand/s | 97.4 | 117.6 | 123.0 |
| `SET`, 16 commands per pipeline, thousand/s | 673 | 712 | 1,256 |
| `GET`, 16 commands per pipeline, thousand/s | 883 | 828 | 1,645 |
| Heap plus thread stacks with 5,000 idle connections, MiB | 501 | 66.8 | not compared |

By a rule written before the measurement, the event loop became the default. This compares these two programs, not the two
techniques in general. redis-server is clearly faster with pipelines. With 50 clients the load generator itself may be
the limit, so "close to Redis" is not a claim. `redis-benchmark` also understates waiting times.

**What Section 4 cost** (13c3b5b against 8e26d0d; 8 rounds each, no swap in use). Seven of eight throughput cases stayed
within 5%. Pipelined `SET` on virtual threads was 6.6% slower; the cause is not established ([journal](journal.md), 2026-12-21).

**How long one large command holds up another client's `PING`** (worst wait, ms, median of 3 rounds)

| Command | Virtual threads | Event loop | redis-server | Commit |
|---|---|---|---|---|
| `DEL` of 1,048,575 keys | 204.6 | 193.1 | 273.9 | 8e26d0d |
| `MSET` of 524,287 pairs | 44.5 | 66.6 | 165.3 | 8e26d0d |
| `LRANGE` of 1,000,000 elements | 5.5 | 7.7 | 42.7 | 44ee19f |
| `LPOP` of 1,000,000 elements | 11.9 | 7.9 | 42.4 | 44ee19f |
| `HGETALL` of 1,000,000 fields | 38.1 | 56.8 | 89.0 | 44ee19f |
| `DEL` of a hash of 1,000,000 fields | 0.1 | 0.1 | 150.3 | 44ee19f |

Single rounds can be worse: the event loop's first `LRANGE` of 100,000 elements held up a `PING` for 11.8 ms, against 4.3 ms on Redis.

**Memory.** An expiry adds 36.3 B to a key (cb3bb1e). A long list costs 36.0 B per 10-byte element, 32 of them the
element's own array (0ad6977). A large hash costs about 129 B per field with 10-byte names and values (42d2925).

**Pending writes and the heap.** With commits stopped and thousands of clients writing, 6 of 8 floods left a server that did not
answer (91d29c4, cdf6a51), because the limit counted bytes and not objects. After the fix all 12 floods measured left
it answering (751e326).

**What Section 5 cost** (main at f469794 against 44ee19f; 8 rounds each, no swap in use, 6 of 32 server runs disturbed by another process).
Median throughput, thousand requests/s.

| Case | Threads, before → after | Event loop, before → after |
|---|---|---|
| `SET`, 50 clients | 95.4 → 98.6 (+3.5%) | 132.8 → 132.7 (−0.1%) |
| `GET`, 50 clients | 107.9 → 108.4 (+0.4%) | 145.5 → 145.0 (−0.3%) |
| `SET`, 16 per pipeline | 629.1 → 626.9 (−0.4%) | 614.4 → 756.2 (+23.1%) |
| `GET`, 16 per pipeline | 845.3 → 843.6 (−0.2%) | 829.2 → 835.8 (+0.8%) |

No case became slower. The +23.1% is not claimed as a gain: the "before" code measured 714 two days earlier, and the cause of the
difference is not known ([journal](journal.md), 2026-12-23). The benchmark writes one key, so it does not show what
`DBSIZE`'s key lookup costs with many keys, or in `MSET`.

## Decisions, and where they are explained

| Decision | Why, in one sentence | Record |
|---|---|---|
| One thread runs every command and never touches the disk | Order is simple, and a slow disk cannot stop reads of committed data | [ADR-002](adr/002-io-model.md) |
| Replies wait, not commands | A client can never be shown a value whose write later fails | [ADR-003](adr/003-ordering-visibility-commit.md) |
| The event loop is the default; virtual threads stay as an option | It won under a rule written before the measurement | [ADR-001](adr/001-server.md) |
| The parser is stricter than Redis in places | A malformed request ends the connection instead of being guessed at | [ADR-008](adr/008-resp2-parser.md) |
| Expiry is an absolute time, and every write records its own time | Replaying the log later must give the same result | [ADR-009](adr/009-expiry-counters-mset.md) |
| `MSET` is one record | No reader, and later no crash, can see half of it | [ADR-009](adr/009-expiry-counters-mset.md) |
| A push or an `HSET` records only what it changes | Rewriting a list of a million 100-byte elements would cost 104 MB for each push | [ADR-010](adr/010-lists-hashes.md) |
| No limit on what one command may read or pop | No such command delayed another client longer than Redis does (medians, measured on a busy and on a quiet machine) | [ADR-010](adr/010-lists-hashes.md) |
| `INFO` shows only what Strata has, so no `redis_version` | It is not Redis | [ADR-010](adr/010-lists-hashes.md) |

Smaller decisions are in the [decision log](decision-log.md).

## Known to be missing or limited

- **Nothing is saved to disk**, and there is no replication. Both are planned, not built.
- **No memory limit.** There is no `maxmemory` and no eviction, so a client can fill the heap; the process then exits. The
  limit on pending writes does not cover reads held behind them, requests waiting for their turn, or committed data.
  Section 12 is to add memory accounting.
- **A subset of Redis.** 30 commands, RESP2 only, one database. No authentication and no TLS. `SET` and `EXPIRE` lack
  several of Redis's options. Values are limited to 64 MiB, where Redis allows 512 MB.
- **More memory than Redis for small elements:** about 3 times as much for a long list of 10-byte elements.
- **A command naming a million keys holds everyone up**, as it does in Redis.
- **`DBSIZE` needs a lookup for each written key.** Once data is on disk that may mean a disk read; Section 8's design
  note decides what to do.
- **A write that needs a value which is only on disk** has no rule yet. Section 9's design note must give one.
- **One machine.** Everything was tested and measured on the maintainer's Mac, never on Linux, and CI runs there too.

## Real bugs

These were bugs in Strata's code or design. Each has an entry in the [journal](journal.md) with its cause and its test. Bugs
planted on purpose are not listed.

| Step | Bug | Found by |
|---|---|---|
| 2.3 | A failure report could confirm writes that no one had reported as committed | review |
| 2.3 | A command arriving while the executor stopped could be lost without an answer | review |
| 2.3 | The planned shutdown order stopped the executor before the last commits were reported | review, before the server was built |
| 2.3 | The simple commit stage could stop without reporting its last record | review; never reproduced |
| 2.3 | A connection's writer could sleep while replies were waiting | the parallel history run |
| 2.4 | A client that closed only its sending side lost all its replies | review |
| 2.4 | A client could be disconnected as "too slow" when the commit was what was slow | review |
| 2.4 | The executor could sleep with a commit report not applied | a full build |
| 3.2 | One client's pipeline could hold the event loop for milliseconds | review |
| 4.1 | Two faults in the expiry design: removal could fall behind creation, and could remove a key a later record needs | review, before any code |
| 5.2 | `EXPIRE` on a list could return more write credit than it took, which would have stopped the server | reading the design before writing the code |
| 5.3 | Small pending writes could fill the heap while their limit was nearly unused | a measurement |
| 5.5 | `close()` could wait 12 s for an event loop that had died | a test that failed under load |

The two sleeping-thread bugs had the same cause: one wake-up signal shared by two purposes. No real bug was found in the
parser. The journal also has mistakes in tests, scripts and documents, among them a history run that was too short to
exercise every command (step 5.5), and slow or failed runs caused by a busy machine.

## What comes next

Section 6 starts the write-ahead log.
