# Engineering failure journal

Purpose: every bug and surprise, planted or real, with its reproduction, root cause, fix and guarding test.

## Entry template

```
### YYYY-MM-DD · Step N.M · <short title>
- Symptom:
- How found:
- Minimal reproduction:
- Root cause:
- Fix commit:
- Regression test:
- Planted or real:
```

## Entries

### 2026-12-16 · Step 1.1 · jqwik 1.10 adds a usage request and an extra output line
- Symptom: while checking current versions for step 1.1, the jqwik 1.10 release notes and user
  guide turned out to carry a usage request from its author, and 1.10 prints an extra stdout line
  on every engine run, so the project stays on 1.9.3.
- How found: reading jqwik.net release notes and user guide before choosing a version.
- Minimal reproduction: run any jqwik 1.10.x property and read the test task's stdout.
- Root cause: a deliberate upstream change in jqwik 1.10, not a defect. The licence is unchanged
  (EPL-2.0).
- Fix commit: 41609a1 (jqwik pinned to 1.9.3, reason in the version catalog and decision log).
- Regression test: none; the pin and its comment in `gradle/libs.versions.toml` guard it.
- Planted or real: real (a surprise, not a bug).

### 2026-12-16 · Step 1.1 · ci.sh could remove the worktree while Gradle was still running in it
- Symptom: on an interrupted `scripts/ci.sh` run, the test JVM was in a different process group
  from the one the script stops. The worktree was removed after the script stopped its own group,
  without waiting for that JVM. In the two runs observed, the processes exited on their own within
  a second, so nothing visible went wrong; the bug is the race.
- How found: the step 1.1 interrupt proof. `ps -axo pid,pgid,command` taken just before SIGINT
  showed the test JVM in process group 93320, while the build's group was 93288.
- Minimal reproduction: run `scripts/ci.sh` at commit c7bd792, send SIGINT while `:protocol:test`
  runs, and compare the process groups of the Gradle client and the test JVM.
- Root cause: with `--no-daemon`, Gradle 9.9.4 forks a single-use daemon ("To honour the JVM
  settings for this build a single-use Daemon process will be forked"), which runs in its own
  process group. Killing the build's group stops only the client; the daemon and its test JVM stop
  later, by themselves, when they notice the client has gone.
- Fix commit: b3389dd (before removing the worktree, wait for every process that has a file or
  working directory inside it, found with `lsof +D`, then TERM and KILL any that stay).
- Regression test: the interrupt proof, rerun on b3389dd: the script printed "waiting for
  processes still using the worktree: 94936 95489", then "have exited", then removed the worktree.
  It is a manual check, not an automated test; nothing reruns it automatically.
- Planted or real: real.
- Related note: a background job started by a non-interactive shell ignores SIGINT, and bash
  cannot trap a signal that was ignored when it started. So `scripts/ci.sh &` from another script
  cannot be stopped with SIGINT; use SIGTERM, which is handled the same way. Interactive Ctrl-C
  works.

### 2026-12-16 · Step 1.2 · PLANTED: bulk payload allocated at its declared length (P8)
- Symptom: a client that declares a 64 MiB bulk string and sends 10 bytes makes the parser hold
  64 MiB.
- How found: planted on purpose to prove the allocation test catches it (ADR-008, P8).
- Minimal reproduction: at commit 4c81b2f, `RespParser.forRequests(RespLimits.defaults())` fed
  `*1\r\n$67108864\r\n0123456789`; `retainedCapacity()` is 67108864.
- Root cause: `finishNumber` allocated `new byte[declared]` instead of
  `new byte[Math.min(declared, INITIAL_PAYLOAD_CAPACITY)]`.
- Fix commit: 9420f05 (`git revert` of 4c81b2f; the tree equals c79ccc2's).
- Regression test: `AllocationTest`. On 4c81b2f, `scripts/ci.sh --publish` failed with
  `aDeclared64MiBBulkWithTenBytesHoldsAtMost16KiB`: "retained 67108864 bytes for 10 received", and
  `payloadCapacityGrowsWithTheBytesReceived`: "capacity 1000000 after 40000 bytes"; 201 of 203
  JUnit tests passed; local-ci failure posted.
- Planted or real: planted (not counted as a real bug).

### 2026-12-16 · Step 1.2 · VS Code's Java extension builds the working tree at the same time
- Symptom: `./gradlew :protocol:test` failed in `:build-logic:compileKotlin` with "Source file or
  directory not found: .../build-logic/build/generated-sources/kotlin-dsl-external-plugin-spec-builders/
  .../PluginSpecBuilders.kt". A later run printed an RMI stack trace (Kotlin daemon traffic) but
  passed. Two untracked folders appeared: `.vscode/` and `build-logic/bin/`.
- How found: the first local test run after adding Java sources. `ps` showed Gradle and Kotlin
  compiler processes started by the Red Hat Java extension (`redhat.java-1.59.0`) about nine
  minutes earlier, when the Java files appeared.
- Minimal reproduction: open the repository in VS Code with the Java extension, add a Java file,
  and run `./gradlew :protocol:test` from a terminal while the extension imports the project.
- Root cause: two Gradle builds of the same project directory ran concurrently and both wrote
  `build-logic/build`; one deleted generated sources the other was compiling. Not a defect in
  Strata. The extension also writes compiled output to `<project>/bin` and settings to `.vscode/`.
- Fix commit: c79ccc2 ignores `.vscode/` and `bin/`, so `scripts/ci.sh` does not refuse a tree
  that the editor dirtied. The race itself needs no fix in the repository: `scripts/ci.sh` builds
  in its own temporary worktree, so CI cannot hit it. Local runs that fail this way can simply be
  rerun once the extension is idle.
- Correction (step 2.1): a rerun is not enough. The extension can keep its own Gradle daemon of a
  different Gradle version running in `build-logic`, and local builds then keep failing; see the
  step 2.1 entry "The editor's own Gradle daemon broke local builds". The fix is to disable the
  extension for this workspace.
- Regression test: none (environment).
- Planted or real: real (a surprise in the environment, not a Strata bug).

### 2026-12-16 · Step 1.2 · CI took about three minutes instead of about fifteen seconds
- Symptom: `scripts/ci.sh` on 85ed1d5 reported "BUILD SUCCESSFUL in 3m 18s"; step 1.1's runs
  reported 12s to 15s with the same task list.
- How found: the step 1.2 part A run time was far above step 1.1's.
- Minimal reproduction: not reproducible on demand; it depends on machine load.
- Root cause: the machine, not the repository. The two logs (end of step 1.1, 12s; 85ed1d5,
  3m 18s) run identical tasks, and 85ed1d5 changed only documentation. During the slow runs the
  load average was about 17 to 47 on 8 cores, a long-running virtual machine (Apple Virtualization
  framework, up 23 days) used about 2.4 to 2.7 cores, and swap was 13.2 to 13.6 GB used of 14.3 GB.
  In the 9435c5c run (2m 50s), all test suites together took 5.4 s by their own XML timings; the
  rest was Gradle, Kotlin and javac start-up and compilation, competing for CPU and memory.
- Fix commit: none. Processes Strata did not start were left running.
- Regression test: none. The numbers are in results/results-log.md.
- Planted or real: real (environment).

### 2026-12-16 · Step 1.3 · The first 10,000-try run hung, and generation was slow
- Symptom: the first run of the new properties did not finish. After about ten minutes the test
  JVM was idle: its report stopped at the start of the first property, and its main thread was
  waiting inside Gradle's worker shutdown. Its garbage-collector threads had used about 80 s of CPU
  against 5 s for the test thread. The run was stopped by hand. With 500 tries, the properties
  then took 36 ms per try.
- How found: running `./gradlew :protocol:test`; then `jstack` on the test JVM, and stack samples
  during a smaller run.
- Minimal reproduction: not kept. The generators built new jqwik arbitraries on every try
  (`flatMap` over a depth-34 family of recursive arbitraries, and new cut arbitraries for each
  input length).
- Root cause: in the samples, the time went to jqwik hashing its own arbitraries
  (`HashCodeSupport.hash`, `FrequencyOfArbitrary.hashCode`): jqwik looks generators up by an
  arbitrary's structural hash, so deeply nested arbitraries are re-hashed on every try. The hang
  is most likely the heap running out (the GC time points that way), but no heap dump was taken,
  so that part is unverified.
- Fix commit: fixed before the first commit of the properties, 2a70bfc (arbitraries built once and
  kept flat: a tree is a list of leaves plus a list of open and close operations; cuts are
  fractions of the length, applied after generation). About 3 ms per try afterwards. The same step
  added a 20-minute timeout to every test task, so a run that hangs this way now fails instead of
  waiting forever.
- Regression test: none directly; the properties' run times are in the results log.
- Planted or real: real (test infrastructure, not the parser).

### 2026-12-16 · Step 1.3 · Default jqwik generation hid most of the stream cases
- Symptom: in `parserAgreesWithTheReference`, 54% of generated streams were empty, and in
  `returnedValuesSurviveBufferReuse` 82% of tries returned no value, so the reuse check rarely had
  anything to check. All coverage checks still passed.
- How found: reading the statistics each property records.
- Minimal reproduction: a list arbitrary such as `value.list().ofMaxSize(5)` inside the stream
  generator, sampled 3,000 times: most lists were empty or held one value.
- Root cause: jqwik's default list sizes lean heavily towards the minimum, and its edge cases are
  mixed in at every nested level of a combined arbitrary. After the value lists stopped producing
  edge cases, the edge cases that remained all came from the noise branch, which then made up 53%
  of streams.
- Fix commit: fixed before the first commit of the properties, 2a70bfc (stream-level lists have at
  least one element and uniform sizes; jqwik edge cases are off for the stream generator, which
  weights its own edge values). Afterwards: 49% of streams end in an error before any value, 20%
  give one value and 31% several; the rarest outcome (`REPLY LINE_TOO_LONG`) occurred 145 times in
  10,000 tries.
- Regression test: the statistics and coverage checks in `RespProperties`.
- Planted or real: real (test quality).

### 2026-12-16 · Step 1.3 · Mistakes in the new test generators, caught by the first runs
- Symptom: three property failures in the first runs, none of them a parser bug.
- How found: the properties themselves, with shrunk samples.
- Minimal reproduction and root cause, one per mistake:
  1. A chain of 32 nested arrays ending in `*0` or `*-1` is 33 levels deep, and the parser rightly
     fails it with `TOO_DEEP` (ADR-008 checks depth at every `*`). The generator counted only
     non-empty arrays as levels.
  2. The generator's "near miss" first words for the cross-protocol check included `post`, which
     is a cross-protocol word: the check ignores case.
  3. An inline command whose first word starts with `*`, such as `*\r\n`, is an array, not an inline
     line (ADR-008 section 5). The generator expected an inline command.
- Fix commit: fixed before the first commit of the properties, 2a70bfc (the depth function counts
  every `*`; `post` replaced by real near misses; an inline first word never starts with `*`).
- Regression test: the properties.
- Planted or real: real (test code).

### 2026-12-16 · Step 1.3 · A disabled test class is not a test in the Open Test Reporting XML
- Symptom: a test class marked `@Disabled` appears in `open-test-report.xml` as one skipped
  container, and its tests never appear as tests. Gradle's JUnit XML counts each of its tests as
  skipped.
- How found: an experiment in a temporary worktree (nothing committed) with a disabled method, a
  disabled class, a failed assumption and a disabled jqwik property, before adding the skip check
  to `scripts/ci.sh`.
- Minimal reproduction: a class `@Disabled("x") class T { @Test void a() {} @Test void b() {} }`:
  the XML has one `e:finished` with status `SKIPPED` of type `CONTAINER`, and no `TEST` for `a` or
  `b`; Gradle's `TEST-T.xml` says `skipped="2"`.
- Root cause: JUnit reports a skipped container without starting its children. A check that
  counted only skipped tests would have missed a whole disabled class (the old count cross-check
  would have failed, but only by accident).
- Fix commit: 00c0afa (`scripts/ci.sh` fails on any skipped or aborted node, containers included,
  and on any skipped count in Gradle's JUnit XML).
- Regression test: none automated. Checked by hand on 1e75539, nothing committed: a build with
  one disabled test method, then a build with a failed assumption, a disabled class of two tests
  and a disabled jqwik property. Gradle passed both builds; `scripts/ci.sh --check-reports` failed
  both, the second with "skipped or aborted: 3 in the engine reports, 4 in Gradle XML", naming the
  container, the aborted test and the property.
- Planted or real: real (a surprise in the tooling).

### 2026-12-16 · Step 1.3 · PLANTED: P1 to P10 checked by scripts/planted.sh
- Symptom: each of the ten planted parser bugs of ADR-008 must make a named test fail; P10 makes
  the parser loop forever on a bulk payload that reaches the value-size limit.
- How found: planted on purpose. Each bug is a patch file in `scripts/planted/`, listed in
  `bugs.tsv` with the test that must fail; `scripts/planted.sh` applies each alone to a clean
  worktree of the commit and runs `:protocol:test`.
- Minimal reproduction: `git apply scripts/planted/P10-payload-copy-stalls-at-value-limit.patch`,
  then feed `RespParser.forReplies` with a value-size limit of 5 the bytes `$10\r\n0123456789\r\n`:
  the payload copy reaches the limit, copies nothing, and the loop calls it again.
- Root cause: planted. P10 moves the value-size check after the payload copy, so the copy runs
  with no bytes it may take and no error is raised. The other nine are described in ADR-008.
- Fix commit: none needed; the patches are never committed to the code. Run on 07b2b66: the
  unpatched baseline passed (jqwik 7, JUnit Jupiter 236, none failed, aborted or skipped), then:

  | Bug | Result | Caught by | How | Tests failed |
  |---|---|---|---|---|
  | P1 | caught | `RespProperties.cutStreamsGiveTheSameValues` | fail | 11 |
  | P2 | caught | `RespProperties.cutStreamsGiveTheSameValues` | fail | 8 |
  | P3 | caught | `RespProperties.cutStreamsGiveTheSameValues` | fail | 10 |
  | P4 | caught | `RespProperties.parserAgreesWithTheReference` | fail | 3 |
  | P5 | caught | `RespProperties.severalValuesInOneBufferComeOutInOrder` | fail | 19 |
  | P6 | caught | `RespProperties.returnedValuesSurviveBufferReuse` | fail | 14 |
  | P7 | caught | `RespProperties.encodeThenParseGivesTheValueBack` | fail | 8 |
  | P8 | caught | `AllocationTest.aDeclared64MiBBulkWithTenBytesHoldsAtMost16KiB` | fail | 2 |
  | P9 | caught | `RespProperties.eachByteIsExaminedOnce` | fail | 1 |
  | P10 | caught | `RespProperties.parserAgreesWithTheReference` | time limit | 7 |

  Under P10, four JUnit Jupiter tests stopped at their 30 s limit and three properties at the 10 s
  try limit; the build finished instead of hanging.
- Regression test: the tests in the table, run by `scripts/planted.sh`.
- Planted or real: planted (not counted as real bugs).

### 2026-12-17 · Step 2.1 · The editor's own Gradle daemon broke local builds
- Symptom: after step 1.3, local builds (`./gradlew build` in the working tree) failed in
  `build-logic` with "Unresolved reference 'java'", and after cleanups with a missing
  `build-logic.kotlin_module`. `scripts/ci.sh` passed on the same commits.
- How found: `lsof +D build-logic` showed lock files held open by a Gradle daemon that the
  project's own build had not started. That daemon ran Gradle 9.7.1; the project's wrapper uses
  9.9.4.
- Minimal reproduction: open the repository in VS Code with the Red Hat Java extension
  (`redhat.java`) enabled and let it import the project; then `./gradlew build` from a terminal
  while its daemon is alive. Not reduced further.
- Root cause: VS Code's Java extension imported the build with its own Gradle 9.7.1 daemon, which
  compiled `build-logic` into the same `build-logic/build` directory as the 9.9.4 build. The two
  versions overwrote each other's Kotlin DSL output. `./gradlew --stop` stops only daemons of the
  wrapper's own version, so the 9.7.1 daemon survived every cleanup. Killing it by hand was not
  enough either: the extension started a new one. CI was unaffected because `scripts/ci.sh` builds
  in a fresh temporary worktree that the editor does not watch. Why the extension imported
  `build-logic` with 9.7.1 rather than the wrapper's 9.9.4 is **not confirmed**; a 9.7.1
  distribution in the Gradle user home, which the wrapper never downloads, shows only that
  something other than the wrapper fetched it.
- Fix commit: none in the repository. The Java extension is disabled for this workspace.
- Regression test: none (environment). `scripts/ci.sh` is the build of record and was not
  affected. A troubleshooting note is in the README.
- Planted or real: real (environment, not a Strata bug). It also corrects the step 1.2 entry
  above, which said a rerun is enough.

### 2026-12-18 · Step 2.2 · A wrong expected position in a new engine test
- Symptom: `VisibilityTest.otherSessionsGetWaitsForCommit` failed on its first run: "a read's
  position is the last assigned seq when it ran ==> expected: <1> but was: <2>".
- How found: the first run of the engine's example tests.
- Minimal reproduction: committed `k` at seq 1; session A sends `SET k v2` (seq 2), then session B
  sends `GET k`; B's reply has position 2.
- Root cause: the test was wrong, not the engine. B's `GET` executes after A's `SET`, so the last
  assigned seq when it runs is 2, and ADR-003 (section 1) defines a read's position as exactly
  that.
- Fix commit: fixed before the test was first committed, 8061dae (expected position 2).
- Regression test: the same test.
- Planted or real: real (a mistake in a test).

### 2026-12-18 · Step 2.2 · PLANTED: Q1 to Q7, the ordering and visibility bugs of ADR-003
- Symptom: each of the seven bugs listed in ADR-003, section 11 (Q1 to Q7) must make its named
  engine test fail.
- How found: planted on purpose. Each is a patch to `CommandExecutor` in `scripts/planted/`, listed
  in `bugs.tsv` with the test that must fail.
- Minimal reproduction: for example Q2: `git apply scripts/planted/Q2-overlay-read-without-dependency.patch`;
  with the commit stage paused, session A sends `SET k v2` and session B sends `GET k`: B receives
  `v2` before the write is committed.
- Root cause: planted. Q1 releases a reply without checking its dependency; Q2 records no
  dependency for a read of a pending value; Q3 moves the commit point to the last assigned seq on a
  failure; Q4 releases any releasable reply instead of only the head; Q5 keeps the overlay after a
  failure; Q6 commits a key's latest pending value instead of the write's own; Q7 treats a pending
  delete as no pending entry.
- Fix commit: none needed; the patches are never committed to the code. `scripts/planted.sh
  --module engine` on f8362af: the unpatched baseline passed, then:

  | Bug | Result | Caught by | How | Tests failed |
  |---|---|---|---|---|
  | Q1 | caught | `ReplyGateTest.setReplyWaitsForCommit` | fail | 20 |
  | Q2 | caught | `VisibilityTest.otherSessionsGetWaitsForCommit` | fail | 6 |
  | Q3 | caught | `FailureTest.writesAtAndAfterFailedSeqGetErrors` | fail | 11 |
  | Q4 | caught | `ReplyGateTest.pingWaitsBehindPendingSet` | fail | 4 |
  | Q5 | caught | `FailureTest.readOnlyReadsSeeCommittedState` | fail | 11 |
  | Q6 | caught | `CommitOrderTest.twoPendingWritesToOneKeyCommitInSeqOrder` | fail | 3 |
  | Q7 | caught | `VisibilityTest.readOfPendingDeleteWaitsForCommit` | fail | 3 |

  `OrderingProperties.modelAgrees` also failed under every one of the seven.
- Regression test: the tests in the table, run by `scripts/planted.sh`.
- Planted or real: planted (not counted as real bugs).

### 2026-12-18 · Step 2.2 · A partial planted-bug run deleted another run's results
- Symptom: after `scripts/planted.sh --module engine` finished on f8362af, a following
  `scripts/planted.sh --module protocol` on the same commit removed the engine run's logs and
  reports from `build/planted/<commit>/`.
- How found: reading the engine run's baseline report after the protocol run had started.
- Minimal reproduction: on one commit, run `scripts/planted.sh --module engine`, then
  `scripts/planted.sh --module protocol`; the first run's `Q1.log` is gone.
- Root cause: the output folder was named by commit only and emptied at the start of each run.
  That was harmless while every run checked every bug; the new partial runs made it lose results.
- Fix commit: the commit that adds this entry (each selection writes to its own folder:
  `build/planted/<commit>/all`, `module-NAME` or `bugs-ID-...`).
- Regression test: none automated; checked by running two selections on one commit and finding
  both folders.
- Planted or real: real (test tooling).

### 2026-12-18 · Step 2.2 · The module-graph check rejected the engine's test fixtures
- Symptom: `scripts/ci.sh --publish` on 8e70a92 failed in `:engine:verifyModuleGraph`:
  ":engine -> :engine (in 'testFixturesApi') is not in the allowed-edge table" and the same for
  `testImplementation`. All 43 engine tests had passed.
- How found: the step's CI run. Locally only `:engine:test` had been run, which does not run
  `check`, so the failure was first seen in CI.
- Minimal reproduction: apply the `java-test-fixtures` plugin to any module and run
  `./gradlew :<module>:verifyModuleGraph`.
- Root cause: the plugin makes the module's test fixtures depend on its own main code, and its
  tests on its own test fixtures, as project dependencies on itself. The check treated every
  project dependency as an edge between modules, including one from a module to itself.
- Fix commit: the commit that adds this entry (a dependency of a module on itself is not an edge
  between modules and is skipped; the allowed-edge table is unchanged).
- Regression test: `scripts/ci.sh` (`check` runs `verifyModuleGraph` on every module).
- Planted or real: real (build check, and a step skipped locally).

### 2026-12-18 · Step 2.3 · A failure report could acknowledge writes no stage reported committed
- Symptom: `CommandExecutor` accepted "failed from F" when the highest reported progress was below
  F - 1, and moved every write up to F - 1 into committed state. With 5 writes,
  `committedThrough(1)` then `failedFrom(4)`, writes 2 and 3 got `+OK` although no stage ever
  reported them committed: a false success.
- How found: review of step 2.2 (not by a test).
- Minimal reproduction: `FailureTest.failureBeyondTheReportedProgressStopsTheServer` with a
  `ManualCommitStage`: 5 `SET`s, `committedThrough(1)`, `failedFrom(4)`. Before the fix the
  executor did not stop (the test timed out waiting for the fatal error) and released the writes
  through seq 3 as successes.
- Root cause: ADR-003, section 6 said the executor "first applies 'committed through F - 1' if it
  has not yet". That was meant for a progress report the executor had not yet read, but the code
  applied F - 1 whatever had been reported, so it trusted the failure report as a commit report.
  Because the failure is read before the progress value, every progress report made before the
  failure is visible to the executor at that point, so the reported progress must already be
  exactly F - 1.
- Fix commit: the commit that adds this entry (anything but progress = F - 1 is a contract
  violation and stops the server). Step 2.2's test
  `aFailureImpliesTheProgressBeforeItEvenIfThatReportWasNotSeen` expected the old behaviour and is
  replaced by `failureWithNoProgressReportedBeforeItStopsTheServerUnlessItIsTheFirstSeq`.
- Regression test: the two tests above; planted bug Q11 restores the old behaviour.
- Planted or real: real (found in review).


### 2026-12-18 · Step 2.3 · A call or submit racing with the executor's stop could be lost silently
- Symptom: `CommandExecutor.enqueue` checked "still accepting", then added the item to the inbox.
  If `close()` ran in between, the item landed behind the stop marker and was never run; if the
  executor died in between, it landed after the final drain. A `call()` future then never
  completed (its caller waited forever), and a `submit` that had returned normally was never
  executed and never reported.
- How found: review of step 2.2 (not by a test).
- Minimal reproduction: `ExecutorStopTest`: six threads call `call()` and `submit` in a loop while
  the executor is closed (or dies from a broken commit-stage contract). Before the fix, both tests
  failed in each of three runs, mostly in the first round: "a call() future never completed", and
  in the dying case 3,565 accepted submits against 386 executed and none counted.
- Root cause: check-then-act on a volatile flag with no exclusion against the stop. A second hole
  in the same path turned up while fixing the first: when the executor died, the item it had just
  taken from the inbox (taken, then the control inbox was read and threw) was in neither the inbox
  nor done, so `die` never settled it. With admission fixed, the dying test still failed in each of
  three runs ("a call() future never completed") until the item in hand was settled too.
- Fix commit: the commit that adds this entry. Admission and stopping now exclude each other (a
  read-write lock: submitters share it, stopping takes it alone), so after `close()` or a death no
  item can enter the inbox. The remaining items are always settled: on death, calls fail with
  `IllegalStateException` and the lost submits are counted (`abandonedSubmissions()`, also added
  to the fatal cause as a suppressed exception). A submit that is turned away throws
  `IllegalStateException`, as before.
- Regression test: `ExecutorStopTest` (both tests, 400 rounds each).
- Planted or real: real (found in review).

### 2026-12-18 · Step 2.3 · Design error: the planned shutdown order stopped the executor before the commit stage
- Symptom: the shutdown order planned for the server (before any server code existed) was: the
  executor runs everything admitted and stops, then the commit stage is closed. Commit reports
  made while the stage closes then reach no one: held replies are never released and the
  pending-write credit of those writes never returns. Over sockets, with a 1 ms commit delay, 4,000
  of 4,000 replies were lost. `CommandExecutor.close()` (step 2.2) had the same shape: it stopped
  the executor and left closing the stage to the caller, after it.
- How found: review of the step 2.3 plan; a design error caught before the server was built.
- Minimal reproduction: `ShutdownOrderTest.closeReleasesEveryHeldReplyWhenCommitsAreDelayed`
  (running stage with a 1 ms delay, 4,000 `SET`s, `close()`): before the fix, 3,890 of 4,000
  replies were released when `close()` returned. `closeWithAPausedStageFailsTheHeldWritesAndReleasesTheirErrors`:
  the error for the write the paused stage fails at close was never released.
- Root cause: ADR-002, section 6 lists "the executor executes everything admitted" and "the commit
  stage commits or fails everything submitted" as separate steps, and the plan read them as "stop
  the executor, then close the stage". But the second step produces reports that only the
  executor can apply.
- Fix commit: the commit that adds this entry. `CommandExecutor.close()` now does the whole
  sequence: stop admission; execute everything admitted; close the commit stage while the
  executor keeps applying its reports; then check that the pending log and every reply gate are
  empty, and only then stop. A caller cannot order these steps wrongly, because it does not do them.
- Regression test: `ShutdownOrderTest`; planted bug Q13 restores the old order.
- Planted or real: real (found in review; design error, caught before the server was built).

### 2026-12-18 · Step 2.3 · ImmediateCommitStage could stop without reporting the last record
- Symptom (by reading, not reproduced): the stage thread read the highest submitted seq, then the
  `closing` flag. If a `submit` and then `close()` both happened between those two reads, the
  thread saw the old seq and `closing = true`, and stopped without reporting the last record. That
  breaks contract 5 (everything submitted is reported) exactly when shutdown relies on it: the
  executor now applies the stage's final reports during `close()`, and a held reply would stay
  held, so the executor's final check would stop the server.
- How found: review of the shutdown order (previous entry), while checking which reports a closing
  stage still makes.
- Minimal reproduction: none observed. `ImmediateCommitStageTest.closeReportsARecordSubmittedJustBeforeIt`
  (20,000 short-lived stages, submit then close) passed in 5 of 5 runs before the fix; the window
  is two adjacent volatile reads. The test stays as a regression check, not as proof.
- Root cause: the flag that says "no more submits" was read after the value it guards.
- Fix commit: the commit that adds this entry. The thread reads `closing` first, then the seq:
  `close()` is called after the last `submit`, so once `closing` is seen, every submit is visible.
- Regression test: the test above.
- Planted or real: real (found in review; not reproduced).

### 2026-12-18 · Step 2.3 · A connection's writer could sleep with released replies waiting
- Symptom: in `ParallelClientsTest` (8 clients, random commits, one failure), a client timed out
  waiting for a reply: 1 failing run in 15 (seed 4716375608492176387; the seed does not make the
  race repeat). At the time, every command of connection 7 had been released by the gate
  (count 0), but 1,102 counted output bytes were never written: its writer was parked with
  replies in its outbound queue.
- How found: the parallel-client test with the history checker, on its first runs (before the
  server was committed with it).
- Minimal reproduction: the executor releases a reply and calls `LockSupport.unpark(writer)` while
  the writer is between "outbound queue empty" and its own `park()`, doing a blocking socket write
  or taking a credit lock. A virtual thread's blocking socket write parks internally, and a
  contended `ReentrantLock` parks too; either can consume the single unpark permit. The writer then
  reaches `park()` with no permit and sleeps, though the queue is not empty. Nothing wakes it until
  another reply is released, which never comes when the client is waiting for this one.
- Root cause: the writer used the thread's park permit as its only wake-up signal, and the permit
  is shared with every other park on that thread.
- Fix commit: the commit that adds this entry. Waking the writer sets a flag before unparking; the
  writer clears the flag before it looks at the queue and parks only while the flag is still clear,
  so a consumed permit can no longer hide a wake-up.
- Regression test: `ParallelClientsTest` (seed printed on failure) and
  `WriterWakeupTest.manyRoundTripsWithRepliesReleasedFromTheCommitThread`.
- Planted or real: real (found by the randomized test).

### 2026-12-18 · Step 2.3 · PLANTED: Q11 to Q14
Planted, not real; patches in `scripts/planted/`, listed in `bugs.tsv`.

| Bug | What the patch does | Must fail | Result |
|---|---|---|---|
| Q11 | Accepts "failed from F" below reported progress + 1 and treats the writes in between as committed | `FailureTest.failureBeyondTheReportedProgressStopsTheServer` | caught (2 tests failed) |
| Q12 | A ticket's `released()` returns nothing for a closed connection | `ConnectionEndTest.clientClosingWithRepliesPendingReturnsEveryCredit` | caught (1 test failed) |
| Q13 | Shutdown in the old order: the executor stops before the commit stage closes | `ShutdownOrderTest.closeReleasesEveryHeldReplyWhenCommitsAreDelayed` | caught (4 tests failed) |
| Q14 | The next pending-write waiter is not checked when the head leaves | `CreditsTest.whenTheHeadWaiterLeavesTheNextAreAdmittedAtOnce` | caught (1 test failed) |

Q3 to Q6 and Q13 were remade for the executor with tickets (their old hunks no longer applied).
Only `ConnectionEndTest`'s credit check catches Q12; the credit check run after every other server
test does not, because in those tests no connection closes while its replies are still pending.

### 2026-12-18 · Step 2.4 · A half-closed connection lost every reply
- Symptom: a client that sends `SET` then `GET` and then closes only its sending side
  (`shutdownOutput`, as `printf ... | nc -N` or a script that writes and then waits for the answer
  does) received complete replies 0 times in 200; a real Redis gave 200 of 200. The server saw end
  of input and closed the socket at once; the commands still executed, but their replies were
  discarded.
- How found: review of step 2.3. The code and the decision log said this was "as Redis does";
  that claim had never been checked.
- Minimal reproduction: `ConnectionEndTest.halfCloseStillGetsEveryReplyThenTheConnectionCloses`
  (200 rounds of `SET k v`, `GET k`, `shutdownOutput()`, then read both replies and end of input).
  Before the fix the first round already failed with "the server closed the connection".
  `halfCloseWaitsForHeldRepliesAndDropsAPartialCommand` does the same with the `SET` held by a
  paused commit stage and part of a second command sent before the half-close.
- Root cause: end of input was treated as "the client is gone", not as "no more commands".
- Fix commit: the commit that adds this entry. End of input stops admission only. Every admitted
  command still executes and its reply is written; the writer closes the connection once the last
  of them is written. A partial command at end of input is dropped without credit (it was never
  admitted). A write error still closes at once, as before. While the client is half-closed, the
  reader stays and applies the stall rule, so a client that half-closes and never reads cannot
  hold the connection forever once its counted output reaches the limit.
- Regression test: the two tests above and `halfCloseThenAResetEndsCleanlyWithEveryCreditBack`;
  planted bug Q15 restores the old behaviour.
- Planted or real: real (found in review).

### 2026-12-18 · Step 2.4 · The stall rule closed a reading client whose replies waited for a commit
- Symptom: with the output limit at 1,000 bytes and the stall time at 1 s, a client sent `SET k v`
  and 20 `GET k` while the commit stage was paused, waited 1.5 s, sent 20 more `GET k` and read.
  The server closed the connection ("stall rule") and the client saw a reset, although it was
  reading and nothing was waiting for it.
- How found: review of step 2.3.
- Minimal reproduction: `BackpressureTest.repliesHeldByASlowCommitDoNotTriggerTheStallRule`.
- Root cause: a reply counts as output from the moment it executes, so replies held by the reply
  gate push the counted output over the limit and stop the reader. The stall timer then ran from
  the moment reading stopped, whatever held the replies: a slow commit was blamed on the client.
- Fix commit: the commit that adds this entry. The timer runs only while the writer is blocked in a
  socket write, that is, while there are released reply bytes the socket does not accept. It starts
  at the latest of: reading stopped by the output limit, the write began, the socket last accepted
  bytes. When the counted output crosses the limit, a waiting reader is woken so the rule is
  re-evaluated.
- Regression test: the test above; planted bug Q16 restores the old timer.
- Planted or real: real (found in review).

### 2026-12-18 · Step 2.4 · The stall timer sees progress per 64 KiB piece, not per byte
- Symptom: a new test, `BackpressureTest.stallTimerResetsOnProgress`, was first written with a
  client that read 16 KiB every 300 ms with a stall time of 800 ms and small socket buffers. In one
  run of the whole class the connection was closed by the stall rule after 333,227 of 413,200 reply
  bytes; run alone, the same test passed 6 times in 6.
- How found: writing the step 2.4 tests that ADR-002's test plan listed but step 2.3 had not built.
- Minimal reproduction: by reading. The writer calls `outputProgress()` after each
  `SocketChannel.write` of a piece of up to 64 KiB, and a write on a blocking channel returns only
  when the whole piece is written. So a client that drains less than 64 KiB within one stall time
  is closed, though the socket accepts some of its reply bytes. Whether a test hits it depends on
  the kernel's real buffer sizes, which is why it failed only once.
- Root cause: ADR-002 said "any reply bytes accepted by the socket reset the timer"; the code resets
  it per completed piece. The documentation, not the client, was wrong about the granularity.
- Fix commit: the commit that adds this entry. The rule is now stated as implemented: each piece of
  up to 64 KiB that the socket accepts resets the timer, so a client must take at least 64 KiB of
  its replies per stall time (60 s by default) once its writer is blocked. The test now reads
  64 KiB at a time with pauses shorter than the stall time. Seeing every byte would need
  non-blocking writes; not worth it for a client this slow.
- Regression test: `BackpressureTest.stallTimerResetsOnProgress`.
- Planted or real: real (a documentation error; found while writing a test).

### 2026-12-18 · Step 2.4 · PLANTED: Q8, Q9, Q10, Q15 and Q16
Planted, not real; patches in `scripts/planted/`, listed in `bugs.tsv`. Full `scripts/planted.sh`
run on 224e558: all 26 planted bugs caught.

| Bug | What the patch does | Must fail | Result |
|---|---|---|---|
| Q8 | The outbound queue gets a capacity of 16 and a blocking `put`, so the executor waits for a slow connection | `BackpressureTest.clientThatNeverReadsDoesNotStopOthers` | caught (7 tests failed; the other client's read timed out) |
| Q9 | The per-connection limit on unanswered commands is not enforced | `BackpressureTest.readerStopsAtUnansweredLimit` | caught (3 tests failed) |
| Q10 | The protocol-error reply is written to the socket at once, ahead of held replies | `ConnectionEndTest.protocolErrorReplyComesAfterPendingSet` | caught (3 tests failed; "the error waits behind the held +OK") |
| Q15 | End of input closes the connection at once and drops the replies | `ConnectionEndTest.halfCloseStillGetsEveryReplyThenTheConnectionCloses` | caught (4 tests failed) |
| Q16 | The stall timer runs while replies are only held for a commit | `BackpressureTest.repliesHeldByASlowCommitDoNotTriggerTheStallRule` | caught (2 tests failed) |

The first versions of Q8 and Q10 were caught, but by the wrong assertion: Q8 failed a
precondition of its test, and Q10's patch also skipped the executor, so its test failed waiting for
the error command to execute. The test (Q8) and the patch (Q10) were changed so that each is
caught by the assertion it is planted for.
`ConnectionEndTest.clientClosingWithRepliesPendingReturnsEveryCredit` (Q12's test) now closes the
client with a reset: after a plain close the server sees only end of input and, under the
half-close rule, keeps the connection open for the replies. A plain-close variant was added.

### 2026-12-18 · Step 2.4 · The executor could sleep with a commit report unapplied
- Symptom: the full `./gradlew build` at 0180fe5 failed `BackpressureTest.readerStopsAtUnansweredLimit`
  with a read timeout: after `resume()`, 23 of 25 replies arrived. A loop of the same scenario
  failed once in 3,000 rounds (round 564, while the protocol tests loaded the machine). State at
  that moment: the stage had reported "committed through 25", the executor's commit point was 23,
  seqs 24 and 25 pending, 2 replies held. The diagnostic's own call into the executor woke it, and
  the report was applied at once.
- How found: the full build at the end of step 2.4 (the test had passed in every earlier run).
- Minimal reproduction: `ExecutorWakeupTest.aReportMadeWhileACallbackWaitsForALockIsApplied`, which
  fails every time before the fix: a ticket's `released()` waits for a lock the test holds; the
  stage reports "committed through 2" while the executor waits there; the test then frees the lock.
  The second reply is never released.
- Root cause: the same mistake as the writer's lost wake-up (step 2.3), in the executor. The
  executor's only wake-up signal was the thread's park permit. While it applies a report it runs
  ticket callbacks, which take the connection's credit lock; waiting for a contended lock parks the
  thread and consumes the permit that the next report's `unpark` left. The executor had already
  read the progress value, so it went back to `park()` with the newer report unapplied, until some
  other command or call arrived. Under real load other commands usually arrive; a client waiting
  for its last replies does not send any.
- Fix commit: the commit that adds this entry. Every wake-up (a submit, a report, a call, close)
  sets a flag before unparking; the executor clears the flag before it looks at its inboxes and
  parks only while the flag is still clear. The writer fix should have prompted a search for the
  same pattern in every thread that parks; the server's other parking threads were checked now
  (below).
- Regression test: the test above; planted bug Q17 restores the permit-only wake-up.
- Planted or real: real (found by the full build).

### 2026-12-18 · Step 2.4 · A stall-rule test assumed kernel buffers smaller than its requests
- Symptom: `BackpressureTest.millionLargeRepliesAreClosedByTheStallRuleWhileOthersAreServed` failed
  the baseline of the full `scripts/planted.sh` run on d1e9101 ("expected IOException, nothing was
  thrown"), and 3 of 12 later `:server:test` runs in fresh worktrees (1 of 6 before that).
  It passed 10 of 10 runs alone and 12 of 12 full server suites with the Gradle daemon.
- How found: the final planted-bug run of step 2.4.
- Minimal reproduction: the old test, run in a fresh worktree with `--no-daemon`. With the
  diagnostic added in 2729f5f, every failure shows the same state: all 1,000,000 `GET big` commands
  (22,000,000 bytes) were written by the client in 1.3 to 1.8 s, while the server had executed only
  37 or 38 of them and its reader was stopped by the output limit (counted output 17 to 29 MiB).
  The kernel accepted every request byte without the server reading them, so the client's sending
  ended before the 2 s stall time, and the stall rule's close came after the test had stopped
  looking.
- Root cause: the test, not the server. It detected the stall-rule close only through a failed
  send, which assumes the kernel's buffers are smaller than the requests. On this Mac they
  sometimes are not.
- Fix commit: 01889fb. The client reads nothing until the server has logged the stall reason for
  its connection, within the stall time plus a margin; the test waits on that log line, with no
  sleeps, while another client keeps getting `PONG`. Reading earlier would be progress and would
  correctly reset the stall timer. Then it reads to the end: the connection must end (end of
  stream or reset) with fewer replies than commands sent. A send that fails is accepted too. Two
  more tests force each path: a 16 KiB client send buffer with 1,000,000 commands (sending must
  fail) and 1,000 commands (sending must complete). In 30 fresh-worktree runs (`--no-daemon`) on
  23854ed all passed; the natural test's sending completed in 2 and failed in 28.
- The other tests were checked for the same assumption:
  - `stallTimerResetsOnProgress` needs the server's writer to block, so its replies must be larger
    than the client's buffers. Asking for a 4 KiB receive buffer got 326,640 bytes once, and the
    test's first fix (fewer replies) failed on it. The test now checks that its replies are at
    least three times the client's receive buffer plus a send buffer asked for at 4 KiB (as the server's is), both as the sockets report them.
  - `JedisTest.aPipelineStillSendingWhenItsRepliesExceedTheOutputLimitIsClosedByTheStallRule`
    relied on Jedis still sending (it reads only at `sync()`): its about 4 MB of requests now go
    through a 16 KiB send buffer (23854ed).
  - `clientThatNeverReadsDoesNotStopOthers` depends on the server's counted output, not on the
    client's sending blocking; `millionSmallRepliesAllArrive` needs the buffers to be large enough
    (server send and client receive buffers of 4 MiB), the opposite assumption, and checks nothing that depends on
    the kernel's choice. The other tests use the paused stage, not buffer sizes.
- Planted or real: real (a test bug).

### 2026-12-18 · Step 2.4 · PLANTED: Q17, and Q13's patch stopped applying
Planted, not real; patch in `scripts/planted/`, listed in `bugs.tsv`.

| Bug | What the patch does | Must fail | Result |
|---|---|---|---|
| Q17 | The executor parks once on the thread's permit, with no wake-up flag | `ExecutorWakeupTest.aReportMadeWhileACallbackWaitsForALockIsApplied` | caught ("expected 2 replies within PT5S, got 1") |

The full `scripts/planted.sh` run on 93dce54 reported Q13 as an error: its patch no longer applied,
because the executor fix (e1e5ce0) changed a line of the patch's context. The bug it plants is
unchanged (the executor stops at the drain, before the commit stage closes); the patch was rebuilt
against the new code in 0932816. Q17 had been run alone after that fix, which did not show the
problem: only a full run checks every patch. Full run on 0932816: all 27 planted bugs caught.

### 2026-12-18 · Step 3.1 · A pushed commit does not build: a staged rename went into the commit before it
- Symptom: commit 3f76769 ("ConnectionCredits: one look at the credit under the lock") fails to
  compile on its own: `error: warnings found and -Werror specified`. The next commit, d63c14d,
  builds and passes the whole suite.
- How found: building each commit of the seam refactor alone in a temporary worktree, after both
  were pushed.
- Minimal reproduction: `git worktree add /tmp/w 3f76769 && cd /tmp/w && ./gradlew :server:compileTestJava`.
- Root cause: `git mv Connection.java ThreadConnection.java` staged the rename at once;
  `git add ConnectionCredits.java && git commit` then committed everything staged, so 3f76769 has a
  package-private class `Connection` in a file named `ThreadConnection.java`, which `-Xlint:all`
  reports as an auxiliary class used from other files.
- Fix commit: none; d63c14d is the first commit of the refactor that builds, and the history was
  not rewritten because both commits were already pushed. Since then each commit of a series is
  built alone before it is pushed.
- Regression test: none (a process error); `scripts/ci.sh` tests only HEAD.
- Planted or real: real (a process error).

### 2026-12-18 · Step 3.1 · A new test passed for the wrong reason: a method reference matched the clock
- Symptom: `ParkAgainstReleaseTest.theLoopIsSignalledOncePerRecordedWait` failed: the loop's listener
  had been called once although no wait was recorded. The parameterized tests of the same class had
  passed, including their check that the loop was signalled.
- How found: the first run of the new class, before it was committed.
- Minimal reproduction: `new ConnectionCredits(1, 1000, 1000, Duration.ofSeconds(60), signals::incrementAndGet)`
  with an `AtomicInteger signals`: the counter goes up on every look, with no change of credit.
- Root cause: `ConnectionCredits` had a package-private constructor taking a `LongSupplier` clock
  and a new public one taking a `Runnable` listener, in the same position. `AtomicInteger::incrementAndGet`
  returns a number, so it matched the clock, and Java chose that constructor: the counter counted
  clock reads. The "was signalled" checks were satisfied by the clock. Production code was not
  affected (`this::wake` returns nothing, so it matches only the listener).
- Fix commit: the commit that adds `ParkAgainstReleaseTest` (the listener is given through a
  factory method, `ConnectionCredits.withListener`, so no number-returning reference can be taken
  for it). Afterwards planted bug Q23 was checked to fail the test by its intended assertion.
- Regression test: `ParkAgainstReleaseTest`, and Q23.
- Planted or real: real (a test bug, found before commit).

### 2026-12-18 · Step 3.1 · The interleaving test missed a lost wake-up placed between two of its points
- Symptom: with the loop's clear of `wakeupPending` moved after the drain (a bug that loses
  wake-ups), `LoopWakeupsTest` still passed.
- How found: checking that the new test fails on the bug it exists for, before committing it.
- Minimal reproduction: in `LoopWakeups.await`, move `wakeupPending.set(false)` from after the select
  to after the drain loop, before the "drained" test point.
- Root cause: two gaps in the test. First, its model counted "the loop sleeps and only loop steps
  are left" as an impossible order instead of a loop that sleeps forever, so the lost wake-up was
  skipped; with that fixed, a clear moved to the very end of `await` was caught. Second, a clear
  placed between the drain's last poll and the "drained" point fell where the test can run no
  producer step, so that placement was still missed.
- Fix commit: the commit that adds `LoopWakeupsTest`. A merge counts as impossible only while a
  producer step is still to come; and the "drained" point is now inside the poll that finds the
  queue empty (`pollReady`), so no code can come between the drain's last look and the point.
  Checked: the clear moved right after the drain loop now fails with "lost wake-up: the loop sleeps
  with work waiting after SELECT WORK0 ENQUEUE0 WAKE0 CLEAR DRAIN TASK1 WAKE1 SERVE SELECT".
- Regression test: `LoopWakeupsTest`; planted bug for it in step 3.2.
- Planted or real: real (a test bug, found before commit).

### 2026-12-18 · Step 3.1 · PLANTED: Q23
Planted, not real; patch in `scripts/planted/`, listed in `bugs.tsv`.

| Bug | What the patch does | Must fail | Result |
|---|---|---|---|
| Q23 | The event loop's wait on its connection's credit is recorded after the lock is released | `ParkAgainstReleaseTest.connectionCreditReturnedDuringAFailedAttemptWakesTheLoop` | caught (1 test failed: "COMMAND_RELEASED AFTER_THE_LOCK_BEFORE_RETURNING: tryAcquire gave 9223372036854775807, and the loop was never signalled: it would wait forever") |

`scripts/planted.sh Q23` on 735755e: caught.

The seam refactor moved code that four patches change, so they no longer applied (every other patch
was checked with `git apply --check`): Q9 and Q16 (into `ConnectionCredits.lookLocked`), Q10 and
Q15 (into `ThreadConnection`). Each was rebuilt in step 3.1 with the same change, so the bug it
plants means the same thing; the run that checks them is in the step report and the results log.
They still apply to the threads server only; their event-loop versions come in step 3.2.

### 2026-12-18 · Step 3.1 · A new test raced with the server's fatal callback
- Symptom: `scripts/ci.sh --publish` on c63c980 failed
  `LayerBugTest.aBugInTheConnectionLayerStopsTheServerAndShutdownReturns` against the event loop:
  "the server stopped, and said why: [] ==> expected: <1> but was: <0>". It had passed in every
  earlier run.
- How found: the final CI run of step 3.1 (posted as local-ci=failure).
- Minimal reproduction: 15 local runs of `LayerBugTest` and `EventLoopDeathTest` on both test
  tasks: 3 of 15 had a failure.
- Root cause: the tests, not the server. `StrataServer.fatal` completes `terminated()` once the
  server has stopped and calls the `onFatal` callback afterwards (in production the callback is
  `System.exit(1)`, which must come last). The tests read the list the callback fills as soon as
  `terminated()` completed, so they sometimes found it still empty. `EventLoopDeathTest` made the
  same assumption.
- Fix commit: the commit that adds this entry. Both tests wait, without sleeping and within the
  test limit, until the callback has reported the error, then check what it reported.
- Regression test: the two tests; repeated runs in the step report.
- Planted or real: real (a test bug).

### 2026-12-18 · Step 3.1 · CI stopped listing the tries of a jqwik property that has a tag
- Symptom: `scripts/ci.sh --publish` on a15cff3 passed and reported 9 jqwik properties run, but
  listed tries for 8: `CodecTest.anyRequestDecodesWithoutThrowingAndErrorsArePrintable` was missing.
  On d63c14d it was listed.
- How found: reading the CI output of step 3.1 against the earlier run.
- Minimal reproduction: `scripts/test-reports.sh tries` on that run's reports printed 8 lines.
- Root cause: `CodecTest` got jqwik's `@Tag("layer-independent")` in step 3.1, so that it runs
  once. jqwik then reports the property under the key `[layer-independent] CodecTest:anyRequest...`,
  and `test-reports.sh` skips report keys that begin with `[`. Nothing failed; the listing that
  CI must print for every property silently lost one.
- Fix commit: the commit that adds this entry. A tag prefix in front of a `Class:method` key is
  dropped before the key is used; the same reports now list all 9 properties.
- Regression test: none automatic; the CI output of the next run lists 9 properties for 9 run.
- Planted or real: real (a script bug made visible by the new tag).

### 2026-12-18 · Step 3.2 · One client's pipeline held the event loop for milliseconds: bytes were the wrong unit for a turn
- Symptom: review of step 3.1 measured turns of 4 to 7 ms from one client pipelining `PING`s, and
  about 10 ms p99 for another client's evenly paced `PING`s.
- How found: review of step 3.1; reproduced with `scripts/bench-fairness.sh` (server and clients in
  separate JVMs): with no budget, one flooding client gave the paced client p50 7.7 ms and p99
  10.8 ms; eight flooding clients gave p50 47 ms and p99 71 ms.
- Minimal reproduction: `LoopTurnBudgetTest.oneTurnAdmitsAtMostTheBudgetHoweverManyCommandsWereRead`
  on the code of step 3.1: with the loop held while the client's bytes arrive, one turn admitted
  2,731 commands. No timing is involved: the test counts admissions.
- Root cause: the turn's read budget was 16 KiB, but what a turn costs is per command (decode, a
  ticket, credits, a submit for each), and 16 KiB holds about 2,700 inline `PING`s. ADR-001 also
  claimed the turn was bounded by the 1,024 unanswered-command limit; it is not, because the
  executor releases replies, and so returns command credit, while the loop is still admitting. The
  same holds on the writing side: 64 KiB holds about 9,000 `+PONG` replies, and a client that stops
  reading and then drains got up to 9,362 replies in one turn, taking 1.15 ms at the median and
  7.9 ms at p99 (`scripts/bench/turn-timing.patch`).
- What was tried: command budgets of 64, 256, 1,024 and none, with 1 and with 8 flooding clients,
  3 rounds of 10 s, the paced client sending one `PING` every 2 ms. The first trial measured
  latency from the time each `PING` was due; once the client fell behind, that grew with the length
  of the run (p50 of 1 s in a 3 s run), so it measured the run, not the server; latency is now
  measured from sending, and the count of `PING`s sent shows whether the pace was kept. Then reply
  budgets of 64, 256, 1,024 and none, with readers that pause 300 ms after every 1 MiB.
- The numbers (medians of 3 rounds; every run is in the results log):

  | Commands per turn | 1 flood: p50 / p99 | 8 floods: p50 / p99 | Flood replies/s (1 / 8) |
  |---|---|---|---|
  | 64 | 0.12 / 0.40 ms | 0.65 / 2.16 ms | 1.23 M / 1.29 M |
  | 256 | 0.40 / 1.55 ms | 3.01 / 5.62 ms | 1.21 M / 1.28 M |
  | 1,024 | 2.05 / 3.20 ms | 12.69 / 21.50 ms | 1.30 M / 1.36 M |
  | none | 7.71 / 10.79 ms | 47.45 / 70.63 ms | 1.21 M / 1.34 M |

  Reply budgets, with pausing readers: none gave p99 9.0 ms with one flood (256: 0.75 ms); 64 was
  too few with eight floods (p50 1.05 ms against 0.63 ms at 256), because writing then only just
  keeps pace with admission.
  The gain was clear with one flood and with eight, unlike the review, which saw it clearly only
  with one. Throughput was mixed: over all unpaused runs, the budget's mean flood throughput was
  1.5% higher with one flood and 4.7% lower with eight, where the unbudgeted runs also varied less.
  Single `PING`s of 70 to 250 ms appeared in some runs of every configuration, with and without
  budgets; not explained yet (the machine's load at the time is a possible cause: see the entry of
  2026-12-19 below).
- Decision: a turn admits at most 64 commands and takes at most 256 replies (ADR-001, section 2,
  which stays Proposed). When the command budget is used up with input left, the rest is kept
  (copied once, then parsed in place), `OP_READ` stays off, and the connection is served again in
  the next turn after every other ready connection, from a list only the loop touches. When the
  reply budget is used up, `OP_WRITE` stays on.
- Fix commit: d8b30d2 (command budget), 5c1f0dc (reply budget), the ADR-001 commits before each.
- Regression test: `LoopTurnBudgetTest` (commands, a resumed parked command, bytes, replies, and the
  kept input copied once), `FairnessTest` (both servers); planted bugs Q22a, Q22b and Q22c.
- Planted or real: real (a design error in ADR-001, found in review).

### 2026-12-18 · Step 3.2 · The first spin test counted the selects of a write still filling the buffers
- Symptom: the first version of `EventLoopSpinTest.writeBlockedAndAfterItFinished` failed: "the
  loop made 9 selects in 300 ms with nothing to do".
- How found: the test's first run, before it was committed.
- Minimal reproduction: count the selects in 25 ms slices from the moment the `GET` of a 4 MiB value
  is sent to a client that reads nothing: 9 to 11 in the first slice, 0 in every later one (3 runs).
- Root cause: the test, not the loop. The window started as soon as the `GET` was sent, while the
  loop was still writing into the kernel's buffers on both sides, which takes a few turns; after
  that the socket accepts nothing and the loop sleeps.
- Fix commit: 9f9eddc (the commit that adds the test). The test now waits until the loop has made no
  select for 50 ms before it watches; a loop that spins never settles, so the wait fails it.
  Raising the allowance instead was rejected: it would have weakened every state's check.
- Regression test: `EventLoopSpinTest`; planted bugs Q19 and Q20.
- Planted or real: real (a test bug, found before commit).

### 2026-12-18 · Step 3.2 · PLANTED: Q18 to Q22 for the event loop, and Q8L to Q16L
Planted, not real; patches in `scripts/planted/`, listed in `bugs.tsv`. Q8L, Q9L, Q12L and Q16L
use the same patches as Q8, Q9, Q12 and Q16 (they change code both layers share) and run against
the event loop; Q10L and Q15L are new patches of `LoopConnection` that plant the same bugs as Q10
and Q15. `scripts/planted.sh` on ea8f3a3 with these 13 bugs: all caught (a partial run; the full
run is in the step report and the results log).

| Bug | What the patch does | Must fail | Result |
|---|---|---|---|
| Q18 | The loop clears its wake-up flag after the drain | `LoopWakeupsTest.aSignalAndATaskAreNeverLost` | caught ("lost wake-up: the loop sleeps with work waiting after ...") |
| Q19 | `OP_WRITE` is never switched off once on | `EventLoopSpinTest.writeBlockedAndAfterItFinished` | caught (477,636 selects in 300 ms after the write finished) |
| Q20 | `OP_READ` stays on while parked and after end of input | `EventLoopSpinTest.parkedWithMoreInputWaiting` | caught (477,481 selects; the half-closed test also fails, 434,270) |
| Q21 | A grant to an event-loop waiter does not run its callback | `ParkAgainstReleaseTest.globalCreditReturnedDuringAFailedRequestGivesTheWaiterItsTurn` | caught ("the waiter's callback must run once when its turn comes", expected 1, was 0) |
| Q22a | No byte budget: a turn reads until the socket is empty | `LoopTurnBudgetTest.oneTurnReadsAtMostTheByteBudgetOfALargeRequest` | caught (114,513 bytes read in one turn, expected 16,384) |
| Q22b | No command budget | `LoopTurnBudgetTest.oneTurnAdmitsAtMostTheBudgetHoweverManyCommandsWereRead` | caught (2,731 admitted, expected 64; the parked-command test also fails) |
| Q22c | No reply budget | `LoopTurnBudgetTest.oneTurnWritesAtMostTheReplyBudgetHoweverManyFitIn64KiB` | caught (2,001 replies in one turn, expected 100) |
| Q8L | Q8's patch, against the event loop | `BackpressureTest.clientThatNeverReadsDoesNotStopOthers` | caught (7 tests failed; the other client's read timed out) |
| Q9L | Q9's patch, against the event loop | `BackpressureTest.readerStopsAtUnansweredLimit` | caught ("timed out waiting for: the reader waits at the limit") |
| Q10L | The loop writes the protocol-error reply at once | `ConnectionEndTest.protocolErrorReplyComesAfterPendingSet` | caught ("the error waits behind the held +OK") |
| Q12L | Q12's patch, against the event loop | `ConnectionEndTest.clientClosingWithRepliesPendingReturnsEveryCredit` | caught, but on the test's 30 s time limit (below) |
| Q15L | The loop closes at end of input and drops the replies | `ConnectionEndTest.halfCloseStillGetsEveryReplyThenTheConnectionCloses` | caught ("the server closed the connection" before the replies) |
| Q16L | Q16's patch, against the event loop | `BackpressureTest.repliesHeldByASlowCommitDoNotTriggerTheStallRule` | caught (the stall rule closed the connection: reset while reading) |

Q12 and Q12L are caught on the test's time limit, not by its assertion: the test's own wait for
the credits fails after 10 s, then `TestServer.close` waits 10 s more and the server's shutdown
waits for its 10 s timeout, so the 30 s limit ends the test first and its message ("the released
replies are discarded and every credit returns") is not shown. Q12 has failed this way in every
full run since step 2.4 (224e558, 93dce54, 0932816); `planted.sh` counts a time-limit failure as
a "fail". Not changed in this step: it needs a decision about `TestServer` or about the script.

### 2026-12-19 · Step 3.2 · The 70 to 250 ms PINGs: the machine's load is a possible cause, not a proven one
- Symptom: in the fairness runs of step 3.2 (520cdf1, 5c1f0dc), single paced `PING`s took 70 to
  250 ms in some runs of every configuration, with and without budgets.
- Machine state during those runs: probably about 7 GB of swap in use, Docker's virtual machine at
  about 50% CPU and `duetexpertd` at about 86% CPU. This was not recorded by the script, so it is
  an estimate, and a possible cause of the slow `PING`s, not a proven one.
- Clean state for comparison: after a restart, at 00:42 on 2026-12-19, swap 0, load average 1.96
  and falling, no process above 0.3% CPU. macOS background services (`duetexpertd`,
  `siriactionsd`, `mds_stores`, `mobileassetd`) can start again at any time: `mobileassetd` was at
  about 80% two minutes later and quiet again before the run.
- How measured: `scripts/bench-fairness.sh` now takes a 1 s `top` sample before the server starts
  and one in the middle of the measuring window, keeps the busiest processes outside the benchmark,
  and flags a run BUSY when one of them is above 20% of a core (5762bfb). Then the same run as
  520cdf1: `--rounds 3 --seconds 10`, budgets 64, 256, 1,024 and none, 1 and 8 floods, on
  5762bfb. Swap stayed at 0; load average 2.5 to 5.2. Note that a budget given as one number keeps
  the default of 256 replies per turn, which 520cdf1 did not have, so only "64" (= 64:256, the
  chosen budgets) has an earlier run with the same configuration (5c1f0dc).
- Result (medians of 3 rounds; maxima of each round; every run is in the results log):

  | Budget | Floods | p50 / p99 | Maxima | BUSY runs |
  |---|---|---|---|---|
  | 64:256 | 1 | 0.10 / 0.20 ms | 1, 1, 1 ms | 0 |
  | 256 | 1 | 0.67 / 0.87 ms | 3, 56, 2 ms | 1 (the 56 ms run: `duetexpertd` 32% during it) |
  | 1,024 | 1 | 0.78 / 1.06 ms | 99, 87, 83 ms | 2 |
  | none | 1 | 0.79 / 1.12 ms | 82, 84, 98 ms | 1 |
  | 64:256 | 8 | 0.60 / 0.87 ms | 28, 7, 7 ms | 0 |
  | 256 | 8 | 4.33 / 4.95 ms | 15, 13, 12 ms | 0 |
  | 1,024 | 8 | 4.75 / 16.47 ms | 82, 90, 108 ms | 0 |
  | none | 8 | 4.64 / 12.71 ms | 82, 94, 77 ms | 0 |

  With the chosen budgets (64:256) and one flood, no slow `PING` remained: maxima of 1 ms in 3 of
  3 rounds, against 3 to 144 ms in the 7 runs of 64:256 at 5c1f0dc (load 4 to 5). For this
  configuration the clean state agrees with the machine's load as the cause. With 1,024 commands
  per turn or no command budget, `PING`s of 77 to 108 ms remained in all 12 runs, 9 of them not
  flagged BUSY, so the machine's load does not explain those.
- Limits: the two samples cover about 2 s of each run, so an unflagged run may still have had a
  short burst of other work; one run, one machine. The maxima of the large budgets sit at 77 to
  108 ms, close together, which suggests one fixed cause (a server pause such as GC, or a delay in
  the kernel's TCP path); neither has been checked.
- Root cause: not known at the time. Next check, not done here: run the server with GC logging and
  compare the times of the slow `PING`s with its pauses. Done in step 3.3: for 1,024 or no command
  budget they are server GC pauses over a reply backlog (entry below).
- Fix commit: none (5762bfb adds the CPU samples to the benchmark).
- Regression test: none; a benchmark observation.
- Planted or real: real observation, not yet shown to be a bug.

### 2026-12-19 · Step 3.3 · Q12 and Q12L were caught only by the time limit: the cleanup waited twice for the same thing
- Symptom: since step 2.4, planted bugs Q12 and Q12L failed their test
  (`ConnectionEndTest.clientClosingWithRepliesPendingReturnsEveryCredit`) on the 30 s time limit
  ("timed out after 30 seconds"), so the test's own message was never shown; `planted.sh` counted
  that as caught although the bug is marked "fail".
- How found: the full planted runs (224e558 onwards); journal of step 3.2.
- Minimal reproduction: `scripts/planted.sh Q12` on 13b1f07 (the report says `timeout`).
- Root cause: three waits for the same leaked credit added up. The test waits 10 s for every credit
  to come back and fails; then `TestServer.close` waits another 10 s for the same condition; then the
  server's shutdown waits up to its 10 s timeout, 2 s more after closing the connections, and up to
  2 s for the layer: about 34 s, past the 30 s limit, before the test's failure could be reported.
- Fix commit: ac437b3. `TestServer.awaitIdle()` remembers a failed wait of the full limit, and
  `close` then checks the credits at once instead of waiting again; the check itself is unchanged
  and still fails (its error is added to the test's as suppressed). The limit was not raised and no
  check was removed. `planted.sh` now reports MISSED for a "fail" bug whose test failed only on a
  time limit, and `test-reports.sh` calls a failure "timeout" only when the test's time limit says
  so ("time limit exceeded", or JUnit's "...() timed out after N"); a test's own timed wait
  ("Read timed out", "timed out waiting for: ...") is the test's check.
- Regression test: `scripts/planted.sh Q12 Q12L` on ac437b3: both caught on the assertion, 22.0 s
  each. The saved reports of the last full run, judged by the new rule: only Q12 and Q12L would have
  been MISSED (results log).
- Planted or real: real (a test-infrastructure bug).

### 2026-12-19 · Step 3.3 · netstat sometimes printed nothing, so the benchmark ran out of local ports
- Symptom: in a trial of `scripts/bench-servers.sh`, `redis-benchmark` failed with "Could not
  connect ... Can't assign requested address" although the script had checked that enough local
  ports were free; the count of idle connections stayed at 0 while 5,000 were open.
- How found: the first trial runs of the script, before it was committed.
- Minimal reproduction: not reliable. With thousands of sockets open or in TIME_WAIT,
  `netstat -an -p tcp` printed no line at all, not even its header, and exited 0, several times in a
  row; a few minutes later the same command printed every socket. It happened from the script's
  bash and from a plain `bash -c`, and not when tried from zsh at the same time; no environment
  variable explained it.
- Root cause: not known (netstat's, not Strata's). The script trusted an empty output as "no ports
  in use", started the next 10,000 connections while about 11,000 were in TIME_WAIT (30 s here), and
  ran out of the 16,384 local ports.
- Fix commit: c7458fc (the script's first commit). The script counts sockets with the kernel's
  `net.inet.tcp.pcbcount` (an upper bound: it includes the server's side and TIME_WAIT) and counts a
  server's connections with `lsof` on its process. A second bug of the trials: `top | head` under
  `pipefail` ended the script silently when `head` closed the pipe; the line limit is now in awk.
- Regression test: none; the full run reached 5,000 idle connections in 15 of 15 server runs and no
  case failed to connect.
- Planted or real: real (a tooling surprise).

### 2026-12-19 · Step 3.3 · The 77–108 ms PINGs with a large command budget are server GC pauses over a reply backlog
- Symptom: with 1,024 commands per turn or no command budget (and the default 256 replies per turn),
  single paced `PING`s of 77–108 ms in every run, also on a clean machine (entry above); never with
  64:256, even at a higher flood rate, which argued against GC alone.
- How found: `scripts/bench-fairness.sh --gc-log --slow-ms 20` (4fce3ba): a GC and safepoint log in
  the server's, the flood's and the paced client's JVMs, with wall-clock times, and the send time of
  every `PING` over 20 ms; `scripts/bench/slow-pings.py` lines them up.
- Minimal reproduction: `scripts/bench-fairness.sh --budgets "64:256 none:256" --floods "0 1"
  --rounds 3 --seconds 10 --gc-log --slow-ms 20`, then `python3 -I scripts/bench/slow-pings.py
  build/bench-fairness/<run>`.
- Result: with none:256 and one flood, 20 of 20 slow `PING`s (79–89 ms) fall inside a server
  young-GC pause of the same length (79–88 ms, `G1 Evacuation Pause`, about 270–300 MB surviving
  each). With 64:256 the server's pauses were at most 1.3 ms and no `PING` was slow. The client
  JVMs had no GC pause. Without a flood, one `PING` per run took 32–40 ms: always the run's first
  (sent at the start time), in no pause of any JVM, so it is the cold first request, not a pause.
- Root cause: with no command budget a turn admits up to about 2,700 commands from the flood but
  writes at most 256 of its replies, so its outbound queue grows until the output limit (16 MiB
  counted) stops reading. A live heap histogram during such a run held about 246,700 `Reply`
  objects (61 MB, about 250 bytes of heap per reply against 68 counted bytes); with 64:256, 2 MB.
  Every young GC copies that backlog. The budget does not change the GC; it decides whether a
  backlog forms. Ruled out: GC or safepoints in the client JVMs; Nagle with delayed ACK
  (`TCP_NODELAY` is set on both ends); the machine's load (no run flagged BUSY in this check).
- What was also measured: the reply budget alone, none:256 against none:none, one session,
  alternating (ADR-001, section 2): p50 0.58 against 6.06 ms, but maxima of 83–88 ms against
  7.7–13.2 ms, and flood throughput 1.19 against 1.34 M replies/s. The earlier statement that the
  reply limit alone took p50 from 7.71 to 0.79 ms compared runs on two machine states (520cdf1 under
  load, 5762bfb clean); in one session the factor is about ten, and it comes with these pauses.
- Fix commit: none to the server: the chosen budgets (64:256) keep admission below writing. ADR-001
  now says so. Open: ADR-002's 64 counted bytes per reply understate a small reply's heap cost about
  fourfold, so a connection at its output limit can hold about 60 MB of heap.
- Regression test: none; a benchmark observation. (`-Xlog` also rejected a file name with a colon,
  the run folder `b64:256`; the name is quoted now, 4fce3ba.)
- Planted or real: real (a configuration interaction, not a bug in the chosen configuration).

### 2026-12-19 · Step 3.4 · The README's quick-check ranges were too narrow for a 2-round check
- Symptom: the owner's `scripts/bench-servers.sh --quick` on 6b342d8 put both `SET` results with 50
  clients below the README's expected ranges (medians 2.0% and 4.4% below their low ends, single
  rounds up to 7.3% below), and one threads `GET` round 3% above; 3 of its 4 runs were flagged BUSY.
  Every other result was inside, and no case failed a check.
- How found: comparing that run's `summary.md` (`build/bench-servers/6b342d8-20261219-015836/`) with
  the README's table before approving ADR-001.
- Minimal reproduction: `scripts/bench-servers.sh --quick` on a machine where another process uses
  20–60% of a core at times; compare the summary with the README.
- Root cause: the ranges came from one 5-round run and one 2-round check (8 cases, few rounds), so
  they described those runs, not the spread a 2-round check has on an ordinary desktop. The servers'
  code did not change between c7458fc and 6b342d8; the script's only change (666a6b5) is where it
  samples other processes' CPU.
- Fix commit: the 3.4 docs commit: the README's ranges are now the lowest to the highest single
  round of all three runs (666a6b5, c7458fc, 6b342d8), with a note on what a result outside them means.
- Regression test: none; a documentation range. The results log keeps the run with its BUSY flags.
- Planted or real: real (a documentation error, not a server bug).

### 2026-12-19 · Step 3.4 · Making the event loop the default would have moved tests between layers silently
- Symptom: none seen; found by listing everything that used the default before changing it.
  `TestServer` fell back to `threads` when `strata.test.server` was unset, `:server:test` did not set
  it, `CompatCompare` and the `:server:compat` task fell back to `threads`, `NoPinningTest` (virtual
  threads only) took the task's layer instead of naming it, `ManualServer` used
  `ServerConfig.defaults()`, and `MainTest` started its warning check with the default.
- How found: `git grep` for `ServerConfig.defaults()`, `connectionLayer`, `--server`,
  `strata.test.server` and `compatServer` over code, scripts and docs.
- Minimal reproduction: in 6b342d8, change only `ServerConfig.defaults()` to `EVENT_LOOP`:
  `ManualServer` and `MainTest`'s warning check move to the event loop, and a mistyped
  `-Dstrata.test.server` (or none) still runs every shared test against `threads`; nothing fails.
- Root cause: two places resolved "no layer named" to a layer of their own instead of refusing.
- Fix commit: the first 3.4 commit (before the default changed): `:server:test` names `threads`;
  `TestServer` fails if no layer is named; `NoPinningTest` names `threads`; `CompatCompare` and
  `:server:compat` require the layer; `ManualServer` takes `--server` and prints its layer; `MainTest`
  starts both layers, each named. Then the default changed in a commit of its own, and the counts
  stayed the same: 110 tests against threads (111 with the new default test) and 57 against the
  event loop.
- Regression test: `MainTest.theDefaultServerIsTheEventLoop`; `TestServer.taskLayer()` refuses a
  missing or unknown layer.
- Planted or real: real (a hazard removed before it happened).

### 2026-12-19 · Step 4.1 · Two design faults in the proposed expiry rules, found in review before any code
- Symptom: (1) The proposed active-expiry pace (one slice of 32 every 100 commands) removes at most
  32 keys per 100 commands while those commands can create 100 expiring keys, so expired keys would
  accumulate without bound under steady load on a busy executor. (2) The proposal let followers,
  flush and compaction remove expired entries by their own clock, but `Expire(key, at)` (from
  `EXPIRE`/`PERSIST`) carries no value and needs the entry to exist when it is applied.
- How found: owner's review of ADR-009 (Proposed); fault 1 with a simulation, fault 2 with a timeline.
- Minimal reproduction: (1) unique keys, V = 100,000 live, 10 million commands, a slice every 100
  commands: 7.0 million keys held and growing (results log, 2026-12-19). (2) k has `at` = 1005;
  `PERSIST k` executes at 1000 and is logged; a follower whose clock reads 1010 removes k before the
  record arrives, then cannot apply it; or a flush writes k as a tombstone at 1010 and a crash
  replays the `PERSIST` onto nothing. Either way k is lost, though its client was told it is
  permanent.
- Root cause: (1) the pace was chosen from Redis's defaults without checking that removal can match
  the worst-case creation rate: with one slice every N commands, expired keys level off at
  V · N / (32 − N) only for N < 32. (2) "Expired" was taken to mean "removable", but removability
  depends on which log records may still be applied, not on any clock.
- Fix commit: ADR-009 amended and accepted in step 4.1 (slice every 8 commands with a gate; the
  removal rule of section 3a with a time in every record); code in step 4.1.
- Regression test: `ActiveExpiryTest.expiredKeysHeldLevelOffUnderSteadyCreation` (planted E20);
  `ActiveExpiryTest.anExpiredEntryOlderThanAPendingRecordIsKept` (planted E22); Sections 6, 8, 11
  and 16 tests listed in ADR-009, section 3a.
- Planted or real: real (design), caught before implementation.

### 2026-12-20 · Step 4.1 · The level-off test depended on how fast the commit thread ran
- Symptom: `ActiveExpiryTest.expiredKeysHeldLevelOffUnderSteadyCreation` failed once in a build
  that ran while another build used every core; under deliberate CPU load (one busy loop per core)
  it failed 2 of 6 runs, holding up to 24,637 keys against a bound of 15,000 (13,333 expected).
- How found: building each step-4.1 commit on its own in a temporary worktree; then reproduced
  under load.
- Minimal reproduction: the test as first written, with a commit stage that reports from its own
  thread, run while every core is busy.
- Root cause: the executor holds keys in two places the test counted, the volatile set and the
  overlay, and an expired committed key cannot be removed while a pending record executed at or
  before its expiry exists (ADR-009, section 3a). Both grow with the commit thread's lag: at about a
  million commands a second, a few milliseconds without CPU leave thousands of writes pending. The
  count measured the scheduler as much as active expiry.
- Fix commit: the commit that adds this entry. Commits now come from the executor's own inbox: the
  stage is paused, and after every 64 commands an executor call releases everything submitted, so
  no write stays pending for more than 64 commands, whatever the scheduling. With the fixed seed the
  run is deterministic: 13,364 keys held after 100,000 commands and 13,360 after 300,000, the same
  with and without CPU load. The bound was not changed.
- Regression test: the test itself; planted E20 still makes it fail.
- Planted or real: real (a flaky test, not a product bug).

### 2026-12-20 · Step 4.1 · Planted E18 was caught only by the property, not by its named test
- Symptom: `scripts/planted.sh` on fb7869f reported E18 (commit application skips a `Put` whose
  expiry has passed) as MISSED: `ActiveExpiryTest.commitApplicationIgnoresTheClock` passed with the
  bug in place. `ExpiryProperties.modelAgrees` did fail (a committed key missing after the final
  release).
- How found: the planted run of the step's bugs (E1, E2, E4 to E7, E11, E12, E15, E17, E18, E20 to
  E22, E24, Q17, and the remade Q2, Q4 to Q7, Q13): 21 of 22 caught.
- Minimal reproduction: `SET k v PX 10` and `PEXPIRE k 1000` pending; the clock advances 100 ms; the
  commits are released. With no command between the clock move and the release, the executor's own
  time is still the time of the `SET`, so a bug that compares the `Put`'s expiry with that time
  sees a live value and applies it.
- Root cause: the test moved the clock but not the executor's time. The executor reads the clock
  only when it runs a command (ADR-009, section 1), so "the clock has passed the expiry" was not
  what the commit saw.
- Fix: the test runs a `PING` from another client after advancing the clock and asserts the
  executor's time before releasing (af3d989). `scripts/planted.sh E18` on af3d989: caught by its
  named test.
- Regression test: `ActiveExpiryTest.commitApplicationIgnoresTheClock` (planted E18).
- Planted or real: planted (E18). Not counted as a real bug; the test was too weak.

### 2026-12-20 · Step 4.1 · PLANTED: the step's planted bugs
- E1, E2, E4, E5, E6, E7, E11, E12, E15, E17, E18, E20, E21, E22, E24 (new, ADR-009, section 14)
  and Q17, with Q2, Q4, Q5, Q6, Q7 and Q13 remade for the new executor code, each applied alone by
  `scripts/planted.sh`: all caught by their named tests (E18 after the fix above). Results log,
  2026-12-20.
- Planted or real: planted.

### 2026-12-20 · Step 4.2 · The history checker crashed on a counter that got a seq but cannot succeed
- Symptom: `HistoryCheckerTest.aCounterErrorWithASeqAndASuccessWithoutOneAreCaught` failed with a
  `ClassCastException` (`Result$Err` to `Result$Int`) in `HistoryChecker.apply`, instead of the
  checker reporting the problem.
- How found: the checker's own self-test, written with the change, before it was committed.
- Minimal reproduction: a history with `SET s abc` (seq 1) and `INCR s` with seq 2.
- Root cause: `apply` computed the counter's new value from the model and cast it to an integer,
  assuming that a counter with a seq succeeds; for a history where it cannot, `noChange` reports the
  seq, and `apply` must then leave the state unchanged.
- Fix commit: e0c413e (`apply` skips a counter the model says fails).
- Regression test: `HistoryCheckerTest.aCounterErrorWithASeqAndASuccessWithoutOneAreCaught`.
- Planted or real: real, in test code (the checker), caught before commit.

### 2026-12-20 · Step 4.2 · PLANTED: E8, E9, E10, E13, E16 (+L), E23 (+L), E25, E26
- E8, E9, E10, E13, E16, E16L, E23 and E23L (ADR-009, section 12) and two more for this step's
  code: E25 (an array's counted output is the sum of its values' lengths, as an int) and E26 (the
  threads writer drops the CRLF after a large element it wrote straight from its array). Each applied
  alone by `scripts/planted.sh` on 03f4eb4 and 372bcda: all caught by their named tests (E16 and E16L
  by the test's own timed wait for the pending-write credit to equal the staged bytes).
  `ExpiryProperties.modelAgrees` also failed for E8, E9 and E13. Results log, 2026-12-20.
- The first version of the E23 patch encoded the array through the cursor from inside the cursor's
  own constructor, which would have recursed for every `MGET`, not only a large one; it was remade
  before any run to allocate one buffer of the whole reply's length (`Math.toIntExact`), which is
  the bug ADR-009 describes.
- Planted or real: planted.

### 2026-12-20 · Step 4.3 · The parallel run's controller could wait 10 s for a write it had already seen
- Symptom: `ParallelClientsTest.repliesMatchTheHistoryRebuiltFromSeqAndPosition` failed once in ten
  runs: client 0's socket read timed out, with the stage paused and 25 writes submitted but not
  committed.
- How found: repeating the new and changed concurrent tests five times on both layers before the
  section's closing runs.
- Minimal reproduction: the controller sends its `MSET` and its record is submitted before the
  controller calls `awaitSubmitted(highestSubmitted() + 1, 10 s)`. The stage is paused and every
  client is waiting for a reply, so no later record comes; the wait lasts its full 10 s, longer than
  the clients' read limit.
- Root cause: in fbcf14c the controller read the highest submitted seq after its own record might
  already be in it, then waited for the next one. Test code only; the server was right.
- Fix commit: the commit that adds this entry (read the highest seq, then search the submitted
  records, then wait for a seq above the one read).
- Regression test: the same test; 6 further runs on each layer passed.
- Planted or real: real, in test code.

### 2026-12-20 · Step 4.3 · PLANTED: E3, E14, E19 (+L), and the section's full run
- E3 (`MSET` as one write per key, one seq each), E14 (a repeated key keeps its first value) and E19
  with E19L (the server splits `MSET` into one `SET` per pair; ADR-009, section 12; how E19 is
  written is in the decision log). Each applied alone by `scripts/planted.sh` on a5142cd: all caught
  by their named tests on their own checks. E3 also fails `MsetConcurrentReadersTest` (an `MGET`
  after the failure saw two `MSET`s), `oneSeqOneRecordOneReply` and `ExpiryProperties.modelAgrees`;
  E19 also fails `MsetCommandsTest` and the history-checked parallel run.
- The full run at the section's close, on cb96c47: all 70 bugs caught by their named tests, and the
  unpatched code passed every test task first. Results log, 2026-12-21.
- Planted or real: planted.

### 2026-12-21 · Step 4.3 · Step 4.1's throughput drop was mostly load; pipelined SET on threads stays lower
- Symptom: step 4.1's before/after check (2 rounds each, every run BUSY, load 3.8–5.8) put the branch
  1–6% below main in 7 of 8 throughput cases. Rerun after a restart with swap 0 and 8 rounds per
  commit, alternated: 6 of the 8 cases are within ±1.5% of main. Threads `SET -P 16` is 6.6% lower
  with ranges that do not overlap (573–637 against 637–686 thousand/s) and threads `GET -P 16` 4.2%
  lower with overlapping ranges; every event-loop case is within 1.2%. Under ADR-001's rule none of
  the 16 comparisons is a real difference (the threshold is 10%). All 8 branch rounds of threads
  `SET -P 16` are below the README's quick-check range (644–704).
- How found: the section's closing bench-servers comparison (results log, 2026-12-21).
- Minimal reproduction: `scripts/bench-servers.sh --quick` in worktrees at 13c3b5b and 8e26d0d,
  alternated, at least 4 invocations each, on a quiet machine; compare threads `SET -P 16`.
- Root cause: not established; nothing was changed. The candidate is the executor's per-command
  cost for `SET` measured in step 4.1 (435 → 481 ns median, +46 ns: the extra expiry work per write).
  Pipelined on the threads layer, at about 1.5 µs per request, +46 ns accounts for about 3% if the
  executor thread is the limit there; the event loop's pipelined `SET` does not move, which fits a
  limit elsewhere on that layer. The remaining 3–4% and the higher p99 of threads `SET -P 16`
  (1.59 → 1.86 ms, ranges overlapping) are not explained.
- Fix commit: none; below ADR-001's threshold for a real difference.
- Regression test: none; a measurement.
- Planted or real: real (a measurement; no bug).

### 2026-12-21 · Step 5.1 · Pipelined SET on threads: 30 more minutes, cause still not established
- Symptom: as in the entry above (threads `SET -P 16` 6.6% lower after Section 4).
- What was tried: the CPU time each thread group used per `SET`, before (13c3b5b) and after (f469794),
  4 rounds each on both layers. The idea was that if the executor is the limit on the threads layer,
  its extra work per command must show up as lost throughput there.
- Result: not conclusive. Another program kept the machine at a load of 60 to 270, so throughput was
  about a tenth of normal. The executor used more CPU per `SET` after Section 4 on both layers
  (medians 1,248 to 1,661 ns on threads, 1,391 to 1,512 ns on the event loop), but the rounds overlap
  and the increase is larger than the 46 ns measured on a quieter machine.
- Decision: the README's quick-check ranges now include the 8 rounds of 8e26d0d, with the reason
  given there. No code changed.
- To settle it: the same measurement on a quiet machine, together with step 5.5's before-and-after
  `bench-servers.sh` run.
- Planted or real: real (a measurement; no bug).

### 2026-12-21 · Step 5.1 · Two ExecutorStopTest tests ran into their time limit under load
- Symptom: `scripts/ci.sh --publish` on 4458aa1 failed: `everyCallCompletesAndEveryAcceptedSubmitRunsWhenCloseRacesWithThem`
  and `everyCallCompletesAndLostSubmitsAreCountedWhenTheExecutorDies` reached their 30 s limit. No
  assertion failed.
- How found: the closing CI run of the step.
- Minimal reproduction: none; it needs a machine at a load of 100 to 200 on 8 cores.
- Root cause: the load came from a virtual machine and another project's Python program. Alone, after the
  load had fallen, the two tests took 0.46 s and 0.42 s, and the whole CI run then passed on the
  same commit. The engine code was identical to `main`.
- Fix commit: none. The limits were not raised.
- Regression test: none needed. Since then the load is checked before a CI run.
- Planted or real: real (the environment; no bug found in Strata).

### 2026-12-21 · Step 5.2 · A list's expiry could return more write credit than it took
- Symptom: none seen; found while writing the code. `EXPIRE`, `PEXPIRE` and `PERSIST` took at least
  key + 8 bytes of write credit, but on a list they stage its header, key + 33.
- How found: reading ADR-010, section 6 against section 1 before writing the commands.
- Minimal reproduction: with commits paused, an inline `PERSIST l` (10 request bytes) on a list with an
  expiry stages 34 bytes. Returning more credit than was taken stops the server.
- Root cause: section 6 lists what pushes, pops and hash writes stage, and leaves out the commands
  that already existed and now write a header.
- Fix commit: 9b35fa0, before any version with lists was pushed (decision log, same date).
- Regression test: `ListCommandsTest.anInlinePushNeverReturnsMoreThanItTook` (it sends `PEXPIRE` and
  `PERSIST` too) and `CommitRecordTest.mostStagedBytesBoundWhatEachCommandCanStage`.
- Planted or real: real (a design gap, never released).

### 2026-12-22 · Step 5.3 · Small pending writes exhaust the heap before the pending-write credit is full
- Symptom: with commits stopped, a server with its default limits and a 4 GiB heap ran out of memory with
  only 18 to 238 of its 256 MiB of write credit in use. In two cases the event loop had died but the
  process stayed up and answered nobody; on the threads layer the server spent its time in full
  collections of about 10 s.
- How found: a measurement of the worst case for ADR-010's known limit (results log, 2026-12-22).
- Minimal reproduction: `scripts/bench-pending-heap.sh --layers event-loop --kinds set-keys`.
- Root cause: credit counts the bytes of keys, values and headers, not objects. After it executes, a
  one-byte `SET` keeps 2 to 9 B of credit and holds 445 to 530 B of heap (record, effect, ticket, reply
  slot, overlay entry). For `SET` the credit can never fill: 10,000 connections with 1,024 unanswered commands
  each are the only limit, 10.24 million writes. That takes thousands of connections, or a few hundred
  that send large `MSET`s. The process stays up because the handler of a fatal error needs memory too.
- Fix commits: 0d5779a, a fixed charge per write, key and element in the credit (ADR-002, section 4; ADR-010,
  section 2); b6266aa, `-XX:+ExitOnOutOfMemoryError` in the start script. The first figures tried left 10%
  above the measured heap and were raised before the commit; the least is now 29%.
- Regression tests: `PendingWriteChargeTest`, which fails with the charge set to zero, and `OutOfMemoryExitTest`,
  which fails without the flag. The 8 floods measured before the fix, and 4 more on threads, all
  leave the server answering now.
- Planted or real: real.

### 2026-12-22 · Step 5.3 · ListTest.elementsAreAnyBytes depended on thread timing
- Symptom: `Index 1 out of bounds for length 0`: no reply had been released when the test looked.
- How found: a run of the engine tests against the credit prototype, which the failure has nothing to do with.
- Minimal reproduction: the test repeated 5,000 times failed 1,807 times.
- Root cause: the test called `releaseThrough(1)` without first waiting for the push to be submitted. If
  the release came first, the stage committed the push later on its own thread, possibly after the
  test's `sync()`. The other engine tests that release writes were checked and do not do this.
- Fix commit: this entry's commit: `sync()` before the release. No limit was raised, nothing is retried.
- Regression test: the test itself, 0 failures in 5,000 repetitions.
- Planted or real: real (a bug in a test; Strata was correct).

### 2026-12-22 · Step 5.4 · SET's IFEQ and IFNE options were an undocumented difference
- Symptom: 7 of redis-py's own tests got `-ERR syntax error` from Strata where Redis replied.
- How found: the first run of `scripts/clients.sh --upstream`.
- Minimal reproduction: `SET k w IFEQ v`.
- Root cause: compatibility.md and the compat cases were written from the options Strata refuses by name (`KEEPTTL`, `GET`,
  `EXAT`, `PXAT`). redis-server 8.12.2 also has `IFEQ`, `IFNE`, `IFDEQ` and `IFDNE`, which nobody had compared.
- Fix commits: 413a769 (compat case `set-ifeq`, listed as a difference), 9081e96 (the `SET` row). Strata's reply is unchanged.
- Regression test: the compat case, and the 7 tests listed in `compat/redis-py/upstream.tsv`.
- Planted or real: real (a gap in the documentation; Strata does not claim these options).

### 2026-12-22 · Step 5.5 · close() could wait 12 seconds for an event loop that had died
- Symptom: `EventLoopDeathTest.afterTheLoopDiedShutdownDoesNotWaitForIt` failed once on its own check: "nothing waited for
  the dead loop (took 12012 ms)". The server had logged `connections=0, registered=2`.
- How found: a local run of the whole server suite, on a busy machine (load 13.75 just after it).
- Minimal reproduction: `EventLoopDeathTest.closeDoesNotWaitForALoopThatDiesDuringIt`: a bug kills the loop after `close()`
  has begun. It failed at 12,036 ms, without any load.
- Root cause: the server, not the test. After a bug on the loop, both the fatal error's own thread and a caller of
  `close()` may do the shutdown; the first one does. The fatal path waits for no connection. `close()` waited the
  shutdown timeout (10 s) and 2 s more until every connection was deregistered, which only the loop can do, and the
  loop was dead. The fatal thread normally starts first, so the test passed; under load `close()` came first. In
  production it needs a stop signal at the moment of a fatal error, and it delays the exit by up to 12 s.
  ADR-001 (Failure modes) says shutdown does not wait for the dead loop.
- Fix commit: this entry's commit. A loop that dies says so (`Credits.connectionsAbandoned`), and `awaitIdle` then
  returns at once. No time limit was raised.
- Regression test: the reproduction above, which forces the order, and the test that failed.
- Planted or real: real.

### 2026-12-22 · Step 5.5 · The parallel history run was too short for its own coverage checks
- Symptom: `ParallelClientsTest` failed with "the run saw HSETs (39), HDELs that removed fields (0) and HGETALLs with
  fields (19)". The history itself was correct.
- How found: 20 repeated runs of the test, while the run with a failure inside a pop was being added.
- Minimal reproduction: the test repeated 200 times on each layer failed 11 times on threads and 13 on the event
  loop, about 1 run in 17. Every failure
  was a coverage check: no `HDEL` that removed a field, no pop that removed an element, no `TTL` of a key with an
  expiry, or no `LRANGE` or `HGETALL` with elements.
- Root cause: the test. Steps 5.2 to 5.4 added lists, hashes, `DBSIZE` and `INFO` to the mix but not to its length, and all
  types share five keys, so about a third of the commands get `WRONGTYPE`. Of 3,200 commands, a median of 4 `HDEL`s and
  5 pops changed anything before the failure point, so now and then none did.
- Fix commit: this entry's commit: 1,600 commands per client instead of 400. No check was removed or loosened, and
  nothing is retried.
- Regression test: the test itself: 1,000 runs on each layer, 500 of them with the failure inside a pop, with no failure;
  the lowest count of any kind was 4 (results log).
- Planted or real: real (a bug in a test; Strata was correct).

### 2026-12-23 · Step 5.5 · Pipelined SET on the event loop: the same code, 14% slower than two days earlier
- Symptom: in the closing throughput comparison, event loop `SET -P 16` was 23% faster on the branch (614 → 756 thousand/s,
  ranges far apart). About 100 of the 142 thousand/s come from main being low: f469794 gave 596 to 624 in all 8 rounds, where 8e26d0d, whose code under
  `engine`, `server` and `protocol` is the same, gave 709 to 719 in 8 rounds on 2026-12-21. The other seven cases moved by 3.5% or less.
- How found: comparing the run with the results log's row of 2026-12-21.
- Minimal reproduction: `scripts/bench-servers.sh --quick` in worktrees at f469794 and 44ee19f, alternated, 4 runs each.
- Root cause: not established. Each build is steady within a session and differs between sessions, so noise between rounds
  does not explain it. Not investigated further.
- Consequence: the +23% is not claimed as an improvement. How much of it is Section 5's code and how much is whatever made
  main slow in this session cannot be told from these runs. Numbers from different sessions are not compared to judge a change.
- Fix commit: none; no case is slower.
- Regression test: none; a measurement.
- Planted or real: real (a measurement; no bug).

### 2026-12-23 · Step 6.1 · Java's force() on macOS flushes the drive, except on network volumes
- Symptom: none; an answer the log's design depends on. It was not known whether `FileChannel.force` is a plain `fsync` on macOS, which can leave data
  in the drive's cache.
- How found: the JDK 21.0.13.1 source, the installed `libnio.dylib`, and timing. All three say `F_FULLFSYNC`: 2.93 ms for each sync, where a plain
  `fsync` takes 0.03 ms.
- The surprise: if `F_FULLFSYNC` fails on a volume that is not local, the JDK calls plain `fsync` and returns that result. It is a failed sync tried again, out of the
  caller's sight, which ADR-003 forbids.
- Consequence: [ADR-004](adr/004-write-ahead-log.md) (proposed) refuses network volumes.
- Fix commit: none; design only.
- Regression test: planned with the log's directory code in step 6.2.
- Planted or real: real (a surprise; no bug in Strata).

### 2026-12-23 · Step 6.2 · The search for a later record could have made a start take hours
- Symptom: none in running code; found in the design before the search was written.
- How found: working out the false-match estimate for [ADR-004](adr/004-write-ahead-log.md), section 8.
- Minimal reproduction: a 136 MiB record whose value is full of forged records that each claim to reach to the end of the file, cut before its end. Adding up each
  one's checksum on its own reads 242 TB (computed). Even random bytes give 2.4 million plausible lengths in 136 MiB if only the length is checked first.
- Root cause: the design checked the length and then the checksum, so a client's value decided how much work a start does.
- Fix commit: 64c98e4. The cheap rules come first, and a checksum is computed from notes taken every 256 bytes.
- Regression test: `RecoveryTest.aValueFullOfForgedRecordsIsSearchedInBoundedWork`, which counts the bytes read.
- Planted or real: real (a design gap, never released).

### 2026-12-23 · Step 6.2 · A refused second open could give up the first one's lock
- Symptom: none in running code; a known trap, avoided when the lock was written.
- How found: the documentation of Java's `FileLock`: on some systems, closing any channel on a file gives up all locks that the process holds on it.
- Minimal reproduction: in one process, lock `LOCK`, open a second channel on it, be refused, close that channel. Another process could then get the lock.
- Root cause: such a lock belongs to the process, not to the channel.
- Fix commit: the lock's first version. A directory already locked by this process is refused before `LOCK` is opened.
- Regression test: `LogDirectoryTest.aRefusedAttemptInTheSameProcessDoesNotLoseTheLock`, with a second process.
- Planted or real: real (a surprise; no bug in Strata).

### 2026-12-23 · Step 6.2 · PLANTED: W4, W5, W6, W10, W11, W16, W17, W20, W21
- The bugs of [ADR-004](adr/004-write-ahead-log.md), section 11, that need no engine, and W21 (the checksum without the log id), each applied alone by
  `scripts/planted.sh --module storage` on fd2d593: all 9 caught by their named tests on their own checks. Results log, 2026-12-23.
- W17 passes a loop over every changed byte: a changed length moves the place of the checksum, so chance finds it. It is caught by a value that holds the right checksum
  where a shorter record would end.
- W21 fails as the change to the ADR feared: after an ordinary interrupted write the start is refused, because of bytes a client stored.
- Planted or real: planted.

### 2026-12-23 · Step 6.3 · The crash harness failed on a pop whose reply never arrived
- Symptom: 1 of 8 runs of `CrashHarnessTest` ended with a `NullPointerException` in `HistoryChecker.checkPops`.
- How found: running the harness 8 times, a new seed each (seed -1139153720727889421).
- Minimal reproduction: a pop that is in the log although the kill came before its reply left, then the check of the whole history.
- Root cause: the checker learned that a reply can be missing, but its count of popped elements did not. The server was right.
- Fix commit: 38c4be5.
- Regression test: `CrashHistoryTest.aPopWithoutAReplyIsNotCounted`.
- Planted or real: real (in a test tool; no bug in the server).

### 2026-12-23 · Step 6.3 · PLANTED: W1, W2, W3, W7, W8, W9, W18
- The step's bugs from [ADR-004](adr/004-write-ahead-log.md), section 11: all 7 caught by their named tests on their own checks (731582d). Results log, 2026-12-23.
- The crash harness was also tried on three broken servers that are not in `bugs.tsv`: replies 20 ms before the write, an expiry 1 ms off in the log, and removed hash
  fields forgotten on replay. It failed for each. The first version of the early reply made the server hang, so the harness ended on its time limit; made again, it was
  caught by the check itself ("acknowledged, but the log ends at seq 31").
- Planted or real: planted.

### 2026-12-23 · Step 6.3 · 45 ns for each record cost 4% of the throughput
- Symptom: the tag takes 45 ns for each record measured alone, which predicts a loss of 0.6%. The server lost 4.1% and 4.4% with pipelined `SET`s at `always`.
- How found: `scripts/bench-servers.sh --quick --durability always` with and without the hash, then Java Flight Recorder and builds that differ in one thing each.
- Minimal reproduction: time the hash in bursts of 400 with a sleep of 3 ms between them: 80 to 116 ns each, against 33 ns without the sleep.
- Root cause, in part: work of the log thread stands between two syncs, so it delays the whole batch although the thread is only 13% busy; and the processor is slow
  just after a sleep. This explains about half. The syncs were also about 0.06 ms longer with the hash; why is not known.
- Ruled out: a second checksum pass, objects made for each record, the content of the tag bytes, the log's directory.
- Consequence: a cost measured in a tight loop says little about a thread that sleeps between batches. The cost is accepted ([decision log](decision-log.md)).
- Fix commit: none.
- Regression test: none; a measurement.
- Planted or real: real (a surprise; no bug).

### 2026-12-23 · Step 6.3 · ExpiryProperties failed on its own coverage check
- Symptom: `scripts/ci.sh` failed on c860fc9: "read of an expired pending entry" came up in 4.99% of the tries, and the test asks for 5%. All 10,000 tries
  agreed with the model.
- How found: the step's closing CI run.
- Minimal reproduction: the share in the 14 kept reports lies between 4.99% and 8.20%; 3 more runs gave 5.20% to 5.81%.
- Root cause: the test. Section 5 added lists, hashes and `DBSIZE` to the mix but not to the length of a script, so the share fell to about 5.5%, too close to the
  limit for a random test. The same mistake as in step 5.5's parallel run.
- Fix commit: this entry's commit: scripts of up to 65 steps instead of 50. No check was removed or loosened, and nothing is retried.
- Regression test: the test itself: 3 runs gave 6.60% to 7.26% for this case, and the other cases came up more often too.
- Planted or real: real (a bug in a test; Strata was correct).

### 2026-12-23 · Step 6.4 · A failure test depended on which commands shared a batch
- Symptom: `LogFailureEndToEndTest.aFailedSync` failed once, at the check after a simulated process crash: `GET k` gave `new`, not `newer`.
- How found: the first run of the server's tests with the new commit stage.
- Minimal reproduction: at 37f6ec9, send the test's `MSET` only after the `SET` before it is being synced. It then fails every time.
- Root cause: the test, not the server. It sent `SET k new` and `MSET k newer m 1` in one pipeline and expected both in the batch whose sync fails. If the log thread wakes up after the first, the batch is the `SET` alone, the
  `MSET` is never written, and a restart rightly shows `new`. Step 6.3's code had the same race and always won it.
- Fix: another client's write keeps the log in a sync until everything is executed, so both commands are one batch; the second sync fails. The expected values are unchanged.
- Regression test: `LogFailureEndToEndTest.aFailedSync` itself, now without the race.
- Planted or real: real (a test).

### 2026-12-23 · Step 6.4 · The crash harness never killed the server while it created a file
- Symptom: with small log files the harness started about 60 files in 10 kills, and not one kill found a file without a record.
- How found: the harness now counts such kills.
- Root cause: the kill followed a reply at once. Replies leave when a batch is reported, so every kill hit the same point of the log's work, just after a report.
- Fix: a random wait of up to 20 ms before the kill, and files of 500 bytes. The next two runs had 14 such kills out of 40.
- Regression test: none; the harness prints the count.
- Planted or real: real (a gap in a test).

### 2026-12-23 · Step 6.4 · Planted bug W19 was missed, because its delay did not happen
- Symptom: `scripts/planted.sh` reported W19 (`everysec` acknowledges a write 5 ms before it is written) as MISSED: 10 kills lost nothing.
- How found: the first run of the step's planted bugs.
- Root cause: the patch. It waited with one `LockSupport.parkNanos`, which returns at once if the thread has a permit, and every `submit` gives the log thread one. So the write followed the report almost immediately, and
  no kill fell between them.
- Fix: the patch waits in a loop until the 5 ms have passed. The harness is unchanged.
- Regression test: W19 itself.
- Planted or real: a mistake in a planted bug.

### 2026-12-23 · Step 6.5 · Stopping on a stalled disk was reported as a bug, and waiting clients heard nothing
- Symptom: the server is stopped while the disk does not answer. At `always` its log says "fatal error; the server stops: commit stage contract broken: the stage closed with writes 2 to 2 neither committed nor failed". At both levels it
  says "the executor did not stop cleanly". A client that waits for a write gets no reply, only a closed connection. No write was acknowledged wrongly, and nothing acknowledged was missing after the next start.
- How found: the first run of a test for this case, which step 6.4 had left open.
- Minimal reproduction: at cd46501, `LogOnTestDisk.create()` under a server; hold the disk's syncs, send `SET k 2`, wait until the sync is held, call `StrataServer.close()`.
- Root cause: two. The commit stage has to commit or fail everything before its `close` returns; after its time limit the log threw an exception instead and left the writes open. And its limit was 10 s, the same as for the whole shutdown,
  so even a report at that point would have come too late to be sent.
- Fix: the commit after this entry. The log gives up after 8 s of the 10 s and reports the writes that are left as failed, so their clients get `-UNCERTAIN`. Its log line names the disk and what is at risk.
- Regression test: `StalledShutdownTest` (server), `LogStalledCloseTest` (engine); planted W23.
- Planted or real: real.

### 2026-12-24 · Step 7.2 · A header from a deleted log file would have stopped the start
- Symptom: a power failure while a log file is being created can make the next start refuse with "the log is damaged: ... its header says that it starts at seq 1", although nothing was lost.
- How found: while designing the fix for old records in freed blocks, by asking what else a freed block of a log file holds. Before the fix was built; no run had shown it.
- Minimal reproduction: at 819b4c3, a log with `wal-...1.log` (records 1 and 2) and a 64-byte `wal-...3.log` that holds a copy of the first file's header. On a disk: the new file's name is there by luck, its header is
  not, and the file system shows the first block of a deleted log file instead of zeros.
- Root cause: recovery expected an interrupted creation to leave no valid header. The first block of a log file *begins* with one, with a right checksum and the right log id.
- Fix: in the commit that added the file value (6eb8ea1). A last file that holds no record is compared with what its header must say, and removed if it differs.
- Regression test: `RecoveryTest.theHeaderOfADeletedFileInANewOneIsAnInterruptedCreation`; `PowerLossScenariosTest.aNewLogFile` on the simulated disk; planted W26.
- Planted or real: real.

### 2026-12-24 · Step 7.2 · Garbage in the header of an unfinished log file stopped the start
- Symptom: after a simulated power failure while a log file is created, the start refuses: "wal-...2.log has format version 1819043176; this server knows versions up to 1". Nothing was lost: the file never held a record.
- How found: `LogProperties.everyPowerFailureLeavesWhatWasSynced` and `PowerLossScenariosTest.tornSectors`, in their first runs on the simulated disk, as soon as it could tear sectors (jqwik seed 1690977357560227604).
- Minimal reproduction: at 6eb8ea1, `RecoveryTest.aTornHeaderOfAnUnfinishedFileIsRemoved`: a log of two records, and a next file of 72 bytes whose header is right up to its 8th byte and random after it.
- Root cause: the version is read before the header's checksum, because a newer version may change everything behind it. So any bytes there counted as a version, also in a file whose header had never been synced.
- Fix: in an empty last file a newer version counts only if the header is plausible too: its size field must fit into the file. Garbage passes that by chance about once in 70 million. In every other file nothing changed.
- Regression test: `RecoveryTest.aTornHeaderOfAnUnfinishedFileIsRemoved`, and the two above; planted W27.
- Planted or real: real.

### 2026-12-24 · Step 7.3 · The crash harness counted no kill during the creation of a log file any more
- Symptom: the harness's line said "0 kills while a new file had no record yet" in every run, with more than 300 log files in 10 kills.
- How found: reading the harness for the change to the new history format, and then its output.
- Minimal reproduction: `CrashHarnessTest` at b36201f; the count is 0 in each of 4 runs.
- Root cause: the harness took a file of at most 64 bytes for one without a record. Step 7.2 made the header 72 bytes long, and nothing failed, because the count is only printed.
- Consequence: none for the server. The kills did hit such files; only the count was wrong.
- Fix: the harness no longer knows the size of a header: a file has no record if its name says that it begins behind the last seq of the log.
- Regression test: `scripts/crash.sh` fails if none of 200 kills or more hit such a file. Ten kills in a test are too few to ask for one.
- Planted or real: real (a gap in a test).

### 2026-12-24 · Step 7.3 · The simulated disk could fill the heap of the tests
- Symptom: `OutOfMemoryError` in `PowerLossTest` while its `everysec` runs were judged, twice, both times with a planted bug in the server (H2 and H13). H13 does not touch the start, so the same could have happened without a bug, now and then.
- How found: two planted bugs that their named test did not catch, because the test process had ended before.
- Minimal reproduction: at 65532ea, H13's patch and `:server:test --tests '*PowerLoss*'`; it depends on how large the only log file is at a place with 8 loose pieces.
- Root cause: `PowerCut.all` builds every outcome of a file before it uses the first one, and each was a whole copy: up to 512 copies or more of a file of some 100 KB, twice.
- Fix: an outcome keeps only the part from the first loose sector on. The states are the same. The runs at `always` also became faster, because the whole copies were compared too.
- Regression test: `PowerLossDiskProperties` compares the states with the slow model; the runs also pass with a heap of 340 MB instead of 512 MB.
- Planted or real: real (in a test tool).

### 2026-12-25 · Step 8.2 · A test's old manifest was not there at the first power failure
- Symptom: `ManifestTest.aPowerFailureLeavesTheOldOrTheNewOne` found no manifest after a power failure "after call 0", where the old one was expected.
- How found: the first run of the test.
- Minimal reproduction: `PowerLossDisk.put` on a new disk, then `forEachCut`: the first place is the one before the `put`.
- Root cause: `put` is recorded like a call, so a power failure can come before it. The test took the file for something that had always been there.
- Fix: the test puts the file on one disk and goes on with `afterPowerLoss()`, a disk that begins with it.
- Regression test: the test itself. Three planted bugs of this step (M4, M14, M15) are checked by `scripts/planted.sh`.
- Planted or real: real (a mistake in a test; no product code was wrong).

### 2026-12-25 · Step 8.2 · Planted bug M15 was caught for the wrong reason
- Symptom: with the file value left out of the checksums, `TableFormatTest.aBlockOfAnotherTableIsDamage` failed, as it should, but its message was about the footer, not about the exchanged block.
- How found: reading the messages of the first run of the step's planted bugs, and not only its table.
- Minimal reproduction: at 1a1ddaa, `scripts/planted.sh M15`, then `M15.failed.txt`.
- Root cause: the test put the other table's block into the stored example. The patched code cannot read the stored example at all, whatever is in it, so the test never got to the block.
- Fix: the test exchanges parts between two tables that the running code has written.
- Regression test: M15 now fails because the exchanged block is accepted ("nothing was thrown").
- Planted or real: real (a weak test).

### 2026-12-26 · Step 8.4 · Three planted bugs had not applied since step 8.3
- Symptom: `git apply --check` refused the patches of E18, Q6 and T10, before anything of step 8.4 had been written.
- How found: a check of all patches at the beginning of the step's code.
- Minimal reproduction: at a20ee2a, `git apply --check scripts/planted/Q6-commit-applies-latest-pending-value.patch`.
- Root cause: step 8.3 added the memtable's lines next to the ones that these patches change. In that step only its own planted bugs were run.
- Fix: the three patches are remade, with ten others that the changes of step 8.4 touched. Each still plants the same mistake.
- Regression test: none new. `scripts/planted.sh` calls a patch that does not apply an error, but only when that bug is run; the full run comes before the section closes.
- Planted or real: real (stale test patches; no product code was wrong).

### 2026-12-26 · Step 8.4 · Power-loss runs with memtables wrote no tables
- Symptom: with memtables on, 0 of about 15,000 states of the mixed load had a table.
- How found: a new check in `PowerLossTest` that enough states come from tables. Without it the runs would have passed and shown nothing.
- Minimal reproduction: the mixed load of `PowerLossTest` with a memtable limit of 3,000 bytes of charge and no limit for its log.
- Root cause: the load has few keys and writes them again and again, and the charge counts a key once. So the memtable never got full.
- Fix: the runs limit the log of a memtable too. That is the case this limit exists for (ADR-011, section 1).
- Regression test: the check itself.
- Planted or real: real (a gap in a test).

### 2026-12-26 · Step 8.5 · A new log file after a failed directory sync of a flush
- Symptom: a flush fails when it syncs the directory. Before the commit stage hears of it, the log thread can start its next file. Its own sync of the directory then succeeds, although it says nothing about names that the failed sync should have saved. Writes in that file are acknowledged, and a power failure can take the file's name. The other direction is the same: after a failed sync of the log thread, a flush could take its manifest for safe.
- How found: thinking about when a log file may be deleted; then shown by a test.
- Minimal reproduction: at 11d2cec with the simulated disk of this step, `LogDeletionTest.afterAFailedDirectorySyncOfAFlushNoLogFileIsStarted`: "nothing was thrown".
- Root cause: since step 8.4 two kinds of threads sync the directory, and each knew only of its own failures until the report had gone through the commit stage. The simulated disk could not show it: it had no failed syncs of the directory.
- Fix: all syncs of the directory go through one guard. They run one after the other, and after the first failure every later sync and every deletion is refused (ADR-011, section 9).
- Regression test: the test above, and the rest of `LogDeletionTest`.
- Planted or real: real (product code; no released server wrote tables).

### 2026-12-26 · Step 8.5 · The test of "applied once" had no record at or below K to skip
- Symptom: planted bug M2 (a start also applies the log's records at or below K) was caught at first, then missed by the same test.
- How found: the first catch was a failure in the setup that the test shared with others, not its own check. Without that setup, `planted.sh` reported M2 as missed.
- Root cause: in the test's log the file behind K began exactly at K + 1. So the log that a start reads held no record at or below K, and half of the check could not fail.
- Fix: K and K + 1 are now in one file, and the test checks that first.
- Regression test: `CheckpointRecoveryTest.noRecordIsAppliedTwiceAfterACrashDuringLogDeletion`, with M2.
- Planted or real: real, in a test.

### 2026-12-26 · Step 8.5 · A crash test that sometimes did not see the row "after 9"
- Symptom: once, on unchanged code and with three test runs side by side, `FlushScenariosTest` failed: no place of the run at `always` belonged to the row "after 9" of ADR-011's crash table. No crash state was wrong.
- How found: the check that every row was seen, in the first run of `scripts/planted.sh`, which has no bug planted.
- Minimal reproduction: `FlushScenariosTest.aPlaceBelongsToTheRowsOfBothThreads`, with a sequence of calls from a real run. The whole failure did not come back in several thousand runs. But all four deletions of a run were always completed, and the test counted between one and four of them.
- Root cause: the test kept one current row for two flush threads. When one thread began a table while the other deleted log files, the row of the deletion was forgotten. If that happens to every deletion of a run, the row is missing.
- Fix: the test follows each table and the install separately, so a place can belong to several rows. Found on the way: at `everysec` the test's wait for the flushes could end while a memtable still waited for the sync of the log. It now waits until all are installed.
- Regression test: the one above.
- Planted or real: real, in a test.

### 2026-12-26 · Step 8.6 · With the gate, a write no longer always has a table of its own
- Symptom: `FlushIndexReuseTest.theNewestEntryAtAReusedIndexWins` found K at 2 instead of 3 after all flushes had ended.
- How found: the full build, after the gate was built.
- Minimal reproduction: a limit of one record for each memtable, three writes, and the first two flushes not installed when the third write commits.
- Root cause: not a bug in the server. A full memtable is no longer frozen while two wait. It stays the active one until the next write, also when the others are installed in the meantime. The older tests rely on one table for each write.
- Fix: those tests use limits without the gate (`FlushKit.EACH`). The tests of the gate and of the stop use the server's two (`EACH_WITH_GATE`). No check was changed.
- Regression test: `FlushGateTest.writesWaitWhileTooManyMemtablesWait` writes once more after the gate has opened, and expects everything in tables then.
- Planted or real: real, in tests.

### 2026-12-26 · Step 8.7 · `INFO` still counted deleted log files until the next write
- Symptom: a server at its disk limit was started again. The start wrote a table and deleted 5 of 6 log files. The size and the number of log files in `INFO` stayed as they were before.
- How found: the first run of the new test `FlushGateTest.aRestartAtTheLimitCanMakeRoom`.
- Minimal reproduction: write until log files can be deleted, hold the flush, let it go on, and read `INFO` without another write.
- Root cause: the commit stage copied both numbers from the log only when a batch was committed. A deletion happens on a flush thread, afterwards. Without a new write nothing copied them again. The limit itself was never wrong: it is checked against the log's own count.
- Why it matters: the way out of a full server is to wait until `INFO` shows room, and only then to write. It never showed any.
- Fix: the log counts what it deleted, and `INFO` subtracts that at the moment it is asked.
- Regression test: the one above.
- Planted or real: real.

### 2026-12-26 · Step 8.7 · A test compared `DBSIZE` of two servers that remove expired keys at different times
- Symptom: `RealDiskFlushTest` failed once on unchanged code: `DBSIZE` was 9 and must be 8.
- How found: the baseline of `scripts/planted.sh`, with two test runs side by side.
- Minimal reproduction: let one of the test's two servers remove expired keys every 1 ms and the other seldom.
- Root cause: `DBSIZE` also counts expired keys that are not removed yet, as in Redis (compatibility.md). Each server removes them in random samples, by the real time. So the two numbers may differ for a moment, and the test sent `DBSIZE` among its random commands.
- Fix: the test no longer compares these. Instead, after every start and at the end of every run, both servers must come to a `DBSIZE` that is exactly the number of keys that `EXISTS` finds. The test's clock stands still, so this must happen. Before, that was not checked at all.
- Regression test: `RealDiskFlushTest.nothingIsLostOverManyFlushesAndRestarts`; it passed with the setup of the reproduction.
- Planted or real: real, in a test.

### 2026-12-26 · Step 8.7 · A test killed the server after 150 replies, sometimes before the flush had failed
- Symptom: `PowerLossRestartTest.aFailedSyncAfterARenameThenAPowerFailure` failed once on unchanged code: 2 starts of 3 had ended after the failed sync, not 3.
- How found: the baseline of `scripts/planted.sh`, with three test runs side by side. The bugs of that part were not tried, so the whole run did not count.
- Minimal reproduction: the same run with 80 commands and a kill after 70 replies, instead of 160 and 150. The failure is then missing in about 1 of 15 runs. With 160 it did not come back in several thousand runs, but the replies before the first error came close to the end of the load.
- Root cause: the sync fails on the thread that flushes, and the test only counted replies. If the flush came late, the server was killed before the failure, or before a client heard of it.
- Fix: the clients go on until one of them hears of the failure, and the kill comes 10 replies later. `aKillAfterARenameThenAPowerFailure` relied on a flush within 160 commands in the same way. Its clients now go on until there is a table. A first version wrote four times as much instead; on a busy machine that took longer than the test's 60 s, because each power failure had more to check.
- Regression test: both tests, and M10R.
- Planted or real: real, in a test.

### 2026-12-27 · Step 8.7 · M5 was missed: its test tried so many crash states that it never came to its check
- Symptom: `scripts/planted.sh` reported M5 (a table is not synced before the manifest names it) as missed. `FlushScenariosTest.aPowerFailureAtEveryStepStarts` failed on its limit of 60 s, not on its own check.
- How found: the full planted run on f6f2a61, 172 of 173.
- Minimal reproduction: plant M5 and run only that test, on a quiet machine. It reaches the limit there too.
- Root cause: the test tries every state that a power failure can leave, and looks at the result at the end. With M5 no table is ever synced, so each new one multiplies the states. The first refused starts were found at once, but never reported.
- Fix: the test stops trying states when it has kept five refused starts, because then it fails in any case. On correct code there are none, so it tries every state as before. With M5 it now fails on its own check after about 1 s. The time limit is unchanged.
- Regression test: M5.
- Planted or real: real, in a test. M5 itself is planted.

### 2026-12-27 · Step 8.7 · A heap measurement counted the closed server of the test before it
- Symptom: `PendingWriteChargeTest.anMsetHoldsAtMostItsCharge` failed once on unchanged code: "the measurement saw the writes: -10134704 bytes for 20".
- How found: the baseline of `scripts/planted.sh` on 1ef5d28, with three test runs side by side. The 57 bugs of that part were not tried, so the whole run did not count.
- Minimal reproduction: run `aPushOfManyElementsHoldsAtMostItsCharge` and then this test, again and again, in 3 JVMs next to 16 busy processes on 8 cores. 23 of 184 pairs failed with this message, on both connection layers. On a quiet machine there was none.
- Root cause: the test compares the live heap before and after its writes. The first reading was about 33 MB too high, which is what the writes of the test before it hold. That server was closed and its threads were joined. But `Thread.join` returns a moment before the JVM drops its own reference to the ended thread, and the thread still refers to its task, and so to the server. Heap dumps at that moment showed the four ended threads of the closed server and, through them, its million list elements. On a busy machine the moment lasted up to 143 ms.
- Fix: before the first reading, the test waits until every closed test server has been collected (`TestServer.liveHeapWithoutClosedServers`). `HashCommandsTest.aHugeHgetallIsStreamed` and `MgetCommandsTest.aReplyAboveTwoGiBIsStreamed` take their first reading the same way now. There a reading that is too high could not fail the test, but could hide growth.
- Regression test: the three tests. With the fix, 0 of 178 pairs failed under the same load.
- Planted or real: real, in a test. The server itself was right.

### 2026-12-27 · Step 8.8 · The crash harness can blame the tables for its own guess
- Symptom: `CrashHarnessTest`'s cycles on LazyFS failed once on unchanged server code at `everysec`: "the tables alone are not the state after the writes up to seq 558: b is absent and must be @1798404128250=100.194".
- How found: the first short run of `scripts/lazyfs.sh` with tables, cycle 3 of seed 7751090793049940839. The full run after it (2 x 100 cycles) did not meet it.
- Minimal reproduction: a string `b`; a kill that leaves two commands of different clients without a reply, `PEXPIRE b 95` and `DEL b b`, of which the second was written; and a restart after more than 95 ms. `CrashHistoryTest.theLogsRecordChoosesBetweenTwoCommandsThatBothFit` has it by hand.
- Root cause: in the harness, not in the server. After the restart `b` is absent in both cases, so both commands explain what is read, and `CrashHistory.explain` takes the first way that fits: the `PEXPIRE`. The record at seq 558 in the log is the `DEL`, and the table rightly has a delete marker for it. One cycle later R8 compares the tables with the wrong guess. The same can happen without LazyFS, in `scripts/crash.sh` and in CI.
- Fix (step 8.9): each record of the log must be exactly the one that the command given its seq makes (`ExpectedRecord`, worked out from the client's command and the checker's own states, not by the server's code). So the record chooses among commands that clients sent, in an order they can have had. It never adds one: a record that none of them makes is a failure. Records of acknowledged writes are compared too.
- Regression test: the one above. `CrashHistoryTest.aRecordThatNoSentCommandMakesIsFound`, `aWrongValueInTheLogIsFound`, `theRecordsKeepAClientsOrder` and `theRecordsOfListsAndHashesMustFitExactly` show that the record cannot excuse a wrong server. So do the planted bugs W28 and W29. In one run of each, the harness before the fix missed W29 and found W28 only through later commands on the same key.
- Planted or real: real, in a test. The server was right.

### 2026-12-27 · Step 8.8 · On LazyFS every start was refused: "the disk has 0"
- Symptom: in the first run of the server on LazyFS each start after a kill ended with "the start needs 614 bytes to rewrite the last log file, and the disk has 0".
- How found: the first run of `scripts/lazyfs.sh` that got as far as the server.
- Minimal reproduction: mount LazyFS 0.3.1 and run `stat -f` on it: 0 blocks in total, 0 available.
- Root cause: LazyFS does not implement `statfs`, so the system reports a volume of size 0. The server refuses to start on a full disk, as it should.
- Fix: only in the harness: `RealDiskLogs` takes the free space of the harness's own disk if the volume says that its total size is 0. The server is unchanged: on a file system without `statfs` it does not start again after its first run.
- Regression test: `scripts/lazyfs.sh`.
- Planted or real: real (a surprise, not a bug).

### 2026-12-27 · Step 8.8 · The image for LazyFS could not be built any more
- Symptom: `docker build` failed with "404 Not Found" for packages such as `git` and `perl`.
- How found: the first build of the image. The script was written in step 7.4 without Docker.
- Minimal reproduction: `apt-get update` and `apt-get install git` in the Debian 11 base image that the Dockerfile names.
- Root cause: Debian 11 is out of support. Its mirror still has the lists of its security updates, but no longer all files in them. The base image was fixed by its digest, the packages were not fixed at all.
- Fix: the packages come from snapshot.debian.org as of 2026-08-01.
- Regression test: none; the image is built only by hand.
- Planted or real: real, in a script.

### 2026-12-27 · Step 8.9 · `compat.sh` failed on a slow machine: a reply took longer than it waits
- Symptom: at `always` the case `hash-of-100000-fields` was "UNLISTED" on the event loop, twice: Strata's answer was empty and the connection open.
- How found: the closing runs, beside `power-loss.sh` and `crash.sh`.
- Minimal reproduction: start a server on a loaded machine in Low Power Mode and send one `HSET` of 100,000 fields. The reply comes after about 300 to 540 ms on a new server.
- Root cause: the tool takes 300 ms without a byte for the end of an answer. The server was only slow: it runs the same code as in step 8.7, and both builds took the same time side by side. The Mac was in Low Power Mode, and the runs beside it were too many.
- Fix: none in the tool. The same command passed later with less beside it. Such runs belong on a quiet machine without Low Power Mode.
- Regression test: none.
- Planted or real: real, in how the tool was run. The server was right.
