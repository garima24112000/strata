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
- Fix commit: 113d540 (jqwik pinned to 1.9.3, reason in the version catalog and decision log).
- Regression test: none; the pin and its comment in `gradle/libs.versions.toml` guard it.
- Planted or real: real (a surprise, not a bug).

### 2026-12-16 · Step 1.1 · ci.sh could remove the worktree while Gradle was still running in it
- Symptom: on an interrupted `scripts/ci.sh` run, the test JVM was in a different process group
  from the one the script stops. The worktree was removed after the script stopped its own group,
  without waiting for that JVM. In the two runs observed, the processes exited on their own within
  a second, so nothing visible went wrong; the bug is the race.
- How found: the step 1.1 interrupt proof. `ps -axo pid,pgid,command` taken just before SIGINT
  showed the test JVM in process group 93320, while the build's group was 93288.
- Minimal reproduction: run `scripts/ci.sh` at commit 6c58f61, send SIGINT while `:protocol:test`
  runs, and compare the process groups of the Gradle client and the test JVM.
- Root cause: with `--no-daemon`, Gradle 9.9.4 forks a single-use daemon ("To honour the JVM
  settings for this build a single-use Daemon process will be forked"), which runs in its own
  process group. Killing the build's group stops only the client; the daemon and its test JVM stop
  later, by themselves, when they notice the client has gone.
- Fix commit: f526e2a (before removing the worktree, wait for every process that has a file or
  working directory inside it, found with `lsof +D`, then TERM and KILL any that stay).
- Regression test: the interrupt proof, rerun on f526e2a: the script printed "waiting for
  processes still using the worktree: 94936 95489", then "have exited", then removed the worktree.
  It is a manual check, not an automated test; nothing reruns it automatically.
- Planted or real: real.
- Related note: a background job started by a non-interactive shell ignores SIGINT, and bash
  cannot trap a signal that was ignored when it started. So `scripts/ci.sh &` from another script
  cannot be stopped with SIGINT; use SIGTERM, which is handled the same way. Interactive Ctrl-C
  works.
