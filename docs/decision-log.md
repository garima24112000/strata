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
| How lists and hashes are stored in the LSM engine. | Step 5.1 |
| What eviction means for data already in SSTables. | Step 12.1 |
| How commit gating is tested before the WAL exists. | Step 2.1 |
| The plan's Day 15 asks for one profiled optimization; its completion checklist asks for three. Which applies. | Step 15.2 |
| What to cut if sections overrun. | End of Section 5 |
| Under `everysec`, replies are sent before fsync, so a later fsync failure can affect values clients have already seen. What "no client sees a value whose write later fails" means for each durability level (ADR-003; B1, B2). | Step 2.1 |
| The per-connection limit on unanswered commands (replies held back until commit). Capping the output buffer does not bound them (ADR-008, section 11; ADR-002, ADR-003). | Step 2.1 |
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
  section has one branch, one build log and one PR.
- Why: each plan day already has its own tasks and "done when" checks, so a section has a clear scope
  and a clear gate.
- Alternatives considered: one section per week; one section per milestone or cut line.

### 2026-12-15 · Step 0.2 · Sections close on passing gates, not on dates
- Decision: a section is finished when its "done when" checks pass and the PR is merged after a
  manual test, not when its calendar day ends.
- Why: the gates are the evidence; closing on a date would allow unfinished work to be counted as done.
- Alternatives considered: time-box each section to its calendar day and carry leftovers forward.

### 2026-12-16 · Step 0.3 · Commits use the GitHub noreply address; history rewritten once
- Decision: every commit is authored with the owner's GitHub noreply address. The author address
  on all existing commits was rewritten once, and the GitHub repository was recreated, during
  setup and before anyone else used the repository. Commit hashes in the build log were updated
  to match.
- Why: keep a personal address out of a public history. Rewriting was safe only because no one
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
