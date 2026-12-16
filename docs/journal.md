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
