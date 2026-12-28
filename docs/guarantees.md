# Guarantees

Purpose: what Strata guarantees after each failure type, and the test that checks each guarantee.

Anything not listed here is not claimed. The level is set with `--durability`: `always` (the default) or `everysec`. With `none` nothing is saved, and nothing below
holds. The design behind each entry is [ADR-004](adr/004-write-ahead-log.md); for a power failure, and for how histories are checked, [ADR-005](adr/005-power-loss-history-checker.md).

### Process crash (`kill -9`)

- **What holds:** under `always` and `everysec`, every write a client got a success for is there after a restart. The state is the one after all writes up to some point in
  their order: no write is missing in the middle. An `MSET` is there completely or not at all.
- **Conditions and limits:** the log directory is intact. Under `everysec`, no sync failure was reported before the crash (next entry).
- **How it is tested:**
  - [CrashHarnessTest](../server/src/test/java/io/github/garima24112000/strata/server/CrashHarnessTest.java)`.everyAcknowledgedWriteSurvivesAKill`: a server process is killed again and again while 8 clients write; every reply, and
    everything read after the restart, must fit one order of the writes. At both levels, in every CI run, and with many more kills by `scripts/crash.sh`.
    Most of these servers write tables and delete log files all the time; after each kill the tables are also checked without the log.
  - `CrashHarnessTest.theInstalledServerKeepsAcknowledgedWrites`: the same promise for the server as it is installed.
  - [RecoveryTest](../engine/src/test/java/io/github/garima24112000/strata/engine/RecoveryTest.java)`.aLogCutAnywhereInsideAnMsetLeavesNoneOfIt`: a log cut at every byte of an `MSET`.
  - [PowerLossRestartTest](../server/src/test/java/io/github/garima24112000/strata/server/PowerLossRestartTest.java)`.whatFollowsARestartIsSafe`: a process crash, a restart, and then a simulated power failure.

### Power failure or crash of the operating system, `always`

- **What holds:** if the disk honours fsync, every write a client got a success for is there after the restart, and so is every value a client was shown. The state is the one after all writes up to some
  point in their order. An `MSET` is there completely or not at all.
- **Conditions and limits:** macOS and a local APFS volume. The drive does what it says when it is asked to flush its cache. A write that is cut off does not change synced bytes next to it.
- **How it is tested:** simulated. The real server runs on a simulated disk; the power fails between any two changes of that disk, and the states this can leave are checked, all of them or a sample, against what each client had been told.
  The power of a real machine was never cut.
  - [PowerLossTest](../server/src/test/java/io/github/garima24112000/strata/server/PowerLossTest.java): `nothingAcknowledgedIsLostUnderAlways`, `nothingAnyoneSawIsLostUnderAlways`, `theRecoveredStateIsAPrefix`, `anMsetIsThereCompletelyOrNotAtAll`.
    On both connection layers, in every CI run, and with many more runs by `scripts/power-loss.sh`.
  - Most of these runs write tables and delete log files all the time, with small memtables and log files; some have the server's own sizes, and write no table. The states include torn sectors in the log, in tables and in the
    manifest, and blocks of deleted files that show up again. `PowerLossTest.theTablesAloneAreTheWritesUpToK`: the tables, read without the log, hold exactly the writes up to the point from which the log is still there.
    **Not run:** a power failure during a flush of a memtable of the server's own size, 64 MiB.
  - `PowerLossRestartTest`: `whatFollowsARestartIsSafe`, `aFailedSyncThenARestartThenAPowerFailure`: several starts, with process crashes, power failures and a failed sync between them.
  - LazyFS, a file system for Linux that forgets what was not synced, as a second opinion: `scripts/lazyfs.sh`, by hand, last run in step 8.9. The real server with 8 clients, most of the time with small memtables and log files so that it writes
    tables and deletes log files; `kill -9`, LazyFS drops all unsynced data, a restart, and the history checker. In two runs no acknowledged write was missing after 200 of 200 such kills, nor after 40 of 40 with one torn write of the log. With the sync of
    the log or of a table taken out, the same run fails. **What it cannot show:**
    - It drops unsynced data at the level of files: all that was not synced goes, and nothing else. It does not tear sectors; the torn writes are one log write in three parts, never a table or a manifest.
    - It never loses a name: creating, renaming and deleting reach the disk below at once. So the syncs of the directory are tested only on the simulated disk.
    - Only 2 of these 200 kills, and 1 of 200 at `everysec`, hit a table or a manifest that was not synced yet. The sync of the manifest was not taken out there; the simulated disk covers it.
    - It ran on Linux in a container, not on macOS and APFS. It says nothing about a real drive.

### Power failure or crash of the operating system, `everysec`

- **What holds:** if the disk honours fsync, the state is again the one after all writes up to some point in their order, but acknowledged writes at the end can be missing: at most 32 MiB of log records.
- **Conditions and limits:** as under `always`. There is **no** limit in time. Clients may have read values that are missing afterwards.
- **How it is tested:** simulated, as under `always`; and on LazyFS with the same limits: 200 of 200 kills, and 40 of 40 with a torn write, were explained. Acknowledged writes were missing at the end, as allowed, at most 24,565 bytes of log at once.
  - `PowerLossTest`: `everysecLosesAtMostB` with a small limit, `everysecLosesAtMostTheRealB` with 32 MiB, `theRecoveredStateIsAPrefix`, `anMsetIsThereCompletelyOrNotAtAll`.
  - `PowerLossRestartTest`, as above.

### The start after a power failure

- **What holds:** if the disk honours fsync, the server starts by itself. A last write that was interrupted is cut and reported, also if the disk left garbage or blocks of deleted log files in its place.
- **Conditions and limits:** as under `always`.
- **How it is tested:** simulated.
  - `PowerLossTest.aStartNeverRefusesAfterAPowerFailure`.
  - [PowerLossScenariosTest](../storage/src/test/java/io/github/garima24112000/strata/storage/PowerLossScenariosTest.java): `tornSectors`, `oldRecordsInFreedBlocksAreNeverTakenForNewOnes`, `theRewritingAtAStart`, and others.
  - [RecoveryTest](../storage/src/test/java/io/github/garima24112000/strata/storage/RecoveryTest.java) (storage)`.aTornEndIsCutAndReported`.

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

- **A quick start.** A start reads every table before the server answers. With tables up to the default limit of 8 GiB that took up to 77 s ([results log](../results/results-log.md), 2026-12-27).
- **File systems that do not say how much room they have.** LazyFS reports a disk of size 0. On such a file system a new server runs, but it refuses every later start: "the disk has 0". A start needs room to rewrite the last log file and
  cannot tell this from a full disk. Nothing is lost: the files stay as they are, and can be moved to another disk. The runs on LazyFS give the server the free space of another disk instead.
- **Room on the disk.** Until tables are merged (Section 11), old versions of a key are never removed from them. So a server that keeps overwriting the same keys reaches `--max-disk-bytes` and becomes read-only, however little live data it has.
  Reads go on, and nothing acknowledged is lost. A restart helps only if it can turn log files into a smaller table ([ADR-011](adr/011-flush-manifest-checkpoint.md), section 9). A higher limit helps.
- **Anything on Linux.** Only the runs on LazyFS were made there, in a container.
- **Network volumes.** The server refuses the known ones.
- **Drives that ignore a request to flush their cache.**
- **Damage by the drive itself,** also to synced bytes beside a write that was cut off.
- **A limit in time under `everysec`.**
- **A limit on memory.** All data is in memory. If it does not fit, the process ends.

## Entry template

```
### <failure type>
- What holds:
- Conditions and limits:
- How it is tested: <link to test>
```
