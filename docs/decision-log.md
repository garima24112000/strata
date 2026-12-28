# Decision log

Purpose: small decisions and changes of direction that do not need an ADR.

## Entry template

```
### YYYY-MM-DD · Step N.M · <decision in a few words>
- Decision:
- Why:
- Alternatives considered:
```

## Open questions

Undecided. Each is settled by the step named, and the answer is then recorded as an entry below
(or in an ADR).

| Question | Settle by |
|---|---|
| What eviction means for data already in SSTables. | Step 12.1 |
| The plan's Day 15 asks for one profiled optimization; its completion checklist asks for three. Which applies. | Step 15.2 |
| What a write does when its effect depends on data that is only on disk (`INCR`, `SET NX`, `HSET`; ADR-010, section 1). | Section 9's design, before cache-miss reads are built |
| How `DBSIZE` counts once finding out whether a key exists can take a disk read (moved from Section 8; [ADR-011](adr/011-flush-manifest-checkpoint.md), section 8). | Section 9's design |
| Whether an `EXPIRE` of a string that is only on disk reads its value for the memtable, or stores the expiry alone (ADR-011, section 3). | Section 9's design |
| What limits the disk once compaction deletes tables (ADR-011, section 9). | Section 11's design |
| Whether the leader lease needs a majority to confirm each write, or only to confirm the leader (lease renewal) (ADR-006; B6). | Step 18.1 |

## Entries

### 2026-12-15 · Step 0.2 · The project plan stays private
- Decision: the plan lives in `private/plan.md`, which is gitignored. It is never committed, and its
  personal sections are never copied into tracked files. Accepted ADRs and tracked docs carry what
  the public repo needs.
- Why: the plan contains personal material that does not belong in a public repository.
- Alternatives considered: commit the plan as is; commit a redacted copy.

### 2026-12-15 · Step 0.2 · One section = one plan day
- Decision: work is split into sections. Section N covers plan Day N; Section 0 is setup. Each
  section has one branch and one PR.
- Why: each plan day already has its own tasks and "done when" checks, so a section has a clear scope
  and a clear gate.
- Alternatives considered: one section per week; one section per milestone or cut line.

### 2026-12-15 · Step 0.2 · Sections close on passing gates, not on dates
- Decision: a section is finished when its "done when" checks pass and the PR is merged after a
  manual test, not when its calendar day ends.
- Why: the gates are the evidence; closing on a date would allow unfinished work to be counted as done.
- Alternatives considered: time-box each section to its calendar day and carry leftovers forward.

### 2026-12-16 · Step 0.3 · Commits use the GitHub noreply address; history rewritten twice
- Decision: every commit is authored with the owner's GitHub noreply address. The history was
  rewritten twice during setup, to clean commit metadata, before anyone else used the
  repository, and the GitHub repository was recreated. Commit hashes in the docs were updated to
  match.
- Why: keep personal details out of a public history. Rewriting was safe only because no one
  else had cloned or built on the repository.
- Alternatives considered: keep the original history; change the address only for new commits.

### 2026-12-16 · Step 0.4 · Exact blocker gates for B1 and B2
- Decision: B1 must be closed before Section 6 (WAL) starts. B2's core (prefix failure, read-only
  mode, uncertain outcomes) must be working and tested before Section 8 (first SSTable code)
  starts; its Section 9 read-path work is an extension and closes the issue. The `blocker` label
  now points to each issue for its exact gate.
- Why: the plan's backlog says both issues block all storage work "after Day 4", but B2's own work
  is scheduled on Days 4–6 and 9, so that gate cannot hold for it. The plan's correctness design
  and risk table set the real gate: ordering, visibility and persistence failure are built and
  tested before any SSTable code.
- Alternatives considered: keep "after Section 4" for both; gate B2 entirely before Section 6.

### 2026-12-16 · Step 1.1 · jqwik pinned to 1.9.3
- Decision: use jqwik 1.9.3 and do not upgrade to 1.10 or later. The pin and its reason are also
  in a comment in `gradle/libs.versions.toml`.
- Why: 1.10 added a usage request from its author and prints an extra line on every run, so the
  project stays on 1.9.3. The licence (EPL-2.0) did not change.
- Alternatives considered: jqwik 1.10.2 (current release); our own seeded generator instead of jqwik.

### 2026-12-16 · Step 1.1 · JUnit 5.13.4
- Decision: JUnit BOM 5.13.4, the latest patch of 5.13 (JUnit Platform 1.13.4).
- Why: jqwik 1.9.3 is built against JUnit Platform 1.13.1, so the 5.13 line keeps both engines on
  the same platform minor version. Both engines were confirmed to run in the step 1.1 build.
- Alternatives considered: JUnit 5.14.5 (platform 1.14, what jqwik 1.10 needs); JUnit 6.1.3.

### 2026-12-16 · Step 1.1 · Module graph and base package
- Decision: base package `io.github.garima24112000.strata`, one subpackage per module. The
  permitted module dependencies are a table in `build-logic/src/main/kotlin/ModuleGraph.kt`:

  | Module | May depend on |
  |---|---|
  | protocol | nothing |
  | storage | nothing |
  | engine | storage |
  | replication | engine, storage |
  | server | protocol, engine, replication |
  | bench | server, engine, storage, protocol |
  | demo | server |
  | faults | nothing (for now) |

  The table lists what is permitted; a module declares only what its code uses now, so in step 1.1
  no module declares any Strata dependency. Any module's tests may use faults; faults must never be
  on a production module's runtime classpath. `verifyModuleGraph` runs in every module's `check`
  and fails the build on a declared edge outside the table or on faults in a resolved
  `runtimeClasspath` (also transitively).
- Expected change: faults → storage in Section 7 (simulated disk), with storage's tests using
  faults. That will be a deliberate change to this table, recorded here, not a workaround.
- Why: protocol and storage stay independent of the rest; replication ships WAL records and
  SSTables, so it may use storage directly; fault injection cannot leak into production code.
- Alternatives considered: `dev.strata` as base package (domain not owned); declaring every
  permitted edge now (would add dependencies no code uses).

### 2026-12-16 · Step 1.1 · No GitHub Actions; CI is scripts/ci.sh
- Decision: GitHub Actions is not used anywhere in this project, now or later. CI is
  `scripts/ci.sh`: it refuses a dirty tree, builds exactly HEAD in a temporary worktree with
  `./gradlew clean build` (no build cache, no daemon), prints the tests run per engine, and fails on
  zero tests. With `--publish` it posts the GitHub commit status "local-ci", which is a required
  check on main. Every step ends with `scripts/ci.sh --publish`.
- Why: GitHub Actions does not work on the owner's account.
- Limits, stated plainly: results are self-reported from one machine (the owner's Mac), so they
  are weaker evidence than hosted CI. A "local-ci" success says the script passed there; it does
  not prove it to anyone else. Anyone can reproduce a result by running `scripts/ci.sh` on the same
  commit from a fresh clone, without GitHub access. Nightly suites will run as a scheduled job on
  the Mac from Section 6. Linux-only tests, such as LazyFS, will run in Docker.
- Replaces hosted wrapper validation: the wrapper jar was checked against Gradle's published
  SHA-256 when it was generated, and `gradle-wrapper.properties` pins the distribution's SHA-256.
- Alternatives considered: GitHub Actions (does not work on this account); another hosted CI
  service; no published status at all.

### 2026-12-16 · Step 1.1 · Tests are counted per engine from Open Test Reporting XML
- Decision: the test task writes JUnit's Open Test Reporting XML (needs
  `junit-platform-reporting` on the test runtime classpath); `scripts/ci.sh` counts tests per engine
  from it and cross-checks the total against Gradle's JUnit XML.
- Why: Gradle's JUnit XML does not say which engine ran a test; the Open Test Reporting events carry
  the engine in each test's unique ID.
- Alternatives considered: inferring the engine from the test class; parsing jqwik's stdout report.

### 2026-12-16 · Step 1.2 · Ignore VS Code and Java extension output
- Decision: `.gitignore` ignores `.vscode/` and `bin/`.
- Why: VS Code's Java extension wrote `.vscode/settings.json` and compiled output to
  `build-logic/bin/` during this step, and `scripts/ci.sh` refuses to run on a tree with untracked
  files. `.idea/` was already ignored for the same reason. See the journal entry of the same day.
- Alternatives considered: deleting the folders (the editor recreates them); committing
  `.vscode/settings.json` (a personal editor setting).

### 2026-12-16 · Step 1.3 · Planted bugs are patch files checked by scripts/planted.sh
- Decision: planted bugs are no longer committed and reverted. Each is a patch file in
  `scripts/planted/`, listed in `bugs.tsv` with the test that must fail. `scripts/planted.sh`
  applies each alone to HEAD in a temporary worktree and requires that test to fail; the unpatched
  code must pass first. It is not part of `scripts/ci.sh` because it is slow, and it must pass
  before a section closes. ADR-008's test plan was amended to match.
- Why: the owner's instruction. A committed-and-reverted bug proves the tests caught it once, on
  that commit; a patch file can be checked again whenever the code or the tests change, and a
  patch that stops applying shows that the check needs attention.
- Alternatives considered: keep commit-and-revert (step 1.1, P8 in step 1.2); run the planted
  bugs inside `scripts/ci.sh` (too slow for every commit).

### 2026-12-16 · Step 1.3 · Time limits for every test
- Decision: JUnit Jupiter tests: 30 s each, in a separate thread. jqwik property tries: 10 s each,
  with the parser work on a worker thread (`TryTimeLimit`); after one try overruns, the property's
  later tries fail at once. A whole property: 5 minutes. A module's test task: 20 minutes (Gradle's
  task timeout, the backstop).
- Why: a parser that loops forever must fail a named test, not hang the build. A test running in
  the test thread cannot be stopped while it spins in a loop that never checks for interruption,
  so the work runs elsewhere and the test thread stops waiting. jqwik has no time limit and keeps
  its per-property state in thread-locals, so only each try's parser work, not the whole property,
  can be moved to another thread. Measured on 07b2b66 under heavy load (results log): the slowest
  JUnit Jupiter test took 0.76 s, about a fortieth of its limit, and a property's 10,000 tries took
  15 to 35 s (1.5 to 3.5 ms a try on average, against 10 s a try and 5 minutes a property), so the
  limits should not fail a correct but slow run.
- Alternatives considered: only Gradle's task timeout (it would not name the test); JUnit's
  default same-thread timeout (it cannot stop a spinning loop); stopping the JVM from a watchdog
  (the hung test would not be reported as failed).

### 2026-12-16 · Step 1.3 · Property seeds, replay and generator settings
- Decision: properties use a new random seed on every run, also after a failure
  (`jqwik.failures.after.default = RANDOM_SEED`). A failure prints its seed and a replay command;
  `-PjqwikSeed=<seed>` fixes the seed for a run. jqwik's reports go to the JUnit Platform, so the
  tries of each property are in the Open Test Reporting XML. Stream-level generators use uniform
  list sizes and no jqwik edge cases; the generators weight their own edge values instead, and
  coverage checks prove each edge is reached.
- Why: a fixed or replayed seed would test the same inputs every run. With jqwik's defaults, 54%
  of generated streams were empty and most others held one value (measured with the properties'
  statistics; see the journal).
- Alternatives considered: replaying the previous failing seed first (jqwik's default, but the
  owner asked for a new seed each run); a fixed seed per property.

### 2026-12-16 · Step 1.3 · ci.sh --check-reports
- Decision: `scripts/ci.sh --check-reports DIR` runs only the test-report checks on a tree already
  built in DIR. It builds nothing and posts nothing.
- Why: to prove that a check fires (for example that a skipped test fails CI) without committing
  a skipped test, since a normal run tests only committed code. The normal run calls the same
  function.
- Alternatives considered: committing a skipped test and reverting it.

### 2026-12-16 · Step 1.3 · Parser playground in test code, run through Gradle
- Decision: `ParserPlayground` is a `main` class in the protocol module's test code, run with
  `./gradlew -q --console=plain :protocol:playground` (a `JavaExec` task on the test runtime
  classpath).
- Why: it is for manual testing and must never be in the production jar; it uses package-private
  test views of the parser's state. Gradle supplies the JDK 21 toolchain and the classpath.
- Alternatives considered: a separate tools module (production code); a shell script calling
  `java` directly (needs the right JDK and classpath by hand).

### 2026-12-18 · Step 2.2 · Three open questions settled by ADR-002 and ADR-003
- Decision: closed three open questions, all settled in ADRs accepted on 2026-12-18.
  How commit gating is tested before the WAL exists: a commit-stage interface with a controllable
  test version and a manual test server ([ADR-003](adr/003-ordering-visibility-commit.md),
  section 8). What "no client sees a value whose write later fails" means per durability level:
  under `always`, a write that failed to be written or synced; under `everysec`, a write that
  failed to be written, with a failed sync treated as a durability failure of acknowledged writes
  (ADR-003, section 5). The per-connection limit on unanswered commands: 1,024 commands and 16 MiB
  of request bytes until the reply is released, plus a 16 MiB output limit with a stall rule
  ([ADR-002](adr/002-io-model.md), section 4).
- Why: each question had to be settled before the server and engine code of Section 2.
- Alternatives considered: listed in the two ADRs.

### 2026-12-18 · Step 2.2 · Test support copied into the engine module, not shared
- Decision: the engine's tests have their own copies of the jqwik time-limit and seed hook
  (`PropertyLimitsHook`, `TryTimeLimit`) and of `junit-platform.properties`, the same as the
  protocol module's except for the package and the replay command (`:engine:test`).
- Why: test sources of one module are not visible to another, and a shared test-support module
  would be a new edge in the module graph for two small classes. Copies keep each module's tests
  self-contained.
- Alternatives considered: a `test-support` module; Gradle test fixtures of `protocol` used by
  `engine` (an engine-to-protocol edge, which ADR-002 forbids even for tests in spirit).

### 2026-12-18 · Step 2.2 · The monitor-lock check covers main sources and test fixtures
- Decision: the build check for `synchronized`, `wait`, `notify` and `notifyAll` (ADR-002,
  section 5) runs on the main sources and test fixtures of `protocol`, `engine` and `server`, and
  not on their tests. It ignores comments, string literals and text blocks.
- Why: test fixtures run inside the server's tests and its manual test server, on the same threads
  as production code; tests themselves may use any JDK API to drive the code.
- Alternatives considered: main sources only; every source set; an ArchUnit rule (a new
  dependency).

### 2026-12-18 · Step 2.2 · Partial planted-bug runs
- Decision: `scripts/planted.sh --module NAME` checks only the bugs whose test task is in that
  module, and bug names check only those bugs. Only a full run counts for closing a section.
- Why: a full run takes one Gradle run per bug (protocol bugs alone took 21 to 39 minutes in
  Section 1); while working on one module, its own bugs are what need checking.
- Alternatives considered: a separate script per module.


### 2026-12-18 · Step 2.3 · Server choices made while building it
- Decision: the server is in `server` with these smaller choices:
  - A bulk reply larger than 16 KiB is written from the value's own array (header, value, CRLF),
    not copied into the output buffer through `RespEncoder`; smaller replies are gathered in a
    64 KiB buffer and written together when the outbound queue is empty. Writes go out in 64 KiB
    pieces so that the stall timer sees progress during a large reply.
  - When a client closes its side of the connection, the server closes the connection, as Redis
    does; replies not yet written are dropped, and its admitted commands still execute. At
    shutdown, end of input from `shutdownInput()` does not close the connection. **Superseded in
    step 2.4** (entry below): the "as Redis does" was never checked and is wrong.
  - The protocol-error command's request bytes are those consumed since the previous command.
  - Commands pipelined after `QUIT` are not read; `QUIT`'s arguments are ignored (Redis's arity).
  - Each closed connection is logged at INFO with its reason.
  - Log lines go through a queue to one platform thread, because `PrintStream` locks with
    `synchronized`, which would pin connection threads (ADR-002, section 5).
- Why: no copy of large values on connection threads; Redis's behaviour where the ADR is silent.
- Alternatives considered: `RespEncoder` for every reply (a 64 MiB copy per large `GET`); keeping
  a half-closed connection open to send its replies (not what Redis does).

### 2026-12-18 · Step 2.3 · The pinning check records one load test, not the whole suite
- Decision: `NoPinningTest` records JFR's `jdk.VirtualThreadPinned` in-process, with no threshold,
  while 500 connections run commands, after a control case that pins on purpose and must be seen.
  The other server tests are not recorded.
- Why: one recording around a known load gives a clear failure and a stack trace; a recording
  around the whole suite would need a JUnit launcher listener in every run, for little more
  coverage. ADR-002, section 5 is worded to match.
- Alternatives considered: a `LauncherSessionListener` recording the whole server suite.

### 2026-12-18 · Step 2.3 · The million-command test uses 4 MiB socket buffers
- Decision: `BackpressureTest.millionSmallRepliesAllArrive` sets 4 MiB socket buffers on the
  server's accepted socket and on the client, so 1,000,000 `PING` replies fit in the counted 16 MiB
  of output plus the kernel buffers. The large-reply test keeps the defaults.
- Why: with the default buffers on the development Mac the client was closed by the stall rule
  after 10 s (checked once, in step 2.3): the case ADR-002, section 4 describes, where a client that
  never reads must be closed. The test then shows both outcomes, each deliberately.
- Alternatives considered: a larger output limit in the test (would not test the default limit).

### 2026-12-18 · Step 2.3 · The history checker accepts two answers for a read in read-only mode
- Decision: when what a read touched was last written at or after the failure point F, the
  checker accepts `-UNCERTAIN` (the read ran before the failure) or the state at F - 1 (it ran in
  read-only mode). It never accepts a value written at or after F.
- Why: the engine reports a read's position as the last assigned seq, which does not change in
  read-only mode, so a read before and a read after the failure can have the same position.
- Alternatives considered: make the engine report position F - 1 in read-only mode (ADR-003,
  section 7 already says positions in that period mean "the state at F - 1"); left for Section 7's
  history checker to decide.

### 2026-12-18 · Step 2.4 · End of input means no more commands; replies are still written
- Decision: when the reader sees end of input, it stops admitting commands and nothing else. Every
  admitted command still executes and its reply is written; then the writer closes the connection.
  A partial command at end of input is dropped. A reset or a write error still closes at once. While
  the client is half-closed, the reader stays and applies the stall rule. ADR-002, section 6, now
  says this.
- Why: the step 2.3 choice (close at once, drop the replies) was recorded as Redis's behaviour but
  was never checked. Measured: `SET` then `GET` then a half-close got complete replies 0 times in
  200 from Strata and 200 of 200 from Redis 8.12.2 (journal, step 2.4). A client that writes its
  commands and then half-closes, such as `printf ... | nc -N`, must get its answers.
- Alternatives considered: closing at once (the old behaviour; loses replies); keeping the
  connection open without the stall rule after end of input (a client that half-closes and never
  reads would then hold its connection and its output forever).
- Supersedes: the half-close bullet of "Server choices made while building it" (step 2.3).

### 2026-12-18 · Step 2.4 · Redis behaviour is checked by comparing bytes with a real redis-server
- Decision: `scripts/compat.sh` compares Strata's replies with a real `redis-server`'s, byte for
  byte, over raw-socket cases; every difference is either fixed or listed in
  `scripts/compat/known-differences.tsv` with its reason and explained in compatibility.md. It is
  not part of `scripts/ci.sh`, because it needs `redis-server`; it must pass before a section
  closes. The comparison tool is Java test code started through Gradle (`:server:compat`), and
  starts Strata's production `Main` as a separate process. Claims of the form "as Redis does" in
  code and docs now name the compat.sh case that checks them, or say "unverified".
- Fixed from its first run: the unknown-command error omits `, with args beginning with:` when there
  are no arguments, and lists arguments while the list is under 128 characters (Redis's loop)
  instead of at most 8. Kept as differences: everything that ADR-008 decided (escaping and the
  32-byte cut in error text, the stricter parsing rules and limits, no quoted inline arguments),
  SET options (Day 4), and the cross-protocol guard's reply.
- Why: "as Redis does" was written twice in step 2.3 without being checked, and one of them (the
  half-close) was wrong (journal, step 2.4).
- Alternatives considered: a Python or shell client for the comparison (another toolchain to keep
  working); running it in ci.sh (CI would then need redis-server installed).

### 2026-12-18 · Step 3.1 · The server suite runs against both connection layers from one set of tests
- Decision: `TestServer` reads `-Dstrata.test.server`; the Gradle task `:server:testEventLoop` runs
  the server test classes again with `event-loop`, and `check` depends on it, so `scripts/ci.sh`
  runs both. Classes that start no server, and `NoPinningTest` (virtual threads only), carry the tag
  `layer-independent` (and jqwik's own tag where a class has properties) and run once. Every test
  server checks that it runs the layer its task asked for. Tests that need one layer whatever the
  task (`EventLoopDeathTest`) choose it themselves and are tagged to run once.
- Why: no copied tests; one place decides which layer a test server runs.
- Alternatives considered: running everything twice (the classes that start no server would only
  repeat); a JUnit parameter per test (every test signature would change).

### 2026-12-18 · Step 3.1 · Planted bug Q23 is made with the design it checks, not in step 3.2
- Decision: Q23 (the loop's wait recorded after the credit lock is released) and its test are part
  of step 3.1; the other planted bugs for the event loop come in step 3.2.
- Why: Q23 was asked for together with the design change it checks (ADR-001, section 4), and it is
  what shows that `ParkAgainstReleaseTest` can fail.

### 2026-12-18 · Step 3.1 · Named test points in concurrent code
- Decision: `ConnectionCredits`, `Credits` and `LoopWakeups` call `Interleaving.at(name)` at the
  points where another thread's step matters; production code uses a no-op. Tests run another
  thread's step on the same thread at exactly that point, so every order is checked
  deterministically, without sleeps or repeated runs. A point is placed so that no code can come
  between it and the action it marks (the "drained" point is inside the poll that finds the queue
  empty; journal, step 3.1).
- Why: the two earlier lost wake-ups were found by chance under load; an interleaving that a stress
  test hits once in thousands of runs is checked every time this way.
- Alternatives considered: stress tests only (non-deterministic); a model checker such as jcstress
  (another tool, and it does not run the real loop code with its fake selector).


### 2026-12-18 · Step 3.2 · A reply budget too, as its own setting
- Decision: besides the command budget, a turn takes at most `loopRepliesPerTurn` replies (256)
  from a connection's outbound queue. Both are `ServerConfig` settings, not constants, and neither
  is a command-line option of the production server.
- Why: the write side had the same problem as the read side, measured (journal, step 3.2): a
  backlog was written up to 9,362 replies per turn. Two settings let the benchmark vary each one
  alone and let tests use small values; the production command line stays as it was, because
  nothing yet shows that operators need to change them.
- Alternatives considered: one number for both (64 replies per turn was measurably worse than 256);
  constants in `EventLoop` (the benchmark would need a rebuild per value).

### 2026-12-18 · Step 3.2 · Leftover work is kept on a list of the loop's own, not signalled through LoopWakeups
- Decision: a connection whose command budget ran out goes on a list only the loop thread touches;
  the next select is a `selectNow`, and the list is served after that turn's ready connections.
- Why: no other thread is involved, so no wake-up flag, no `selector.wakeup()` system call and no
  new interleaving for `LoopWakeupsTest` to model.
- Alternatives considered: `wakeups.signal(this)` from the loop thread (correct, but a system call
  per budget-limited turn and a cross-thread path for work that never leaves the loop).

### 2026-12-18 · Step 3.2 · The fairness benchmark runs every part in its own JVM, from test code
- Decision: `LoopFairnessBench` (test sources, never in the production jar) is the server, a
  flooding client or the paced client; `scripts/bench-fairness.sh` starts each in its own JVM,
  interleaves configurations within a round, and can apply a measurement patch
  (`scripts/bench/turn-timing.patch`) in a temporary worktree.
- Why: clients in the server's JVM share its heap, garbage collector and scheduler, which is what
  the measurement is about; a timing patch must not be in production code or in the working tree.
- Alternatives considered: `redis-benchmark` for the flooding clients (it reports no latency for
  another client); timing kept in the production code (cost and clutter on the hot path).

### 2026-12-18 · Step 3.2 · compat.sh compares the two layers with each other, not only with Redis
- Decision: `scripts/compat.sh` runs against both layers; each must pass, and Strata's outcome of
  every case (full reply bytes and how the connection ended) must be identical on both.
- Why: two passing runs only show that the same cases differ from Redis; a difference in how they
  differ would be missed.

### 2026-12-18 · Step 3.2 · A planted bug for the reply budget as well (Q22c)
- Decision: Q22 has three variants, one per budget: no byte budget (Q22a), no command budget
  (Q22b), no reply budget (Q22c).
- Why: the reply budget was added in this step, and every budget needs a bug its test is proven to
  catch.

### 2026-12-19 · Step 3.3 · A "fail" planted bug must fail on its test's own check
- Decision: `scripts/planted.sh` reports MISSED for a bug marked "fail" whose test failed only on its
  time limit. A failure is a time limit only when the test framework's limit says so ("time limit
  exceeded"; JUnit's "...() timed out after N"); a test's own timed wait is the test's check.
  `TestServer.close` no longer waits a second full limit for idle after the test's own wait failed.
- Why: a time limit shows that something hung, not that the test's assertion saw the bug. Q12's
  message was hidden behind it for four sections.
- Alternatives considered: raising the time limit (hides the same problem later); shortening
  `TestServer`'s waits for every test (weakens the check of passing tests).

### 2026-12-19 · Step 3.3 · How the two servers are benchmarked
- Decision: `scripts/bench-servers.sh` runs the production server (`installDist`) and
  `redis-server` (persistence off, as a reference) under `redis-benchmark`, in a fresh process per
  server per round, order alternated, with a warm-up that is not counted. Same JVM flags for both
  Strata servers (`-Xms256m -Xmx2g`, G1, native memory tracking, a GC log). Memory is RSS, heap after
  a full GC and platform thread stacks; the idle step uses `redis-benchmark -I`. A case that fails a
  check is reported and left out of the medians. The script refuses to start under load or swap,
  raises only its own open-file limit, waits for local ports, and changes no system setting.
- Why: RSS alone overstates a JVM's live memory; a fixed heap ceiling keeps the two servers'
  footprints comparable; the decision rule needs medians and ranges over at least 5 rounds.
- Alternatives considered: one JVM for client and server (shares the GC and the scheduler); raising
  `kern.ipc.somaxconn` (needs sudo; recorded instead: 128).

### 2026-12-19 · Step 3.3 · Proposed: the event loop as the default server (not decided)
- Decision: none yet. The rule written in ADR-001 before the measurements gives the event loop
  (rule 2: +21% to +36% throughput with 500 and 5,000 clients; rule 3: 87% less heap and stack at
  5,000 idle connections; no real disadvantage). `ServerConfig`'s default stays `threads` and ADR-001
  stays Proposed until the owner approves.
- Why: see ADR-001, section 6, with the strongest argument against.

### 2026-12-19 · Step 3.4 · The event loop is the default server (ADR-001 accepted)
- Decision: `ServerConfig.defaults()` and `Main` run the event loop; `--server threads` runs the
  virtual-thread server. ADR-001 is Accepted, approved by the owner after their own
  `scripts/bench-servers.sh --quick` on 6b342d8. Both layers stay under the same suite.
- Why: ADR-001's rule, written before the measurements, gives the event loop (section 6); the
  short check agreed in direction. The decision covers these two implementations only; the argument
  against stays in the ADR.
- Alternatives considered: keeping `threads` until its buffers are made lazy (the strongest argument
  against; the rule compares the code as it is).

### 2026-12-19 · Step 3.4 · Tests name their connection layer; nothing follows the default
- Decision: each Gradle test task sets `strata.test.server` (`threads` for `:server:test`,
  `event-loop` for `:server:testEventLoop`) and `TestServer` refuses to start without it; a test of
  one layer's own mechanism names that layer; `scripts/compat.sh`, `:server:compat` and
  `CompatCompare` require it. Made in a commit before the default changed.
- Why: a fallback to a layer meant that changing the production default, or a typo in a property,
  could move tests to the other server without any test failing.
- Alternatives considered: letting `TestServer` follow `ServerConfig.defaults()` (then the switch
  would have moved the whole `:server:test` suite to the event loop and left threads untested).

### 2026-12-19 · Step 3.4 · The 64-byte reply overhead stays until Section 12
- Decision: ADR-002 records as a known limit that a queued small reply takes about 250 bytes of heap
  against 64 counted, so one connection at its output limit can hold about 60 MB, with no bound over
  all connections. The number is not changed now.
- Why: the overhead also sets how many small replies fit under the output limit, and so which
  pipelines are accepted before reading stops; changing it belongs with Section 12's memory
  accounting and its bound over all connections.
- Alternatives considered: raising it to 250 now (cuts the accepted pipeline of `PING`s from about
  243,000 to about 66,000 without the accounting that would justify it).

### 2026-12-20 · Step 4.1 · Refused option names are shown escaped but unquoted
- Decision: `-ERR SET option KEEPTTL is not supported`, `-ERR EXPIRE option NX is not supported` and
  `-ERR Unsupported option FOO` show the client's word through `ErrorText.showBare`: the escaping
  and the 32-byte cut of ADR-008, section 9, without the surrounding quotes.
- Why: ADR-009's accepted texts (section 5, question Q8, the manual test) and Redis's own
  `Unsupported option FOO` print the word bare; `ErrorText.show` always quotes. The escaping is what
  keeps raw client bytes out of an error reply, and it is unchanged.
- Alternatives considered: quoting (`'KEEPTTL'`), which differs from Redis for `EXPIRE`'s unknown
  options and from the accepted text.

### 2026-12-20 · Step 4.1 · Small departures from ADR-009's names
- Decision: the production clock is the constant `Clock.SYSTEM` (a method reference to
  `System.currentTimeMillis`), not a `SystemClock` class. ADR-009's
  `CreditsTest.aSetWithAnExpiryNeverReturnsMoreThanItTook` is
  `ExpiryCommandsTest.aSetWithAnExpiryNeverReturnsMoreThanItTook`.
- Why: a one-line interface constant needs no class. `CreditsTest` is tagged layer-independent and
  runs only against the threads layer; the credit change touched both connection layers, so the
  test runs where both are tested.
- Alternatives considered: a `SystemClock` class (no difference in behaviour); moving the tag off
  `CreditsTest` (its other tests start no server).

### 2026-12-20 · Step 4.1 · Planted E21 parks on the permit without checking the flag at all
- Decision: E21's patch makes the timed park wait on the thread's permit until its deadline without
  reading the wake-up flag.
- Why: ADR-009 words E21 as "checks the wake-up flag once, then parks on the permit alone". In the
  interleaving its test forces, the commit report sets the flag before the executor reaches the
  park, so any check of the flag saves it and the bug would never show. The patch is the timed form
  of Q17, which is what the test is for.
- Alternatives considered: checking the flag once before parking (not caught by the test, because
  that version is not wrong in this interleaving).

### 2026-12-20 · Step 4.1 · The history checker rejects a seq for a write that changes nothing
- Decision: besides "a write-class command without a seq must change nothing" (ADR-009, section
  11), the checker now also requires the converse: a write that got a seq must change something at
  its position and time (`SET NX` on a live key, `EXPIRE` of an absent key, `PERSIST` with nothing
  to persist, `DEL` of absent keys are errors if they got a seq).
- Why: ADR-003 says a write that changes nothing gets no seq; without the converse, a wrong seq
  would pass unnoticed. Self-test: `HistoryCheckerTest.aSeqForAWriteThatChangesNothingIsCaught`.
- Alternatives considered: none.

### 2026-12-20 · Step 4.1 · compat.sh compares by range inside the outcome
- Decision: a compat case may declare an integer range; integer replies inside it are rewritten to
  `:in[low,high]` in both servers' outcomes before any comparison, and other bytes are compared as
  before. Used only by `set-px-then-pttl` (99,000 to 100,000).
- Why: ADR-009, section 10. The rewrite has to be in the outcome itself, because compat.sh also
  requires Strata's outcome to be identical on both connection layers.
- Alternatives considered: comparing by range only against Redis (the layer check would then fail
  whenever a millisecond passed differently in the two runs).

### 2026-12-20 · Step 4.2 · The level-off test's bound is 14,000 keys, not 1.5 · V
- Decision: `ActiveExpiryTest.expiredKeysHeldLevelOffUnderSteadyCreation` allows at most 14,000 keys
  held (V = 10,000), against ADR-009's 1.5 · V = 15,000.
- Why: since step 4.1 the run is deterministic and holds 13,364 and 13,360 keys (13,333 predicted),
  so 15,000 caught only a regression of more than 12%. 14,000 is within ADR-009's 1.5 · V and
  catches about 5%. Planted E20 still fails it (79,361 and 220,116 keys held).
- Alternatives considered: a bound closer to the count (13,500), which would make the test depend
  on the seed and the sampling order rather than on the rate.

### 2026-12-20 · Step 4.2 · One cursor streams array replies on both connection layers
- Decision: `ReplyCodec.Cursor` produces a reply's bytes part by part (an array's header, then per
  element its bulk header, the stored value's own array and CRLF, or `$-1`). The event loop's
  `Large` is replaced by it and copies every part through its 64 KiB staging buffer within the
  turn's budget. The threads writer uses it for arrays and writes an element longer than 16 KiB
  straight from its array, as it does for a single large bulk. `encode(Result)` into one array is
  used only by tests and the manual server.
- Why: ADR-009, section 7a. One piece of code for the byte order of an array on both layers, so the
  layers cannot disagree; the jqwik property `CodecTest.anArrayStreamedInPiecesIsTheProtocolEncoding`
  checks it against the protocol encoder for any buffer size and large-value threshold.
- Alternatives considered: a separate writer loop per layer (two copies of the element order).
- Consequence: an array's counted output is computed when the executor fills its slot (the
  `executed` ticket call), by a loop over the element lengths on the executor thread: O(elements),
  no encoding and no copy. For 1,048,575 elements it is part of the 14.2 ms the executor spends on
  such an `MGET` (results log).

### 2026-12-20 · Step 4.2 · Test names and places that differ from ADR-009, section 9
- Decision: `CreditsTest.anIncrementThatGrowsItsValueNeverReturnsMoreThanItTook` is
  `CounterCommandsTest.anIncrementThatGrowsItsValueNeverReturnsMoreThanItTook`; the increment
  argument strings of `IntegerParsingTest` are sent over sockets by
  `CounterCommandsTest.incrementArgumentsAreStrictIntegers`, and `IntegerParsingTest` (engine) checks
  the parser and stored values. E23's patch is in `ReplyCodec.Cursor`, which both layers now use,
  rather than in `Large.of` and the writer. `RedisCliTest` used `INCR` as its example of an unknown
  command; it now uses `DECRBY` (still unknown, question Q11).
- Why: `CreditsTest` runs on one layer only (as in step 4.1); the engine cannot reach the codec;
  `Large` no longer exists.
- Alternatives considered: none.

### 2026-12-20 · Step 4.2 · The MGET stall test waits on real time
- Decision: `MgetCommandsTest.anMgetWhoseClientStopsReadingIsStoppedThenClosedByTheStallRule`
  waits for the stall rule's 2 s on the wall clock.
- Why: the stall timer runs on `System.nanoTime` (ADR-002, section 4), not on the executor's
  injected clock; it is what the test checks, as in `BackpressureTest`.
- Alternatives considered: an injectable clock for the stall rule (a change to ADR-002's mechanism,
  not in this step's scope).

### 2026-12-20 · Step 4.3 · The 2.5 GiB MGET test bounds live-heap growth at 16 MiB
- Decision: `MgetCommandsTest.aReplyAboveTwoGiBIsStreamed` reads the live heap (in use right after
  `System.gc()`) before the `MGET` and after every 256 MiB the client reads, and fails if it grows
  by more than 16 MiB. The sampled `totalMemory - freeMemory` peak it printed before is gone.
- Why: the peak included garbage, so it varied with collection timing (443 to 449 MB of 512) and
  could only have been bounded by the heap itself, which an out-of-memory error already enforces.
  Live heap after a collection is what the reply path holds. Measured growth was 2.2 to 3.0 MiB in
  four runs on both layers; 16 MiB is over 5 times that, and a quarter of one 64 MiB element, so
  holding a copy of even one element fails it. Server and client share the test JVM; the client
  holds only a 1 MiB buffer.
- Alternatives considered: a bound on the sampled peak (noise from garbage); `MemoryPoolMXBean`
  usage after the last collection (old-generation garbage remains after young collections, and
  collections happen when they happen, so it does not read the heap at chosen points).

### 2026-12-20 · Step 4.3 · How MSET is shaped and tested where ADR-009 leaves it open
- Decision: `Command.Mset` holds the pairs as sent; the executor keeps one `Put` per distinct key
  with its last value, in the order of last occurrence, so the engine (and planted E14) owns
  duplicate handling. `MsetCommandsTest` (both layers) is added for replies, arity, TTLs,
  `-READONLY` and the write credit, which ADR-009's list does not place at the socket layer.
  `MsetConcurrentReadersSocketTest` pipelines 8 commands per connection, and its key groups have 2
  to 10 keys; its 1 ms commit delay is real time, but only spreads commits so reads find pending
  `MSET`s: no outcome depends on it. In `ParallelClientsTest` the failure now always falls on an
  `MSET`: at the failure point the controller sends one naming every key on its own connection and
  fails the stage at its seq, so "a failure in the middle of an `MSET`" happens in every run, not by
  chance. Jedis's arity case uses `sendCommand`, because `Jedis.mset` refuses an odd count before
  sending. `bench-multikey.sh` adds `MSET` of the first 524,287 keys with the value they have.
- Why: each makes the check the ADR asks for deterministic or reachable.
- Alternatives considered: deduplicating in the codec (then the engine could not be tested for it);
  a random failure point in `ParallelClientsTest` (it would land on an `MSET` in only some runs).

### 2026-12-20 · Step 4.3 · Planted E19 submits all but the last pair on a hidden session
- Decision: ADR-009 describes E19 as "the codec turns `MSET` into one `SET` command per pair". The
  codec returns one command per request, so the patch adds `CommandCodec.split` (one `SET` per pair)
  and has the connection submit every `SET` but the last on a second session of its own whose
  replies are dropped, then admit the last as the request's command. The client gets one `+OK`,
  after the last `SET` commits, and other connections can execute between the `SET`s.
- Why: it is the bug the ADR names, at the server layer, without breaking the reply count (which
  would make the test fail on a framing error rather than on its own check).
- Alternatives considered: replying `+OK` once per pair (the client's replies go out of step, and
  the test would fail for that reason).

### 2026-12-21 · Step 4.3 · The manual test's active-expiry step watches the idle executor, not single slices
- Decision: step 11 of ADR-009's manual test (section 14) is run as: freeze the clock, load
  100,000 keys with `PX 1000`, `status` (100,000 in the volatile set), `clock advance 2000`, then
  `PING` from another window and `status` at once. The set is empty by the next `status`, under a
  second later, and `PING` answers at once. The step no longer asks to watch `expire` remove at most
  32 keys per slice.
- Why: a dry run of the manual test showed that an idle executor that finds expired keys runs slices
  back to back (ADR-009, decision 4: "back to back with inbox checks between them while idle and
  removing more than 25%"), so it removes all 100,000 before anyone can type `expire`, which then
  finds nothing. The 32-per-slice budget is checked by `ActiveExpiryTest.oneSliceExaminesAtMostTheBudget`
  (planted E5), not by hand. Steps 1 to 10 gave exactly the outputs section 14 expects, on both
  layers.
- Alternatives considered: making the console's `clock advance` hold off idle slices (a test-only
  mode that would show something production never does).

### 2026-12-21 · Step 5.1 · `clock real` needs a command after `clock advance`
- Decision: the manual console's help, the README and ADR-009's manual test (section 14, steps 5 and
  11) now say to send a command between `clock advance` and `clock real`, and step 5 advances by an
  hour first. Step 11's text now matches the decision of step 4.3. The console's behaviour is
  unchanged.
- Why: `clock real` reports the executor's floor minus the wall clock, and the floor moves only when
  the executor reads the clock. Without a command it printed 0 ms right after an advance of 10 s
  (reproduced on the manual server). With the old step's 10 s, the number also shrank to 0 while the
  tester typed.
- Alternatives considered: making `clock advance` read the clock on the executor. It would hide that
  time moves only with commands, which is what the console is there to show.

### 2026-12-21 · Step 5.2 · Open questions settled: list and hash storage, and the cut order
- Decision: lists and hashes are stored as one record per element or field under a small header per
  key ([ADR-010](adr/010-lists-hashes.md), section 1, accepted). If sections overrun, **Section 13
  (leveled compaction) is cut first, then only the demo half of Section 19**; the real-usage half of
  Section 19 stays.
- Why: storage: rewriting a list of 1,000,000 elements on every push would log 104 MB. Cut order:
  nothing depends on Section 13, and one compaction strategy is already a complete engine. The demo
  shows what the tests already prove, but nothing else produces real usage data, which the plan's
  completion list requires.
- Alternatives considered: ADR-010, sections 1 and 12.

### 2026-12-21 · Step 5.2 · EXPIRE and PERSIST take write credit for a header
- Decision: `EXPIRE`, `PEXPIRE` and `PERSIST` take at least key + 33 bytes of pending-write credit
  (it was key + 8), and the surplus on a string is returned at execution
  ([ADR-010](adr/010-lists-hashes.md), section 6).
- Why: on a list they stage the list's header (33 bytes), and credit is taken before the key's type
  is known. An inline `PERSIST l` is 10 bytes, so with the old bound it returned more than it took,
  which stops the server. ADR-010 as accepted did not list these three commands.
- Alternatives considered: a separate record for a list's expiry (a second write path for the header).

### 2026-12-21 · Step 5.3 · The seq of each list element lives in the memtable, not in the ring
- Decision: the committed ring keeps no seq per element. The seq that ADR-010's rules L-6 to L-8 need
  lives in the memtable's entries, and Section 8's design note decides their exact form.
- Why: in memory, commits apply in seq order, so the newest element at a reused index is always the
  one in the ring. Only flush and compaction compare seqs. Keeping them in the ring would cost 8
  bytes more per element (4.0 to 12.0 besides the elements' arrays) from now on, with no reader.
- Alternatives considered: a `long[]` beside the ring now.

### 2026-12-22 · Step 5.3 · The charge for a pending write: 832 B, 384 B per key, 48 B per element
- Decision: the pending-write credit counts these on top of a write's bytes (ADR-002, section 4). Every figure is at
  least 29% above the most heap measured for a small write on either layer, and a test compares the two.
- Why: the charge must stay above the heap when an object grows by a field. A test that measures is what makes
  a stated margin hold later.
- Alternatives considered: 512, 256 and 32 (the prototype: 850 charged against 846 measured, no margin); 640, 384 and
  40 (10% in the test).

### 2026-12-22 · Step 5.3 · The start script ends the process when the heap runs out
- Decision: `-XX:+ExitOnOutOfMemoryError` is in the production start script's default JVM options.
- Why: after an `OutOfMemoryError` the server's own stop needs memory and can fail, and then a process
  stays up that answers nobody. An exit (code 3) is something a supervisor or a client can see. Nothing is lost by
  it that the error had not already put in doubt.
- Alternatives considered: relying on the fatal-error handler (it failed in the measurement); `-XX:+CrashOnOutOfMemoryError`
  (writes a core dump, which can be as large as the heap).

### 2026-12-22 · Step 5.3 · The charge for a hash field: 192 B
- Decision: each field an `HSET` sets or an `HDEL` removes adds 192 B to the pending-write credit.
- Why: a pending field held about 148 B in an `HSET` of 5,000; 192 leaves at least 33% on every `HSET` case.
- Alternatives considered: 288, the first guess before measuring (100% headroom on large `HSET`s, so half as many admitted).

### 2026-12-22 · Step 5.4 · No limit on how much one command may read or pop
- Decision: `LRANGE`, `HGETALL` and pops with a count have no size limit of their own
  ([ADR-010](adr/010-lists-hashes.md), question 4, accepted).
- Why: measured on the real server in step 5.3, no large read or pop delays a `PING` on another connection longer
  than Redis does (medians of 3 rounds; the table in ADR-010, section 6, and the results log, a176d2b).
- Alternatives considered: a limit per command, which would refuse requests that Redis serves.

### 2026-12-22 · Step 5.4 · Benchmarks: raw output is kept, and a script's limits are not overridden
- Decision: raw benchmark output stays in the main clone's `build/`, also when the run used a temporary worktree.
  A script's load or swap limit is never overridden without the maintainer's agreement: if it blocks a run, what is
  using the machine is reported and the run waits. The rule is in the [engineering rules](engineering-rules.md).
- Why: the throughput comparison of step 5.3 ran with the swap limit overridden, and its raw files were deleted with
  its worktrees, so only the medians are left to check. It was repeated on a quiet machine in step 5.5, for the whole of Section 5: no case slower (results log, 2026-12-23).
- Alternatives considered: accepting the comparison as it is (its noise hides a difference of a few percent).

### 2026-12-22 · Step 5.4 · The version INFO shows is `0.1.0-dev`
- Decision: `strata_version` comes from a file in the server's resources, `strata-version.txt`, which says `0.1.0-dev`.
  Approved by the owner on 2026-12-22.
- Why: nothing has been released, and `-dev` says so. It is a file, not a commit hash, so the build stays reproducible
  and needs no git.
- Alternatives considered: the commit hash (needs git at build time); no version (a support question would start with a guess).

### 2026-12-22 · Step 5.4 · DBSIZE is exact, at the cost of a lookup per written key
- Decision: the executor counts keys as writes execute, so each written key without a pending write is looked up in
  committed state ([ADR-010](adr/010-lists-hashes.md), section 7).
- Why: an exact count that costs the same for any number of keys. The effect on throughput has not been measured; step 5.5's comparison covers it. (Measured on 2026-12-23: no slowdown for `SET` of one key; many keys and `MSET` are not measured.)
- Alternatives considered: counting at commit time, plus the pending entries on each `DBSIZE` (cost grows with the pending writes).
- When the lookup can be a disk read, keep it, make `DBSIZE` an estimate, or count differently: decided in Section 8's
  design note (owner, 2026-12-22).

### 2026-12-22 · Step 5.4 · CI needs Python
- Decision: `scripts/ci.sh` runs `scripts/clients.sh`, which needs `python3` 3.12 or later, and PyPI on its first run. The
  packages are pinned with hashes and cached in the main clone's `build/clients/`.
- Why: it is the only way to test redis-py on every commit (ADR-010, question 6). From 3.12 on the pinned packages need no others.
- Alternatives considered: a list of accepted failures, as `compat.sh` has. Not for the suite in CI: it accepts none. The
  upstream selection has one (`compat/redis-py/upstream.tsv`).

### 2026-12-22 · Step 5.5 · The parallel history run also fails inside a pop
- Decision: `ParallelClientsTest` runs twice, once with the commit failure at an `MSET` and once at a client's own pop that
  leaves elements in the list ([ADR-010](adr/010-lists-hashes.md), section 10). Each client sends 1,600 commands, not 400.
- Why: the failure always fell on an `MSET`, so no history held a pop whose own commit failed. The length is explained in
  the [journal](journal.md).
- Alternatives considered: a random failure point (it would land on a pop in only some runs).

### 2026-12-23 · Step 6.2 · ADR-004 accepted: the nine decisions
- Decision (owner, 2026-12-23), as recommended in [ADR-004](adr/004-write-ahead-log.md):
  1. The server runs at `always` unless told otherwise.
  2. Under `everysec` at most 32 MiB of acknowledged log records are unsynced; a warning at 2 s, no new acknowledgements from 10 s.
  3. When the disk stalls, new writes wait at the gate; they do not get an error.
  4. `--durability none` stays, with a loud warning.
  5. No way to start past damaged synced records.
  6. The log stops at 8 GiB until Section 8 can shrink it; the server is then read-only.
  7. The log may use up to three threads.
  8. The 1,000 crash cycles are run by hand before the section closes.
  9. The last log file is rewritten at every start.
- Why: each reason is in ADR-004, "Decisions on the questions".
- Alternatives considered: in the same place.

### 2026-12-23 · Step 6.2 · The log id is part of every record's checksum, and is secret
- Decision: a record's CRC32C covers the log id, the length and the body, and the log id is never shown. A record found by the search after a bad one must also have
  a plausible seq, synced and time ([ADR-004](adr/004-write-ahead-log.md), section 8). The next record need not follow it in sequence.
- Why: the search looks inside values, which clients choose. A forged record could make an ordinary interrupted write look like damage, and the server would
  refuse to start.
- Alternatives considered: also requiring the next record (real damage just before the last record would be cut silently, and a forger is not
  stopped); a keyed 64-bit checksum (a cost for every record, against a chance that is already small).

### 2026-12-23 · Step 6.3 · Every record has a keyed 64-bit tag
- Decision (owner, 2026-12-23): each log record ends with a SipHash-2-4 tag of its fixed fields and its CRC32C. The 128-bit key is chosen with the directory and
  stands in every file's header. The search after a bad record accepts a later record only if its tag is right ([ADR-004](adr/004-write-ahead-log.md), sections 1 and 8). The format is still version 1, because
  nothing was released.
- Why: with the log id in a CRC, a value full of guesses had a 1 in 1,260 chance of blocking a start after a crash. With the tag it is 1 in 6 × 10^12.
- Alternatives considered: leaving it as it was; HMAC-SHA-256 (much dearer for each record); a key in a file of its own (one more file whose loss loses the log).
- Consequence: the search no longer adds up the checksum of a candidate. A right tag proves its synced field even if its effects are damaged. The CRC
  arithmetic that this needed (`Crc32cMath`) and its property test are gone.
- Also decided: "a right checksum on an impossible record stops the start" holds only for records read in sequence. The search has always passed over a candidate that breaks a rule.

### 2026-12-23 · Step 6.3 · The benchmarks of earlier sections run without the log
- Decision: `scripts/bench-servers.sh` and `scripts/bench-multikey.sh` start Strata with `--durability none`. `bench-servers.sh --durability always` measures the log.
- Why: their numbers are compared with earlier ones and with a `redis-server` that saves nothing. With the log, most of the time would be the drive's sync.
- `scripts/compat.sh` and `scripts/clients.sh` use the default level in a temporary directory, so they test the server people will run.

### 2026-12-23 · Step 6.3 · The tag stays, although it costs more than 3% on pipelined writes
- Decision (owner, 2026-12-23): the keyed tag in every record stays. Its measured cost at `always` is accepted: none with 50 clients, 4.1% and 4.4% with pipelined `SET`s, and 3.1% to
  5.8% in later sessions. That is below the 10% that ADR-001 counts as a real difference.
- Why: without it a value full of guesses has a 1 in 1,260 chance of blocking a start after a crash; with it, 1 in 6 × 10^12.
- Alternatives considered: a hash written out without loops, same format. It was faster than the present one in 8 of 8 rounds, but still cost 3.1%, and the rule set before the run asked
  for less than 3%, so it was not adopted. Computing the tag on another thread would change ADR-004's threads.
- Causes found and ruled out: [ADR-004](adr/004-write-ahead-log.md), section 8, "The cost of the tag".

### 2026-12-23 · Step 6.4 · The hash without loops waits for Section 15
- Decision (owner, 2026-12-23): the present SipHash code stays. The version written out without loops, with the same format, is a candidate for Section 15's profiled optimizations.
- Why: it was faster in 8 of 8 rounds, but the pipelined `SET`s still cost 3.1% against no hash (5.8% as built), and it is more code to read. Measurements: [results log](../results/results-log.md), 2026-12-23,
  "Hash without loops".

### 2026-12-23 · Step 6.4 · The crash harness uses small log files
- Decision (owner, 2026-12-23): the size at which a new log file starts can be set in code. The crash harness sets 500 bytes, so that kills also land while a file is being created. The production command line has no such option.
- Why: with 64 MiB the harness never reached a second file, so only simulated stops covered that moment.
- Alternatives considered: writing 64 MiB in each cycle (slow, and the kill would still rarely hit the change).

### 2026-12-23 · Step 6.5 · Four points of `everysec` settled while building it
- Decision (owner, 2026-12-23), all in [ADR-004](adr/004-write-ahead-log.md), section 6:
  1. T_stop is checked before a write and again before its acknowledgement.
  2. After a long stall the gate may need a second sync to open.
  3. The alert also covers a write or a change of file that hangs, at both levels.
  4. After a failure a second log line says whether everything acknowledged is synced, or which seqs a power failure can lose.
- Why: a `write` can itself hang on a stalled disk and return after T_stop; the first sync covers only what was written before it began; under `always` nothing acknowledged is
  unsynced, so an alert about ages alone would stay silent; and after a failure the operator needs to know what is at risk.
- Alternatives considered: checking T_stop only before the write (it would acknowledge records whose write took longer than T_stop).

### 2026-12-23 · Step 6.5 · The extra sync at a change of file waits for Section 15
- Decision (owner, 2026-12-23): the old file is always synced before a new one starts, also under `always`, where it is already synced. Leaving that sync out is a candidate for Section 15's
  profiled optimizations, beside the hash without loops.
- Why: it is one sync for each 64 MiB of log, and the rule "only the last file can hold unsynced records" stays in one place, without a case for each level.

### 2026-12-24 · Step 7.2 · ADR-005 accepted, with torn sectors and old blocks in the model
- Decision (owner, 2026-12-24): [ADR-005](adr/005-power-loss-history-checker.md) is accepted with its seven recommendations: the disk model; the general question of old blocks in Section 8; all test disks in `faults`, and
  `ForgetfulDisk` dropped; up to 30 s more for CI; LazyFS in a container with `SYS_ADMIN` and `/dev/fuse`, only when the owner has started Docker; closing the section without LazyFS if it does not run, stated in guarantees.md;
  power-loss claims from simulation only, with the words "simulated" and "if the disk honours fsync".
- Two changes: the disk also leaves torn sectors, partly new data and partly garbage, at a low rate; and blocks of deleted or rewritten log files in unsynced regions.
- Garbage over *synced* bytes in the sector being written is simulated too, but as a separate kind that no guarantee covers. Recovery must then follow ADR-004's rule for damage exactly.
- Why: not every drive promises to write a sector whole, and some file systems can show freed blocks.

### 2026-12-24 · Step 7.2 · A random value for each log file, in every tag
- Decision (owner, 2026-12-24): each log file has a random 8-byte value in its header, and every record's tag covers it, so a record of another file is junk and not damage. The format stays version 1, because nothing has been
  released; a log written before this step is refused.
- A start gives the copy of the last file a new value and its records new tags. Otherwise the freed blocks of the original would still pass.
- The header grows from 64 to 72 bytes. Its 4 reserved bytes would have held only 32 bits.
- An empty last file whose header does not fit its place counts as an interrupted creation: a freed block of a log file begins with a whole header ([journal](journal.md), step 7.2).
- Alternatives considered: one value for each start (two files of one start would share it, and Section 8 deletes files while the server runs); mixing the value into the key of the tag (free, but not how SipHash is meant to be used).

### 2026-12-24 · Step 7.2 · The module faults may depend on storage
- Decision: the table of permitted dependencies (step 1.1) now has faults → storage. All test disks live in `faults`; the tests of `storage` and `engine`, and `engine`'s fixtures, use it. `verifyModuleGraph` still refuses
  `faults` on a production runtime classpath.
- `SecretForms` stays in `storage`'s test fixtures: it reads a file's header, which only the package `storage` can.
- Why: planned in step 1.1 and accepted with ADR-005: one place for test disks, and one idea of what a power failure is.
- Alternatives considered: keeping the disks in `storage`'s fixtures (ADR-004's first plan).

### 2026-12-24 · Step 7.3 · No migration for the new log format
- Decision (owner, 2026-12-24): the format change of step 7.2 (a value for each log file, a header of 72 bytes) gets no migration and no version number of its own. Log directories written before it are refused, and none has to be kept.
- Why: nothing has been released, so no log exists that anyone relies on.
- Also settled: about 1 in 10 random states with a torn sector is the right rate ([ADR-005](adr/005-power-loss-history-checker.md), section 1).

### 2026-12-24 · Step 7.3 · Fewer places for a power failure, with nothing left out
- Decision: of several places between two changes of the simulated disk only the last one is tried, and a run in CI has 600 commands ([ADR-005](adr/005-power-loss-history-checker.md), section 2, step 7.3).
- Why: with every note counted as a place, 8 runs on one connection layer took about 90 s and made 333,000 states, most of them the same ones again. The plan is 30 s and 60,000 states for both layers.
- Alternatives considered: fewer states at each place (would leave out real ones); remembering states that were seen (more code, and each state still has to be built).

### 2026-12-24 · Step 7.4 · How much the power-loss runs cover
- Decision (owner, 2026-12-24): the run with the real B of 32 MiB is made on one connection layer only, because B belongs to the log. `scripts/power-loss.sh` runs 1,000 times at each level before a section closes; its default stays 60.
- Why: the limit is enforced below the connections, and the runs with a small B use both layers.

### 2026-12-25 · Step 8.1 · Design of the flush, the manifest and the checkpoint (proposed)
- Decision: [ADR-011](adr/011-flush-manifest-checkpoint.md) is written, with the status "Proposed". Nothing in it holds before it is accepted, and no code changed in this step.
- Moved: how `DBSIZE` counts (step 5.4 left it to Section 8) goes to Section 9's design. In Section 8 all data stays in memory, so the lookup never reads the disk. What it will cost depends on Section 9's bloom filters and on its rule for writes that need
  data from the disk.
- Answered there, if accepted: the form of element seqs in the memtable (one for each push; step 5.3), old blocks in tables (the sync order is enough, a value for each file is kept as detection; ADR-005, question 2), and the 8 GiB cap (it counts log and tables until
  compaction exists).
- Found while designing, both between accepted ADRs, and open until ADR-011 is accepted:
  1. ADR-004, section 2, says that deleting log files oldest first leaves no gap. On the disk of ADR-005 it can. A throwaway program on the simulated disk showed it: of six files, five deleted, the first and the last were left.
  2. ADR-009 has the checkpoint store the highest record time. That is too low for the clock after a restart if a flush has dropped an entry that expired after the last record.
- Alternatives considered: in ADR-011, for each choice.

### 2026-12-25 · Step 8.2 · ADR-011 is accepted
- Decision (owner, 2026-12-25): ADR-011 accepted ([flush, manifest and checkpoint](adr/011-flush-manifest-checkpoint.md)), with all its recommendations.
- That includes the answers to the two problems found in step 8.1: deleting log files can leave gaps, and the chain rule handles them; and the manifest stores a clock floor.
- Added to its section 7, step 5: when the chain's first file starts at K + 1, the record at K is not in the log, and the first file's time floor is checked against the manifest's time of K instead.
- ADR-004 and ADR-009 are amended in the steps that build each change, not now.

### 2026-12-25 · Step 8.2 · Details of the table and manifest files
- Decision: an entry of 4 KiB or more has a block of its own, so an open block is closed before it; the 4 KiB are counted without the checksum. ADR-011, section 3, could be read in two ways; now it says this.
- The writer checks order, seq range and headers by the same code as the reader, and refuses a wrong entry. So a mistake in a flush shows when the table is written, not at the next start.
- A manifest is also refused if its checksum is right but its tables do not join from 1 to K (T-2), list a number twice, or reach the next table number.
- A wrong table or manifest is reported with file and offset (`DamagedFileException`). A newer version is named before any other check, because it may change everything behind the version.
- The classes are visible only inside `storage` until the step that uses them. The server's behaviour has not changed.
- The two stored examples (`table-v1.hex`, `manifest-v1.hex`) come from a separate program, like the log's.
- Alternatives considered: a reader that trusts a right checksum (a bug in the writer would then be read as data).

### 2026-12-26 · Step 8.3 · Details of the memtables
- Decision: the server runs without memtables until step 8.4. They are a setting of the executor (`ExecutorSettings.withMemtables`), off by default. Nothing writes them into tables yet, so frozen ones would pile up until the heap is full.
  At `--durability none` there will be none in any case (ADR-011, section 2).
- A record is added to the memtable right after the in-memory map has applied it. The map has then checked that the record fits, and an `EXPIRE` of a string finds its value there.
- An entry is charged for its key and value although the in-memory map usually shares them (ADR-011, section 1): after an overwrite the memtable is the last one that holds them.
- The log bytes of a memtable are computed again at the commit, from the same code that sizes the log record. The log thread does not report them, so the freeze needs nothing from another thread.
- Left for step 8.4: a frozen memtable will also have to keep the time of its last record and the time its expired entries were compared with (ADR-011, sections 3 and 7).
- Alternatives considered: memtables on in the server at once (a server that overwrites keys would run out of heap); keeping the runs of a list in an array list (more heap for the many lists with a single push).

### 2026-12-26 · Step 8.4 · The memtable stays a hash map beside the in-memory map
- Decision (owner, 2026-12-26): the design of ADR-011, section 1, stays, after a third measurement (results log, e3b6b8a).
- Why: the whole server loses 5.1% (`SET`), 4.3% (`RPUSH`) and 8.7% (`HSET`), all under ADR-001's limit of 10%. The executor alone loses more, about 20% for `SET` and 13% for `HSET`, but it is not what limits the server.
- The machine was on battery with a browser open. In the part for the executor alone so many runs were disturbed that the script calls it not measured; the decision rests on the whole server's numbers.
- `HSET` is close to the limit: it is measured again in step 8.9.
- A candidate for Section 15, because of the executor's cost: a list of changes that the executor only appends to and the background thread sorts, instead of a second map.
- Alternatives considered: building that list now (it also has to find replaced entries, for the charge and for the size of a table, so it needs a design of its own).

### 2026-12-26 · Step 8.4 · Details of the flush and of the start
- Decision: memtables are no longer a setting of the executor. They come out of the start (`StartState`), because its replay fills the first one, and `DurableLog.open` gets their limits. The server passes none until the gate exists (step 8.6), so it writes no tables. It would read tables that are there.
- The installer replaces the manifest in one go (ADR-011, section 6, steps 4 to 7); a stop is looked at before steps 1 to 4 only.
- What a flush may drop is decided by one time for each memtable: the time of the first record behind it, or the executor's time if there is none (ADR-009, E-5).
- A start with memtables freezes what it replayed at most once, after the replay, however large it is. A long log from before the tables becomes one table.
- The start reads only the chain of log files already now, although no file is deleted before step 8.5. Files before it are counted, not read.
- Half of the power-loss runs of the server write tables, half do not, because the server that ships does not yet.
- The history checker lets an entry be missing after a restart if it has expired at the time the server starts with. An entry that is there must be right, expired or not.
- Alternatives considered: replacing the manifest by separate steps with a stop between them (a half-made manifest helps nobody, and the table is complete); keeping the memtables in `ExecutorSettings` (the replay's memtable would need a way around it).

### 2026-12-26 · Step 8.5 · Who deletes log files, and what a failed directory sync means
- Decision: the thread that installed a manifest deletes the log files behind it, before the next install. No thread of its own, no timer.
- Every sync of the directory goes through one guard (`GuardedDirectory`). The first failure is final for the log thread and for the flushes, at once and not only after the commit stage has reported it.
- After any failure no log file is deleted. The next start does it, behind a manifest that it has written again.
- `INFO`'s size of the log no longer counts leftover files: a start deletes them.
- The simulated disk can now fail a sync of the directory. The changes of names that it should have saved stay uncertain until a newer change of the same name is synced.
- The crash tests no longer compare with a replay of the whole log, which is gone. They compare with the client's commands, run once more on a server without a disk.
- Alternatives considered: only a flag that the installer looks at before it deletes (the failed sync of a flush could still make a new log file look safe); deleting on the log thread (its writes would wait for it).

### 2026-12-26 · Step 8.6 · The gate, the disk limit, and memtables on by default
- Decision: the real server writes tables at `always` and `everysec`, with 64 MiB, 256 MiB, 2 threads and at most 2 waiting memtables. At `none` there are none. There is no option for these numbers.
- A full memtable is frozen only when fewer than 2 wait. Until then it stays the active one, and the log thread waits before its next record.
- A stop or a failure opens the gate, because nothing is installed after either.
- `--max-log-bytes` is now `--max-disk-bytes` and counts log files and tables. The old name is not accepted: nothing has been released.
- A warning about flushes is separate from the one about the log's disk, and so is its field in `INFO` (`flush_stalled`): the log's disk can be fine while flushes are slow.
- Alternatives considered: freezing a third memtable and closing the gate then (one more waits than the ADR says); keeping the gate closed during a stop (the log thread would wait until the stop's limit, and accepted writes would be answered `-UNCERTAIN`).

### 2026-12-26 · Step 8.7 · The whole server with flushes, under the history checker
- Decision: most power-loss and crash runs have small memtables and log files, and some the server's own. With its own sizes no such run is long enough to write a table.
- Each place at which the power fails also gets one state with a torn sector, instead of a higher rate among the random states: where few pieces are loose all states are tried, and those had none.
- The tables alone are checked by the code that reads them at a start, in a copy, before anything else opens it.
- The crash harness keeps each deleted log file under a second name, because it takes the time of every write from the log.
- `power-loss.sh` also makes a few runs with the real limit of 32 MiB, half of them with tables. Before, only the test did.
- Alternatives considered: a second reader for the tables, only for tests (it would have to follow each change of the format, and the tables are also compared with the clients' commands); reading the time of old writes from the tables (they do not have it, and the check would believe what it checks).

### 2026-12-27 · Step 8.8 · LazyFS with tables and log deletion
- Decision: on LazyFS the crash harness has the same sizes as without it: small memtables and log files, and one server in five with the shipped sizes. With a torn write the log stays one large file, because LazyFS must be told the file's name before the write.
- M5 (a table is not synced before the manifest names it) is planted there next to H1 (a log batch is not synced), because tables are what is new. After the planted bugs the clean code runs again.
- The two levels run side by side, each in its own container with 2 processors.
- A deleted log file is copied, not linked, when the harness keeps it on another file system than the data.
- The packages of the image come from Debian's archive as of a fixed day; the base images and LazyFS were fixed already.
- Alternatives considered: a newer Debian or Ubuntu for the image (LazyFS names only Debian 11 and Ubuntu 20.04 as tested); an option of the server to skip its check for free space (a change of the server for the sake of a test).

### 2026-12-27 · Step 8.9 · The crash harness compares each log record with the command that made it
- Decision (owner): where several commands without a reply explain what is read, the log's record chooses, and it must match one of them exactly. It never adds a command, a value or an order that no client sent.
- Records of acknowledged writes are compared in the same way, because it costs nothing more and finds more.
- What a record must be is worked out in the test code, from the command and the checker's own states. Only where a list or a hash lies, which no client sees, comes from the records before it.
- Alternatives considered: let the tables choose (then R8 would judge the tables by themselves); keep every way that fits until the end (the ways multiply over the cycles, and a wrong record would still not be noticed).

### 2026-12-27 · Step 8.9 · The flush limits stay
- Decision: 64 MiB, 256 MiB of log, 2 waiting memtables and 2 threads stay. At full speed no sample had more than one memtable waiting (ADR-011, section 13).
- A start with a full disk takes over a minute with tiny values. That is left to Sections 9 and 11, and is said in guarantees.md.
