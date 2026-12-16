# Strata

Strata is a key-value store being built in Java 21. It is intended to speak RESP2 for a documented
subset of Redis commands, store data with its own LSM-tree engine, and replicate with defined
acknowledgements. Each guarantee will be stated per failure type and checked against recorded
client histories.

## Status

Section 1, protocol parser, in progress. The Gradle build, its eight modules and the local CI
script exist; the modules are still empty and the only tests are two temporary ones that prove the
test engines run. Nothing is claimed about performance, durability or compatibility.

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
prints the tests run per engine (JUnit Jupiter and jqwik) and exits non-zero on any failure or if
no tests ran. The full log and test reports are kept in `build/ci/<commit>/`. It needs no GitHub
access. `scripts/ci.sh --publish` also posts the result as the commit status "local-ci", which the
main branch requires; those results come from the maintainer's machine, so they are
self-reported (see the [decision log](docs/decision-log.md)).

## Documents

- [Guarantees](docs/guarantees.md): what holds after each failure type
- [Compatibility](docs/compatibility.md): supported command subset
- [Architecture decision records](docs/adr/README.md)
- [Decision log](docs/decision-log.md): smaller decisions and changes of direction
- [Engineering failure journal](docs/journal.md): bugs and surprises
- Build logs, one report per step: [Section 0](docs/build-log/section-00.md), [Section 1](docs/build-log/section-01.md)
- [Results log](results/results-log.md): every measured number
