# Strata

Strata is a key-value store being built in Java 21. It is intended to speak RESP2 for a documented
subset of Redis commands, store data with its own LSM-tree engine, and replicate with defined
acknowledgements. Each guarantee will be stated per failure type and checked against recorded
client histories.

## Status

Section 6 added the write-ahead log ([ADR-004](docs/adr/004-write-ahead-log.md)): every change is in a log on disk before it is answered, and the server recovers from the log when it starts.
[Section 6](docs/section-6.md) sums up what was built, checked and measured. Sections 1 to 5 are summed up in [Week 1](docs/week-1.md).
Section 7 added a simulated disk that loses its power, and a checker that knows what each client was told ([ADR-005](docs/adr/005-power-loss-history-checker.md), [Section 7](docs/section-7.md)).
[Guarantees](docs/guarantees.md) says what holds after a crash of the process, a power failure, a failed write or sync, a stalled disk and a damaged log, each with its test. The entries for a power failure rest on simulation only, and hold only if
the disk honours fsync: no real power was cut. A second opinion, the real server on LazyFS, agrees within its limits.
Section 8 writes committed data into sorted table files in the background and deletes the log files they cover ([ADR-011](docs/adr/011-flush-manifest-checkpoint.md), [Section 8](docs/section-8.md)). All data still has to fit in memory, tables are not merged yet, and a start reads all of them.
Section 5 added lists, hashes, `INFO`, `DBSIZE` and the client suites ([ADR-010](docs/adr/010-lists-hashes.md)). No measured case became slower, and no large
read or pop holds up another client longer than Redis does.
Section 4 added time and expiry, counters, `MGET`, and `MSET` as one write
([ADR-009](docs/adr/009-expiry-counters-mset.md)). The I/O model and the rules for ordering,
visibility and commit are decided ([ADR-002](docs/adr/002-io-model.md),
[ADR-003](docs/adr/003-ordering-visibility-commit.md)). The `protocol` module has an incremental
RESP2 parser and a canonical encoder ([ADR-008](docs/adr/008-resp2-parser.md)). The `engine`
module executes commands on one executor thread, holds uncommitted writes in a pending overlay, and
releases each reply only after what it depends on is committed. The `server` module is a RESP2
server for `PING`, `ECHO`, `GET`, `SET` (with `NX`, `XX`, `EX`, `PX`), `DEL`, `EXISTS`, `EXPIRE`,
`PEXPIRE`, `TTL`, `PTTL`, `PERSIST`, `INCR`, `DECR`, `INCRBY`, `MGET`, `MSET`, `LPUSH`, `RPUSH`, `LPOP`, `RPOP`, `LRANGE`, `LLEN`, `HSET`, `HGET`, `HDEL`, `HGETALL`, `HLEN`, `DBSIZE`, `INFO` and `QUIT` ([compatibility](docs/compatibility.md)), with every bound of ADR-002, and two connection layers
([ADR-001](docs/adr/001-server.md), accepted): a NIO event loop (the default) and virtual threads
(`--server threads`). The whole server suite runs against both; the event loop limits what one
connection gets in each turn (64 commands, 256 replies, 16 KiB read, 64 KiB written), values chosen
from measurements in the [results log](results/results-log.md). The default was chosen from
`redis-benchmark` measurements of both, by a rule written before they were taken (ADR-001,
section 6); the choice compares these two implementations only. A write is answered once
its log record is synced (`--durability always`, the default), or once it is written (`--durability everysec`). A test kills the server at both levels with `kill -9` again and again and checks that every
answered write is still there (`CrashHarnessTest`). It is tested with
`redis-cli`, Jedis and redis-py, and compared byte for byte with a real `redis-server` by `scripts/compat.sh`
(below), against both connection layers; every difference found is fixed or listed in
compatibility.md. Array replies are streamed element by element, so a reply larger than the heap
(an `MGET` naming one 64 MiB value 40 times) is written without being held whole. An `MSET` is one
write: no reader sees part of it, and a failed commit leaves none of it. A push or a pop stages only what it changes, whatever the list's length, and popped elements are
sent only after the pop is committed. Planted bugs (175 so far)
are checked with `scripts/planted.sh` (below). Every test has a time limit. Nothing is claimed
about performance, and about durability only what [guarantees.md](docs/guarantees.md) says.

## Run the server

```
./gradlew :server:run                          # 127.0.0.1:6380
./gradlew :server:run --args='--port 7000'     # another port
./gradlew :server:run --args='--server threads'      # the virtual-thread connection layer
./gradlew :server:run --args='--dir /path/to/data'   # where the log goes (default: strata-data)
redis-cli -p 6380                              # in another terminal
```

It listens on `127.0.0.1:6380` by default, so it does not clash with a local Redis on 6379, and runs
the event-loop connection layer unless `--server threads` is given; it logs which at start. The log is in the directory `--dir` names, by default `strata-data` in the working directory (with `./gradlew :server:run`, that is `server/`);
the server creates it, recovers it before it listens, and refuses to start if another server uses it. `--durability everysec` answers a write once it is
written to the log and syncs about once a second; a power failure can then lose acknowledged writes, at most 32 MiB of log ([guarantees](docs/guarantees.md)), and when the disk stalls new writes wait (ADR-004, section 6). `--durability none` saves nothing and warns
about it. At both levels the server also writes its data into sorted tables in the background and then deletes the log files they cover. **Tables are not merged yet: old versions of a key in them are never removed.** So a server that keeps overwriting the same few keys fills its disk limit too: when log and tables together reach `--max-disk-bytes` (8 GiB) it becomes read-only, and a restart usually does not help. Then start it with a higher limit. Merging tables comes in Section 11. `--bind ADDRESS` listens elsewhere and logs a warning:
there is no authentication and no TLS. Stop it with Ctrl-C; replies to commands already received
are sent first.

```
$ redis-cli -p 6380 set greeting hello
OK
$ redis-cli -p 6380 get greeting
"hello"
$ redis-cli -p 6380 mset a 1 b 2
OK
$ redis-cli -p 6380 mget a b missing
1) "1"
2) "2"
3) (nil)
```

Bounds ([ADR-002](docs/adr/002-io-model.md), section 4, and [ADR-008](docs/adr/008-resp2-parser.md)),
with their defaults. Of these, only `--port`, `--bind` and `--server` can be set from the command line in this version.

| Bound | Default | When it is reached |
|---|---|---|
| Connections | 10,000 | `-ERR max number of clients reached`, then close |
| Unanswered commands per connection | 1,024 commands and 16 MiB of request bytes | reading pauses until replies are released |
| Unread replies per connection | 16 MiB (payload plus 64 bytes per reply) | reading pauses; if the socket then accepts no released reply bytes in 60 s (with `--server threads`: less than 64 KiB), the connection is closed (the stall rule) |
| Commands waiting for the executor | 16,384 | reading pauses |
| Writes waiting for their commit | 256 MiB of request bytes | write commands wait, first come first served |
| Acknowledged writes that are not synced, with `--durability everysec` | 32 MiB of log | new writes wait for the disk |
| Shutdown | 10 s, of which 8 s for the log's disk | writes still waiting for the disk get `-UNCERTAIN`; connections still open are closed |
| Bulk string / one request / inline line | 64 MiB / 128 MiB / 64 KiB | protocol error, then close |

## Manual test server

The same server with a commit stage you control from the terminal, to watch replies wait for
commits and see what a failed commit does. It is test code and is not in the production jar.

```
./gradlew -q --console=plain :server:manualServer                   # running: commits at once
./gradlew -q --console=plain :server:manualServer --args='--paused' # holds every write
```

It runs the default connection layer, the event loop; add `--server threads` to the arguments for
the virtual-thread server. It prints the layer at start.

Type one command per line: `status`, `pause`, `resume`, `release [SEQ]`, `delay MS`,
`fail [SEQ]`, `clock`, `clock freeze`, `clock advance MS`, `clock back MS`, `clock real`,
`expire [N]`, `help`, `quit`. `status` shows the stage's mode, the commit point, the last assigned
seq, the failure point, the pending seqs, the overlay's keys with their seqs and expiries, the
replies held for each connection, the executor's time, the number of keys with an expiry, and the
credits. The executor's clock follows the wall clock until `clock freeze`; `clock advance` and
`clock back` then move it (time never goes back for the executor: the floor holds it), `clock real`
returns to the wall clock and prints how long the executor's time will stand still. The executor
learns of an advance only when it reads the clock, so send a command (`PING` will do) between
`clock advance` and `clock real`, or it can print 0; and advance by much more than you take to type,
for example `clock advance 3600000`. `expire` runs active-expiry slices at once and prints what they removed. An unknown command prints a message and changes nothing. For
example, in the console type `pause`; then `redis-cli -p 6380 set k v` waits; `release` lets
its `OK` through. After `fail`, held writes get `-UNCERTAIN ...` and later writes `-READONLY ...`
until the server restarts.

## Build and test

Needs a JDK 21 and git; Gradle comes with the wrapper. `scripts/ci.sh` also needs `python3`, 3.12 or later. From a
fresh clone:

```
git clone https://github.com/garima24112000/strata.git
cd strata
./gradlew build          # compile, run all tests, check the module graph
scripts/ci.sh            # the CI checks, exactly as they gate every commit
```

`scripts/ci.sh` is the project's CI; GitHub Actions is not used. It refuses to run with uncommitted
changes, builds exactly the HEAD commit in a temporary git worktree with `./gradlew clean build`,
prints the tests run per engine (JUnit Jupiter and jqwik) and the tries of each jqwik property, and
exits non-zero on any failure, if no tests ran, or if any test was skipped or aborted. Then it runs `scripts/clients.sh`. The full log and test reports are kept in `build/ci/<commit>/`. It needs no GitHub
access, and PyPI only on its first run. `scripts/ci.sh --publish` also posts the result as the commit status "local-ci", which the
main branch requires; those results come from the maintainer's machine, so they are
self-reported (see the [decision log](docs/decision-log.md)).

Property tests use a new random seed on every run. A failing property prints its seed and the
command that replays it, for example:

```
./gradlew :protocol:test --tests 'io.github.garima24112000.strata.protocol.RespProperties.cutStreamsGiveTheSameValues' -PjqwikSeed=-2136928753476120390
```

`scripts/planted.sh` checks that the tests catch the bugs planted in `scripts/planted/`: each patch
is applied alone to a copy of HEAD, and the test named for it in `bugs.tsv` must fail. It prints a
table and exits non-zero if any bug is missed. It takes one Gradle run per bug, so it is not part
of `scripts/ci.sh`; it must pass before a section closes. `scripts/planted.sh --jobs 3`
shares the bugs among three copies side by side. `scripts/planted.sh --module engine`
checks one module's bugs, and `scripts/planted.sh Q2 Q5` the bugs named.

The `server` tests run the real `redis-cli` and fail if it is missing (install Redis's command-line
tools, or set `STRATA_REDIS_CLI`). `scripts/compat.sh` starts a real `redis-server` and Strata on
free ports, sends both the same raw bytes, and compares the replies byte for byte; it fails on a
difference not listed in `scripts/compat/known-differences.tsv`. It runs against both connection
layers, and the two must answer every case the same (`scripts/compat.sh threads` runs one). It
needs `redis-server` (`STRATA_REDIS_SERVER` or `PATH`), so it is not part of `scripts/ci.sh`; it
must pass before a section closes.

`scripts/crash.sh` kills the server with `kill -9` 1,000 times at each level while 8 clients write, starts it again each time, and checks that every reply and everything read afterwards fits one
order of the writes. `scripts/ci.sh` runs 10 such kills for each level; the long run must pass before a section that changes the log closes.

`scripts/power-loss.sh` runs the server on a simulated disk, lets the power fail at every call to that disk, and checks what the server finds afterwards against what each client had been told
([ADR-005](docs/adr/005-power-loss-history-checker.md)). `scripts/ci.sh` makes a few of these runs at each level and on both connection layers; 1,000 at each level
(`--runs 1000`) must pass before a section that changes the log closes. A failure keeps the history of the run, the disk's files and an explanation.

`scripts/lazyfs.sh` runs the crash harness on LazyFS, a file system for Linux that forgets what was not synced. It needs Docker, already running, and never starts it. By hand only. Last run in step 8.9; what it can and cannot show is in [Guarantees](docs/guarantees.md).

`scripts/clients.sh` tests the server with redis-py, a Python client library, on both connection layers. The
packages are pinned with hashes and installed once into `build/clients/`. `scripts/clients.sh --upstream` runs
redis-py's own tests that use only Strata's commands instead (it fetches them from GitHub once); each must do what
`compat/redis-py/upstream.tsv` says. It must pass before a section closes.

Every server test runs against both connection layers (`:server:test` for virtual threads,
`:server:testEventLoop` for the event loop), except the classes that start no server and those
that test one layer's own mechanism (tagged `layer-independent`, run once). Each task names its
layer, and a test of one layer's mechanism names that layer, so no test follows the server's
default. `scripts/bench-fairness.sh`
measures the event loop's fairness: a server and several clients, each in its own JVM, with flooding
clients and one paced client (see the script's header). It measures, so it is not part of
`scripts/ci.sh`; every number it gives is recorded in the results log.

## Benchmark the two servers

`scripts/bench-servers.sh` runs `redis-benchmark` against both connection layers and, as a
reference only, a real `redis-server` with persistence off (Strata runs with `--durability none`, unless `--durability always` is given):
`SET` and `GET` with 50, 500 and 5,000 clients and pipelined (`-P 16`, 50 clients), 5 rounds, a
fresh server process per server per round, plus memory (RSS, heap after a full GC, thread stacks) at
start, with 5,000 idle connections and after the load, and each server's GC pauses. It takes about
25 minutes, writes everything to `build/bench-servers/<commit>-<time>/` (`summary.md`, `raw.tsv`,
`memory.tsv`, `gc.tsv`, `session.txt`, and each tool's output), and refuses to start if the load
average is above 4 or more than 512 MB of swap is in use. Close other work first: a run where another
process used more than 20% of a core is flagged BUSY. It needs `redis-server`, `redis-benchmark`
and `redis-cli` (Homebrew's `redis`), a JDK 21 with `jcmd`, and `python3`. It changes no system
setting; the macOS limits it meets (listen backlog 128, local ports in TIME_WAIT) are recorded in
`session.txt`. `redis-benchmark` sends a client's next request only after the reply, so its
latencies understate waiting time.

A short check, about 1 minute 15 seconds (2 rounds, both Strata servers, 50 clients and `-P 16`,
no idle step and no `redis-server`):

```
scripts/bench-servers.sh --quick
```

It ends with the summary. Compare with the results log (666a6b5, c7458fc, 6b342d8 and 8e26d0d, the
owner's 8-core Mac). Each range below is the lowest to the highest single round of those runs, 17
rounds per server in all, rounded outward. Throughput, thousand requests/s:

| Case | threads | event-loop |
|---|---|---|
| `SET`, 50 clients | 87–106 | 125–144 |
| `GET`, 50 clients | 102–116 | 140–146 |
| `SET`, `-P 16` | 573–704 | 682–722 |
| `GET`, `-P 16` | 771–904 | 787–844 |

These ranges were widened in step 3.4. The earlier ones came from the 5-round run and one 2-round
check, and were too narrow for a 2-round check: on 6b342d8 both `SET` results with 50 clients came
in 2–5% below them (medians; 3 of the 4 runs were flagged BUSY), and one threads `GET` round 3%
above. A result a few percent outside these ranges, on a busy machine, is not by itself a
regression; a whole case well outside, or "Rounds left out of the medians" not saying none, is
worth a look.

They were widened again in step 5.1, by adding the 8 rounds of 8e26d0d. Section 4 made every command
do a little more on the executor (a clock reading, and expiry checks), and pipelined `SET` on the
threads layer came out 6.6% lower (573–637 against 637–686 on the code before it, both on a quiet
machine). That extra work may account for up to half of it; the cause is not established
([journal](docs/journal.md), 2026-12-21). It is below ADR-001's 10% for a real difference, and the
default server, the event loop, did not slow down.

At the end of Section 5 (44ee19f) one case left its range: event loop `SET -P 16` gave 744–779. The code before Section 5
gave 596–624 in the same session, below the range, and the reason is not known ([journal](docs/journal.md), 2026-12-23).

With 2 rounds the summary's "threads against event-loop" table says "not measured":
ADR-001's rule needs at least 4.

On another machine the numbers differ, but the event loop should be about a third faster than
virtual threads with 50 clients. Pipelined, the two have been within about 10% of each other, except
for `SET` on 8e26d0d, where the event loop was 16% faster.

## Benchmark the log

`scripts/bench-log.sh` measures `SET` with 1, 50 and 500 clients on both connection layers at `none`, `everysec` and `always`, and on a `redis-server` with its append-only file at `everysec` and
`always`. `scripts/bench-log.sh --recovery` measures the start with 1 GiB of log, with the log in the system's file cache and without. Both refuse to start on a busy machine and leave out runs that
another process disturbed. Results: [results log](results/results-log.md); output: `build/bench-log/`.

## Benchmark one command with a million keys

`scripts/bench-multikey.sh` measures how long one command naming 1,048,575 keys (a 14.7 MB
request) holds up a `PING` on another connection: `EXISTS`, `MGET`, `MSET` (524,287 pairs) and
`DEL`, 3 rounds, against
both connection layers and a real `redis-server` (persistence off), each as its own process. It
takes about 2 minutes, needs `redis-server`, and writes everything to
`build/bench-multikey/<commit>-<time>/`. A run where another process used more than 20% of a core
is flagged BUSY. Compare with the results log (dc0098a; 8e26d0d for `MSET`).

```
scripts/bench-multikey.sh
scripts/bench-multikey.sh --collections
```

With `--collections` it measures one command on one large list or hash instead: `LRANGE`, `LPOP` of
every element, `HGETALL` and `DEL`, at 100,000 and 1,000,000 elements of 10 bytes.

## Troubleshooting

If a local build fails in `build-logic` (for example "Unresolved reference 'java'" or a missing
`build-logic.kotlin_module`) while `scripts/ci.sh` passes, another Gradle daemon may be building
the same directory. Editors can start their own, of a different Gradle version, which
`./gradlew --stop` does not stop. Check with `lsof +D build-logic`. If the editor started it,
disable the editor's Java or Gradle integration for this workspace (stopping the daemon is not
enough, because the editor starts a new one), then run `./gradlew --stop` and rebuild. See the
[journal](docs/journal.md) entry of step 2.1.

## Parser playground

For trying the parser by hand. It is test code and is not in the production jar.

```
./gradlew -q --console=plain :protocol:playground
```

Each line you type is one network piece. Write `\r`, `\n`, `\0`, `\t`, `\\` and `\xHH` for those
bytes; an empty line is an empty piece. `%request` and `%reply` switch the mode (with a new parser),
`%reset` starts a new parser, `%quit` leaves. After each piece it prints the values completed, the
parser state, the bytes consumed and whether a partial value is waiting.

A command in two pieces, cut inside a payload:

```
*2\r\n$4\r\nEC
HO\r\n$2\r\nhi\r\n
```

```
piece 1: 10 bytes '*2\x0d\x0a$4\x0d\x0aEC'
  value: (none completed)
  state: BULK (payload 2 of 4 bytes); open arrays (outermost first): 0 of 2
  consumed: 10 of 10 bytes of this piece, 10 in total
  partial value waiting: yes
piece 2: 12 bytes 'HO\x0d\x0a$2\x0d\x0ahi\x0d\x0a'
  value: array(2) [bulk "ECHO", bulk "hi"]
  state: START
  consumed: 12 of 12 bytes of this piece, 22 in total
  partial value waiting: no
```

A null bulk string inside a command is a protocol error:

```
*1\r\n$-1\r\n
```

```
piece 1: 9 bytes '*1\x0d\x0a$-1\x0d\x0a'
  error: BAD_LENGTH at offset 5 (invalid bulk length)
  reply: -ERR Protocol error: invalid bulk length\x0d\x0a
  consumed: 5 of 9 bytes of this piece (the bad byte is not consumed), 5 in total
  the connection would now close; %reset for a new parser
```

Replies, with a simple string cut in two:

```
%reply
:-42\r\n+O
K\r\n
```

```
Mode REPLY, default limits, new parser.
piece 1: 8 bytes ':-42\x0d\x0a+O'
  value: integer -42
  state: LINE
  consumed: 8 of 8 bytes of this piece, 8 in total
  partial value waiting: yes
piece 2: 3 bytes 'K\x0d\x0a'
  value: simple "OK"
  state: START
  consumed: 3 of 3 bytes of this piece, 11 in total
  partial value waiting: no
```

## Documents

- [Week 1](docs/week-1.md): what Sections 1 to 5 built, what was measured, and what is missing
- [Section 6](docs/section-6.md): the write-ahead log: what was built, checked and measured, and what is missing
- [Section 7](docs/section-7.md): power loss and the history checker: what was built, checked and found, and what is missing
- [Section 8](docs/section-8.md): flush, manifest and checkpoint: what was built, checked, measured and found, and what is missing
- [Guarantees](docs/guarantees.md): what holds after each failure type
- [Compatibility](docs/compatibility.md): supported command subset
- [Architecture decision records](docs/adr/README.md)
- [Decision log](docs/decision-log.md): smaller decisions and changes of direction
- [Engineering failure journal](docs/journal.md): bugs and surprises
- [Engineering rules](docs/engineering-rules.md): definition of done, tests, planted bugs, ADRs, CI and git
- [Results log](results/results-log.md): every measured number
