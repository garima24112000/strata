# Engineering rules

How work on Strata is done and checked. These rules apply to every change.

## Definition of done

A change is done when it has:

- tests at the right layer;
- crash points and error injection for any new persistence step;
- the history checker still passing;
- an ADR if a design decision changed;
- a row in the [results log](../results/results-log.md) if it produced a number;
- [guarantees.md](guarantees.md) and the [journal](journal.md) updated where relevant.

## Tests

- Every behaviour change has tests at the right layer.
- A test is never weakened, skipped, disabled or deleted to make the build pass. A test that looks
  wrong is raised and discussed, not edited away.
- Nothing is reported as passing unless it was run on that commit, and the real output is kept.

## Planted bugs

To prove that the tests catch what they claim to catch, bugs are sometimes planted on purpose:
one commit adds the bug, CI is shown failing on it, and the next commit reverts it. The commit
subject says "PLANTED", and the [journal](journal.md) entry is marked "planted". Planted bugs are
never counted as real bugs.

## Design decisions

- A new format, protocol or concurrency rule gets a design note before any code. It states the
  invariants, the ordering and the failure cases, and it goes in an
  [architecture decision record](adr/README.md) (ADR) before the implementation is committed.
- ADRs are written with the status "Proposed". One moves to "Accepted" only when the maintainer
  accepts it explicitly; its status then changes in the ADR and in the index together.
- When sources disagree, accepted ADRs take precedence over the project plan (which is private).
  Conflicts are pointed out, not settled silently.
- Smaller decisions and changes of direction go in the [decision log](decision-log.md) in the same
  step. Open questions are listed there with the step that must settle them.
- Backlog issues are named B1 to B8, because GitHub issue numbers differ.

## Which document to update, and when

| Document | Update when |
|---|---|
| [ADRs](adr/README.md) | A design decision in an ADR's scope is made or changes. Use [the template](adr/template.md) and update the index. |
| [Decision log](decision-log.md) | A small decision or a change of direction that does not need an ADR. Same step. |
| [Journal](journal.md) | A bug or surprise is found, planted or real. Same day, with a minimal reproduction. |
| [Guarantees](guarantees.md) | Only when a claim is backed by a passing test, and the claim links to that test. |
| [Compatibility](compatibility.md) | A command's support or behaviour changes. |
| [Results log](../results/results-log.md) | Any run produces a number. No number goes anywhere else without a row there. |
| [README](../README.md) | The section status changes, or a document is added that readers need. No performance or durability claims unless they are in guarantees.md or the results log. |

## CI

- GitHub Actions is not used, now or later: no workflow files and no hosted CI. CI is
  `scripts/ci.sh`. It builds and tests exactly the HEAD commit in a temporary git worktree and
  needs no GitHub access. See the [decision log](decision-log.md) for why, and for its limits.
- `scripts/ci.sh --publish` also posts the commit status "local-ci", which the main branch
  requires. Every step ends with it, after the step's last commit is pushed.

## Git

- Work is split into sections; each section has one branch, `section-NN-<short-name>` (for example
  `section-00-setup`), and one pull request, titled `Section N: <name>`. Section 0 is setup.
- Commits are small. Every commit message starts with the step number, for example
  `0.2: add docs skeleton`.
- Nothing is pushed to main directly. Pull requests are merged by the maintainer, after a manual
  test.
- The project plan and other private notes live in `private/`, which is ignored and never
  committed (`git ls-files private` must print nothing).
