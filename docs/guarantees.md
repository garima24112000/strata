# Guarantees

Purpose: what Strata guarantees after each failure type, and the test that checks each guarantee.

Anything not listed here is not claimed. The level is set with `--durability`: `always` (the default) or `everysec`. With `none` nothing is saved, and nothing below
holds. The design behind each entry is [ADR-004](adr/004-write-ahead-log.md).

### Process crash (`kill -9`)

- **What holds:** under `always` and `everysec`, every write a client got a success for is there after a restart. The state is the one after all writes up to some point in
  their order: no write is missing in the middle. An `MSET` is there completely or not at all.
- **Conditions and limits:** the log directory is intact. Under `everysec`, no sync failure was reported before the crash (next entry).
- **How it is tested:**
  - [CrashHarnessTest](../server/src/test/java/io/github/garima24112000/strata/server/CrashHarnessTest.java)`.everyAcknowledgedWriteSurvivesAKill`: a server process is killed again and again while 8 clients write; every reply, and
    everything read after the restart, must fit one order of the writes. At both levels, in every CI run, and with many more kills by `scripts/crash.sh`.
  - `CrashHarnessTest.theInstalledServerKeepsAcknowledgedWrites`: the same promise for the server as it is installed.
  - [RecoveryTest](../engine/src/test/java/io/github/garima24112000/strata/engine/RecoveryTest.java)`.aLogCutAnywhereInsideAnMsetLeavesNoneOfIt`: a log cut at every byte of an `MSET`.

### A failed write or sync of the log

- **What holds under `always`:** a write is acknowledged only after its log record has been written and synced to disk. If writing or syncing the record of the write at seq F
  fails, that write and every later write receive an error saying their outcome is unknown, every reply that depended on any of them is an error, no client receives a value
  written at or after F, and the server accepts no writes until it is restarted. Writes before F are not affected.
- **What holds under `everysec`:** a write is acknowledged, and other clients can read its value, once its log record has been written to the operating system; the record is synced
  to disk later. If writing the record of the write at seq F fails, the same holds as under `always`. If a later sync fails, writes not yet written receive the outcome-unknown
  error and the server accepts no writes until it is restarted.
- **Conditions and limits:** under `everysec`, after a failed sync, writes already acknowledged stay readable until the restart, but up to 32 MiB of their log records may be missing after
  it, even if only the process restarted. Clients may therefore have read values that are missing after the restart.
- **How it is tested:** with failures injected below the log, not with a real broken disk.
  - [LogFailureEndToEndTest](../server/src/test/java/io/github/garima24112000/strata/server/LogFailureEndToEndTest.java): over sockets, on both connection layers, a failed write and a failed sync at each level: `aFailedSync`, `aFailedWrite`,
    `aFailedSyncUnderEverysec`, `aFailedWriteUnderEverysec`.
  - [LogFailureTest](../engine/src/test/java/io/github/garima24112000/strata/engine/LogFailureTest.java): `theFirstFailureOfAnyCallIsFinal`, `aFailedSyncIsNeverRetried`, `aFailedSyncUnderEverysecStopsTheNode`.
  - [LogStageTest](../engine/src/test/java/io/github/garima24112000/strata/engine/LogStageTest.java)`.underAlwaysNothingIsReportedBeforeItsSync`.

### A stalled disk under `everysec`

- **What holds:** at most 32 MiB of acknowledged log records are not synced at any time.
- **Conditions and limits:** there is **no** limit in time: writes that were already acknowledged keep waiting for their sync as long as the disk stands still. The server warns when the oldest has
  waited 2 s, and acknowledges no new write from 10 s on until the disk has caught up.
- **How it is tested:** with a test disk that stops.
  - [EverysecLimitTest](../engine/src/test/java/io/github/garima24112000/strata/engine/EverysecLimitTest.java): `unsyncedBytesNeverExceedTheLimitOnAStalledDisk`, `newWritesStopAtTStop`, `theAlertComesAtTWarnComesAgainAndEnds`.
  - [StalledDiskTest](../server/src/test/java/io/github/garima24112000/strata/server/StalledDiskTest.java): the same over sockets, with the production limits, on both connection layers.

### A torn or damaged log

- **What holds:** a last write that was interrupted is cut at the next start, and the server's log says so. Damage to records that are known to have been synced stops the start: the server names the
  file and the place, changes nothing, and skips nothing.
- **Conditions and limits:** damage to the very last batch looks like an interrupted write, and is cut like one.
- **How it is tested:**
  - [RecoveryTest](../storage/src/test/java/io/github/garima24112000/strata/storage/RecoveryTest.java) (storage): `aTornEndIsCutAndReported`, `damageInAnEarlierFileStopsTheStart`, `damageBelowTheSyncedPointStopsTheStart`.
  - [LogProperties](../storage/src/test/java/io/github/garima24112000/strata/storage/LogProperties.java)`.aDamagedLogNeverGivesAWrongRecord`: random damage.

## Not claimed

- **A power failure or a crash of the operating system.** `always` syncs before it answers, but no test has simulated a power loss yet. Section 7 does.
- **Anything on Linux.** Nothing has been run there.
- **Network volumes.** The server refuses the known ones.
- **Drives that ignore a request to flush their cache.**
- **A limit on memory.** All data is in memory. If it does not fit, the process ends.

## Entry template

```
### <failure type>
- What holds:
- Conditions and limits:
- How it is tested: <link to test>
```
