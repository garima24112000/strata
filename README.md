# Strata

Strata is a key-value store being built in Java 21. It is intended to speak RESP2 for a documented
subset of Redis commands, store data with its own LSM-tree engine, and replicate with defined
acknowledgements. Each guarantee will be stated per failure type and checked against recorded
client histories.

## Status

Section 0, setup. No application code exists yet, and nothing is claimed about performance,
durability or compatibility.

## Documents

- [Guarantees](docs/guarantees.md): what holds after each failure type
- [Compatibility](docs/compatibility.md): supported command subset
- [Architecture decision records](docs/adr/README.md)
- [Decision log](docs/decision-log.md): smaller decisions and changes of direction
- [Engineering failure journal](docs/journal.md): bugs and surprises
- [Build log](docs/build-log/section-00.md): one report per step
- [Results log](results/results-log.md): every measured number
