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
