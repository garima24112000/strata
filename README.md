# Strata

Strata is a key-value store being built in Java 21. It is intended to speak RESP2 for a documented
subset of Redis commands, store data with its own LSM-tree engine, and replicate with defined
acknowledgements. Each guarantee will be stated per failure type and checked against recorded
client histories.

## Status

Section 2, first server and the I/O model, in progress. The I/O model and the rules for ordering,
visibility and commit are decided ([ADR-002](docs/adr/002-io-model.md),
[ADR-003](docs/adr/003-ordering-visibility-commit.md)). The `protocol` module has an incremental
RESP2 parser and a canonical encoder ([ADR-008](docs/adr/008-resp2-parser.md)). The `engine`
module executes `PING`, `ECHO`, `GET`, `SET`, `DEL`, `EXISTS` and `QUIT` on one executor thread,
holds uncommitted writes in a pending overlay, and releases each reply only after what it depends
on is committed; its commit stage commits at once and **persists nothing**. Its tests include a
property test of 10,000 random scripts against a model written from ADR-003. There is no network
server yet. Planted bugs (17 so far) are checked with `scripts/planted.sh` (below). Every test has
a time limit. Nothing is claimed about performance, durability or compatibility.

## Build and test

Needs a JDK 21 and git; Gradle comes with the wrapper. From a fresh clone:

```
git clone https://github.com/garima24112000/strata.git
cd strata
./gradlew build          # compile, run all tests, check the module graph
scripts/ci.sh            # the CI checks, exactly as they gate every commit
```

`scripts/ci.sh` is the project's CI; GitHub Actions is not used. It refuses to run with uncommitted
changes, builds exactly the HEAD commit in a temporary git worktree with `./gradlew clean build`,
prints the tests run per engine (JUnit Jupiter and jqwik) and the tries of each jqwik property, and
exits non-zero on any failure, if no tests ran, or if any test was skipped or aborted. The full log and test reports are kept in `build/ci/<commit>/`. It needs no GitHub
access. `scripts/ci.sh --publish` also posts the result as the commit status "local-ci", which the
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
of `scripts/ci.sh`; it must pass before a section closes. `scripts/planted.sh --module engine`
checks one module's bugs, and `scripts/planted.sh Q2 Q5` the bugs named.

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

- [Guarantees](docs/guarantees.md): what holds after each failure type
- [Compatibility](docs/compatibility.md): supported command subset
- [Architecture decision records](docs/adr/README.md)
- [Decision log](docs/decision-log.md): smaller decisions and changes of direction
- [Engineering failure journal](docs/journal.md): bugs and surprises
- [Engineering rules](docs/engineering-rules.md): definition of done, tests, planted bugs, ADRs, CI and git
- [Results log](results/results-log.md): every measured number
