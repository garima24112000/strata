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
