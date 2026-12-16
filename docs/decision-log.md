# Decision log

Purpose: small decisions and changes of direction that do not need an ADR.

## Entry template

```
### YYYY-MM-DD · Step N.M · <decision in a few words>
- Decision:
- Why:
- Alternatives considered:
```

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
