# Compatibility

Purpose: the RESP2 command subset Strata supports, how each command differs from Redis, and the test for each.

A command is supported only when it is listed here with a passing test. Behaviour described as
Redis's below was compared with redis-server 8.12.2 by [scripts/compat.sh](#checked-against-redis-server-scriptscompatsh)
unless it says otherwise; "unverified" marks what was not checked. Writes are
kept in Strata's own log ([ADR-004](adr/004-write-ahead-log.md)), not in Redis's RDB or AOF format; it cannot read theirs. `--durability always` and `everysec` answer at the same points as Redis's
`appendfsync always` and `everysec`, but Strata's default is `always`. What each level keeps after a crash of the process and after a power failure is in [guarantees](guarantees.md).
When a write or sync fails, Strata stops accepting writes at both levels; there is no `CONFIG` to change the level while it runs.

## Commands

One row per command. [CompatibilityMatrixTest](../server/src/test/java/io/github/garima24112000/strata/server/CompatibilityMatrixTest.java)
fails if a command Strata knows has no row, a row names a command it does not know, a named case or test does
not exist (or a case does not send the command), or a client column is empty. Names are case-insensitive.

- **Compat cases:** compared with a real Redis by [scripts/compat.sh](#checked-against-redis-server-scriptscompatsh).
- **Jedis:** Jedis 7.5.3, in [JedisSuiteTest](../server/src/test/java/io/github/garima24112000/strata/server/JedisSuiteTest.java), most of it ported from Jedis's own tests.
- **redis-py:** redis-py 8.2.1, in [compat/redis-py/suite](../compat/redis-py/suite) ([below](#client-libraries-scriptsclientssh)).
- **Strata's tests:** run over real sockets, on both connection layers, where they are in `server`.

| Command | Status | Differences from Redis | Compat cases | Jedis | redis-py | Strata's tests |
|---|---|---|---|---|---|---|
| `PING [message]` | Supported | none known | `ping`, `ping-message`, `arity-ping`, `inline-ping` | `JedisSuiteTest.ping`, `JedisSuiteTest.pingWithMessage` | `test_connection.py::test_ping` | [CommandsTest.pingEchoAndQuit](../server/src/test/java/io/github/garima24112000/strata/server/CommandsTest.java) |
| `ECHO message` | Supported | none known | `echo`, `echo-empty`, `arity-echo` | `JedisSuiteTest.echo` | `test_connection.py::test_echo` | [CommandsTest.pingEchoAndQuit](../server/src/test/java/io/github/garima24112000/strata/server/CommandsTest.java) |
| `GET key` | Supported | The reply waits until the value it read is committed (ADR-003); a read that depended on a write whose commit failed gets `-UNCERTAIN` | `set-get`, `get-missing`, `arity-get`, `get-keeps-ttl` | `JedisSuiteTest.setAndGet` | `test_strings.py::test_set_and_get`, `test_strings.py::test_binary_and_large_values` | [CommandsTest.setGetDelExistsAnyCase](../server/src/test/java/io/github/garima24112000/strata/server/CommandsTest.java), [WorkedTimelinesSocketTest](../server/src/test/java/io/github/garima24112000/strata/server/WorkedTimelinesSocketTest.java) |
| `SET key value [NX \| XX] [EX s \| PX ms]` | Partial | Options as in Redis: any order, any case, a repeated option accepted (the last time wins), the same order of checks and the same errors. `KEEPTTL`, `GET`, `EXAT` and `PXAT` are refused by name after Redis's own syntax checks: `-ERR SET option KEEPTTL is not supported` (listed: `set-keepttl`, `set-get-option`, `set-exat-pxat`). `IFEQ`, `IFNE`, `IFDEQ` and `IFDNE` are `-ERR syntax error` (listed: `set-ifeq`). A plain `SET` and `SET ... XX` clear an existing TTL, as in Redis. `NX` or `XX` not met: nil, and not a write (no seq; ADR-009, section 2c). The reply waits for the commit; a failed commit gives `-UNCERTAIN`, and writes after it `-READONLY` | `set-get`, `set-overwrite`, `set-ex`, `set-nx`, `set-options-any-order-any-case`, `set-repeated-options`, `set-syntax-errors`, `set-not-an-integer`, `set-invalid-expire-time`, `set-keepttl`, `set-get-option`, `set-exat-pxat`, `set-ifeq` | `JedisSuiteTest.setAndGet`, `JedisSuiteTest.setNxExAndGet` | `test_strings.py::test_set_nx_and_xx`, `test_strings.py::test_set_options_strata_refuses`, `test_expiry.py::test_set_with_a_time` | [SetOptionsTest](../engine/src/test/java/io/github/garima24112000/strata/engine/SetOptionsTest.java), [ExpiryCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/ExpiryCommandsTest.java), [WorkedTimelinesSocketTest](../server/src/test/java/io/github/garima24112000/strata/server/WorkedTimelinesSocketTest.java) |
| `EXPIRE key seconds` | Partial | As in Redis: `:1` for a live key, `:0` for an absent one (not a write); a time at or before now deletes the key; the same range and integer errors in the same order. The options `NX`, `XX`, `GT`, `LT` are refused by name: `-ERR EXPIRE option NX is not supported` (listed: `expire-nx-xx-gt-lt`) | `expire-live-and-absent`, `expire-replaces-ttl`, `expire-zero-or-negative-deletes`, `expire-errors`, `expire-nx-xx-gt-lt` | `JedisSuiteTest.expire` | `test_expiry.py::test_expire_and_ttl`, `test_expiry.py::test_a_time_in_the_past_deletes_the_key`, `test_expiry.py::test_expire_options_are_refused` | [ExpireTest](../engine/src/test/java/io/github/garima24112000/strata/engine/ExpireTest.java), [ExpiryCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/ExpiryCommandsTest.java) |
| `PEXPIRE key ms` | Partial | As `EXPIRE`, in milliseconds | `expire-live-and-absent`, `expire-most-negative-accepted`, `expire-errors`, `expire-nx-xx-gt-lt` | `JedisSuiteTest.pexpire` | `test_expiry.py::test_pexpire_and_pttl` | [ExpireTest](../engine/src/test/java/io/github/garima24112000/strata/engine/ExpireTest.java), [ExpiryCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/ExpiryCommandsTest.java) |
| `TTL key` | Supported | `-2` absent or expired, `-1` no expiry; rounds to the nearest second, half up, as Redis does | `set-ex-then-ttl`, `set-px-then-ttl-rounds`, `ttl-absent-and-no-expiry` | `JedisSuiteTest.ttl` | `test_expiry.py::test_expire_and_ttl` | [TtlTest](../engine/src/test/java/io/github/garima24112000/strata/engine/TtlTest.java), [ExpiryCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/ExpiryCommandsTest.java) |
| `PTTL key` | Supported | As `TTL`, but the milliseconds left (0 in a key's last millisecond); compared by range | `set-px-then-pttl`, `ttl-absent-and-no-expiry` | `JedisSuiteTest.pttl` | `test_expiry.py::test_pexpire_and_pttl` | [TtlTest](../engine/src/test/java/io/github/garima24112000/strata/engine/TtlTest.java), [ExpiryCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/ExpiryCommandsTest.java) |
| `PERSIST key` | Supported | `:1` if the key is live with an expiry, else `:0` (not a write) | `persist` | `JedisSuiteTest.persist` | `test_expiry.py::test_persist` | [PersistTest](../engine/src/test/java/io/github/garima24112000/strata/engine/PersistTest.java), [ExpiryCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/ExpiryCommandsTest.java) |
| `DEL key [key ...]` | Supported | A key named twice is deleted once, as in Redis. A `DEL` that deletes nothing is not a write (no seq; ADR-003) | `del-several`, `del-repeated-key`, `del-and-exists-on-lists`, `arity-del-exists` | `JedisSuiteTest.del` | `test_strings.py::test_del` | [CommandsTest.setGetDelExistsAnyCase](../server/src/test/java/io/github/garima24112000/strata/server/CommandsTest.java) |
| `EXISTS key [key ...]` | Supported | A key named twice counts twice, as in Redis | `exists-repeated`, `del-and-exists-on-lists`, `arity-del-exists` | `JedisSuiteTest.exists`, `JedisSuiteTest.existsMany` | `test_strings.py::test_exists` | [CommandsTest.setGetDelExistsAnyCase](../server/src/test/java/io/github/garima24112000/strata/server/CommandsTest.java) |
| `INCR key` | Supported | As in Redis: an absent or expired key counts as 0 and the result has no expiry; an existing TTL is kept; the stored value and the increment must be canonical integers (no `+`, no leading zero, not `-0`, no spaces, within 64 bits), else `-ERR value is not an integer or out of range`; a result beyond 64 bits is `-ERR increment or decrement would overflow`; either error changes nothing. A failed counter is not a write (no seq) and its error waits for the commit of the value it read (ADR-009, section 2c) | `counter-absent-counts-from-zero`, `counter-reply-and-digits`, `counter-stored-value-not-an-integer`, `counter-overflow-at-both-ends`, `counter-keeps-ttl`, `counter-arity` | `JedisSuiteTest.incr`, `JedisSuiteTest.incrWrongValue`, `JedisSuiteTest.incrReallyLargeNumbers` | `test_strings.py::test_incr_and_decr`, `test_strings.py::test_counter_errors` | [CounterTest](../engine/src/test/java/io/github/garima24112000/strata/engine/CounterTest.java), [IntegerParsingTest](../engine/src/test/java/io/github/garima24112000/strata/engine/IntegerParsingTest.java), [CounterCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/CounterCommandsTest.java) |
| `DECR key` | Supported | As `INCR`. redis-py's `decr()` sends `DECRBY`, which Strata does not have | `counter-absent-counts-from-zero`, `counter-overflow-at-both-ends` | `JedisSuiteTest.decr`, `JedisSuiteTest.decrWrongValue` | `test_strings.py::test_incr_and_decr` | [CounterTest](../engine/src/test/java/io/github/garima24112000/strata/engine/CounterTest.java), [CounterCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/CounterCommandsTest.java) |
| `INCRBY key increment` | Supported | As `INCR` | `counter-increment-not-an-integer`, `counter-incrby-zero-by-most-negative`, `counter-overflow-at-both-ends` | `JedisSuiteTest.incrBy`, `JedisSuiteTest.incrByWrongValue`, `JedisSuiteTest.incrLargeNumbers` | `test_strings.py::test_incr_and_decr` | [CounterTest](../engine/src/test/java/io/github/garima24112000/strata/engine/CounterTest.java), [IntegerParsingTest](../engine/src/test/java/io/github/garima24112000/strata/engine/IntegerParsingTest.java), [CounterCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/CounterCommandsTest.java) |
| `MGET key [key ...]` | Supported | As in Redis: nil for an absent or expired key or one of another type, a key named twice appears twice; every key is read at one time. The reply waits for the commit of every value it read; if one of those commits fails, the whole reply is `-UNCERTAIN` (RESP2 cannot carry an error per element). Large replies: see below | `mget-values-and-nils`, `mget-repeated-key`, `mget-expired-key-is-nil`, `mget-arity`, `mget-binary-and-large`, `mget-two-thousand-keys` | `JedisSuiteTest.mget` | `test_strings.py::test_mset_and_mget` | [MgetTest](../engine/src/test/java/io/github/garima24112000/strata/engine/MgetTest.java), [MgetCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/MgetCommandsTest.java) |
| `MSET key value [key value ...]` | Supported | As in Redis: `+OK`; a key named twice takes its last value; an existing TTL is cleared; an odd number of arguments, or none, is `-ERR wrong number of arguments for 'mset' command`. One write: one seq, one commit record holding every key, one reply after that record commits, so no reader sees some of its keys new and others old, and a failed commit leaves every key old and gets `-UNCERTAIN` (as does any read that saw one of its keys). It always gets a seq, even if no value changes; after a failure it gets `-READONLY` (ADR-009, section 7) | `mset-sets-every-key`, `mset-repeated-key-takes-last`, `mset-arity`, `mset-clears-ttl`, `mset-binary-and-large`, `mset-two-thousand-pairs` | `JedisSuiteTest.mset` | `test_strings.py::test_mset_and_mget` | [MsetTest](../engine/src/test/java/io/github/garima24112000/strata/engine/MsetTest.java), [MsetConcurrentReadersTest](../engine/src/test/java/io/github/garima24112000/strata/engine/MsetConcurrentReadersTest.java), [MsetCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/MsetCommandsTest.java), [MsetConcurrentReadersSocketTest](../server/src/test/java/io/github/garima24112000/strata/server/MsetConcurrentReadersSocketTest.java) |
| `LPUSH key element [element ...]` | Supported | As in Redis: the new length; `LPUSH l a b` leaves `b` first; a new list has no expiry, an existing one keeps its own. One write whatever the number of elements: a failed commit leaves none of them (ADR-010) | `list-push-order-and-length`, `list-arity` | `JedisSuiteTest.lpush` | `test_lists.py::test_lpush_and_rpush` | [ListTest](../engine/src/test/java/io/github/garima24112000/strata/engine/ListTest.java), [ListVisibilityTest](../engine/src/test/java/io/github/garima24112000/strata/engine/ListVisibilityTest.java), [ListCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/ListCommandsTest.java) |
| `RPUSH key element [element ...]` | Supported | As `LPUSH`, at the other end | `list-push-order-and-length`, `list-ttl-kept-by-pushes-and-pops`, `list-created-again-has-no-ttl`, `list-of-100000-elements`, `list-binary-empty-and-large-elements` | `JedisSuiteTest.rpush` | `test_lists.py::test_lpush_and_rpush`, `test_lists.py::test_binary_elements` | [ListTest](../engine/src/test/java/io/github/garima24112000/strata/engine/ListTest.java), [ListVisibilityTest](../engine/src/test/java/io/github/garima24112000/strata/engine/ListVisibilityTest.java), [ListCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/ListCommandsTest.java) |
| `LPOP key [count]` | Supported | As in Redis: without a count one element or nil; with a count an array, the null array `*-1` for an absent key (also with count 0), and an empty array for count 0 on a list; a count that is negative or not an integer is `-ERR value is out of range, must be positive`, checked before the key. The pop that empties a list deletes the key. The elements are sent only after the pop is committed; if its commit fails the reply is `-UNCERTAIN`, without them (ADR-010, section 3) | `list-pop-without-count`, `list-pop-with-count`, `list-pop-absent-with-count`, `list-pop-count-errors`, `list-popped-and-pushed-again` | `JedisSuiteTest.lpop` | `test_lists.py::test_lpop` | [ListTest](../engine/src/test/java/io/github/garima24112000/strata/engine/ListTest.java), [ListVisibilityTest](../engine/src/test/java/io/github/garima24112000/strata/engine/ListVisibilityTest.java), [ListCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/ListCommandsTest.java) |
| `RPOP key [count]` | Supported | As `LPOP`, from the other end | `list-pop-without-count`, `list-pop-with-count`, `list-pop-absent-with-count`, `list-pop-count-errors`, `list-emptied-is-gone` | `JedisSuiteTest.rpop` | `test_lists.py::test_rpop` | [ListTest](../engine/src/test/java/io/github/garima24112000/strata/engine/ListTest.java), [ListVisibilityTest](../engine/src/test/java/io/github/garima24112000/strata/engine/ListVisibilityTest.java), [ListCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/ListCommandsTest.java) |
| `LRANGE key start stop` | Supported | As in Redis: both ends included, negative indexes from the end, out-of-range ends cut to the list, an empty array for an absent key; both indexes must be canonical integers, checked before the key. Long replies are streamed like `MGET`'s | `lrange-every-pair-of-indexes`, `lrange-not-an-integer`, `list-of-100000-elements` | `JedisSuiteTest.lrange` | `test_lists.py::test_lrange`, `test_lists.py::test_binary_elements` | [ListRangeTest](../engine/src/test/java/io/github/garima24112000/strata/engine/ListRangeTest.java), [ListCommandsTest.longListsAndLongElementsAreStreamed](../server/src/test/java/io/github/garima24112000/strata/server/ListCommandsTest.java) |
| `LLEN key` | Supported | `:0` for an absent key, as in Redis | `list-push-order-and-length`, `expired-list-is-absent` | `JedisSuiteTest.llen`, `JedisSuiteTest.llenNotOnList` | `test_lists.py::test_llen` | [ListTest](../engine/src/test/java/io/github/garima24112000/strata/engine/ListTest.java), [ListCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/ListCommandsTest.java) |
| `HSET key field value [field value ...]` | Supported | As in Redis: replies with the number of new fields; a field named twice takes its last value; a new hash has no expiry, an existing one keeps its own; a field without a value is an arity error. It always gets a seq, even when every value is equal | `hset-counts-new-fields`, `hset-repeated-field`, `hash-arity`, `hash-ttl-kept-by-hset-and-hdel`, `hash-created-again-has-no-ttl` | `JedisSuiteTest.hset`, `JedisSuiteTest.hsetVariadic` | `test_hashes.py::test_hset_and_hget` | [HashTest](../engine/src/test/java/io/github/garima24112000/strata/engine/HashTest.java), [HashCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/HashCommandsTest.java) |
| `HGET key field` | Supported | As in Redis: nil for an absent key or field | `hget-present-and-absent` | `JedisSuiteTest.hget` | `test_hashes.py::test_hset_and_hget` | [HashTest](../engine/src/test/java/io/github/garima24112000/strata/engine/HashTest.java), [HashCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/HashCommandsTest.java) |
| `HDEL key field [field ...]` | Supported | As in Redis: the number of fields removed, one named twice counting once; removing the last field deletes the key. Removing none is not a write | `hdel-counts-a-field-once`, `hash-emptied-is-gone` | `JedisSuiteTest.hdel` | `test_hashes.py::test_hdel` | [HashTest](../engine/src/test/java/io/github/garima24112000/strata/engine/HashTest.java), [HashCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/HashCommandsTest.java) |
| `HGETALL key` | Supported | The same fields and values as Redis, an empty array for an absent key. **The order is not defined**; Redis returned insertion order for the small hashes tried. compat.sh compares it as a set of pairs | `hash-of-100000-fields`, `hash-binary-empty-and-large`, `expired-hash-is-absent` | `JedisSuiteTest.hgetAll`, `JedisSuiteTest.hgetAllPipeline` | `test_hashes.py::test_hgetall` | [HashTest](../engine/src/test/java/io/github/garima24112000/strata/engine/HashTest.java), [HashVisibilityTest](../engine/src/test/java/io/github/garima24112000/strata/engine/HashVisibilityTest.java), [HashCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/HashCommandsTest.java) |
| `HLEN key` | Supported | `:0` for an absent key, as in Redis | `hset-counts-new-fields`, `expired-hash-is-absent` | `JedisSuiteTest.hlen` | `test_hashes.py::test_hlen` | [HashTest](../engine/src/test/java/io/github/garima24112000/strata/engine/HashTest.java), [HashCommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/HashCommandsTest.java) |
| `DBSIZE` | Supported | Counts every key, also an expired one that is not removed yet, as Redis does (below). It counts the pending writes before it, so it waits for all of them; if one fails it gets `-UNCERTAIN` | `dbsize`, `dbsize-after-expiry`, `dbsize-arity` | `JedisSuiteTest.dbSize` | `test_server.py::test_dbsize` | [DbSizeTest](../engine/src/test/java/io/github/garima24112000/strata/engine/DbSizeTest.java), [InfoTest.showsCommittedStateOnly](../server/src/test/java/io/github/garima24112000/strata/server/InfoTest.java) |
| `INFO [section ...]` | Partial | Strata's own fields, and no `redis_version`: [INFO](#info-and-dbsize-step-54-adr-010-section-7) (listed: `info-keyspace`, `info-replication`). Sections are named, combined and ordered as in Redis; an unknown one is empty | `info-unknown-section`, `info-keyspace-empty`, `info-keyspace`, `info-replication` | `JedisSuiteTest.info`, `JedisSuiteTest.infoHasNoRedisVersionAndReadsAsRedisInfoDoes` | `test_server.py::test_info`, `test_server.py::test_info_sections` | [InfoTest](../server/src/test/java/io/github/garima24112000/strata/server/InfoTest.java) |
| `QUIT` | Supported | Arguments are ignored, as in Redis. Commands pipelined after it are not executed, as in Redis | `quit`, `quit-with-args`, `quit-then-more`, `quit-inline` | `JedisSuiteTest.quit` | `test_connection.py::test_quit` | [ConnectionEndTest.nothingAfterQuitIsExecuted](../server/src/test/java/io/github/garima24112000/strata/server/ConnectionEndTest.java) |

Every other command is unknown to Strata and answered as Redis answers one it does not know. `DECRBY` is one
of them (ADR-009, question Q11; listed: `decrby-unknown`).

### INFO and DBSIZE (step 5.4, ADR-010, section 7)

`INFO` shows committed state only and never waits: its reply is made when it executes and keeps its place behind
the client's earlier replies. It says nothing Strata cannot back up, so Redis's fields for things Strata does
not have (`redis_version`, `used_memory`, `role`, `aof_*`, `rdb_*`, `avg_ttl` and others) are left out, not
filled in. A program that reads `redis_version` will not find it.

| Section | Fields | What they are |
|---|---|---|
| Server | `server_name`, `strata_version`, `java_version`, `os`, `arch_bits`, `process_id`, `tcp_port`, `uptime_in_seconds`, `connection_layer` | `strata`; the version in the build (`0.1.0-dev`: nothing has been released); the JVM, the process and its listening port; `event-loop` or `threads` |
| Clients | `connected_clients`, `maxclients` | Connections registered now, this one included; the limit in force |
| Memory | `jvm_heap_used_bytes`, `jvm_heap_max_bytes` | The Java heap, garbage not yet collected included. Not the size of the data |
| Persistence | `persistence`, `durability`, `last_assigned_seq`, `commit_point`, `pending_writes`, `read_only`, `failed_from_seq` | `wal`: committed writes are in the log and come back after a restart (after a power failure at `everysec`, all but at most 32 MiB of log: [guarantees](guarantees.md)), or `none` with `--durability none`; the level (`always`, `everysec` or `none`); the last write given a seq, the last one committed, how many are between; after a failed commit `read_only` is 1 and `failed_from_seq` the first failed seq (0 before) |
| Persistence, only with a log | `durable_seq`, `unsynced_bytes`, `max_unsynced_bytes`, `oldest_unsynced_ms`, `max_oldest_unsynced_ms`, `log_stalled`, `log_bytes`, `log_segments`, `checkpoint_seq`, `tables`, `table_bytes`, `memtable_bytes`, `frozen_memtables`, `flush_stalled` | The last write known to be synced; the log bytes of acknowledged writes that are not synced, now and at most since the start; how long ago the oldest of them was acknowledged, now and at most (all 0 at `always`); 1 while the server warns that the disk keeps the log waiting; size and number of the log's files at the last commit; every write up to `checkpoint_seq` is in the tables, whose number and size follow; what the memtables are charged, and how many full ones are not in a table yet; 1 while the server warns that writes wait for a flush |
| Stats | `total_connections_received`, `total_commands_processed`, `expired_keys` | Since the start. Refused requests (unknown commands, arity errors, writes after a failure) are not counted as processed, and an `INFO` does not count itself; `expired_keys` counts keys removed because they had expired |
| Keyspace | `db0:keys=N,expires=M` | Committed keys, and those with an expiry; no line when there are none, as in Redis |

`INFO` alone, `default`, `all` and `everything` give every section.

**Expired keys.** A key that has expired but is not removed yet still counts in `DBSIZE` and `INFO`, in both
servers. Checked by hand against redis-server 8.12.2 with its active expiry turned off: 3 keys of which one had
expired gave `DBSIZE` 3, and 2 after a `GET` of the expired key. `dbsize-after-expiry` compares the count once both have
removed the key; how soon that is differs.

### Errors

| Case | Reply | Redis |
|---|---|---|
| Unknown command | `-ERR unknown command '<name>'`; with arguments, followed by `, with args beginning with: '<arg>' ...`, arguments being added while that list is under 128 characters. The name and each argument are escaped and cut at 32 bytes (ADR-008, section 9) | Same for a name and arguments of printable ASCII up to 32 bytes each, other than `'`, `"` and `\`. Redis cuts the name at 128 bytes and the arguments at 128 characters in total, and prints client bytes raw, stopping at a NUL (compat.sh: `unknown-long-arg`, `unknown-long-name`, `unknown-binary-arg`) |
| Wrong number of arguments | `-ERR wrong number of arguments for '<command>' command` | same |
| A command for one type on a key that holds another | `-WRONGTYPE Operation against a key holding the wrong kind of value`: `GET` and the counters on a list or a hash, the list commands on a string or a hash, the hash commands on a string or a list. `MGET` gives nil for such a key; `SET` and `MSET` replace it; `DEL`, `EXISTS`, `EXPIRE`, `PEXPIRE`, `TTL`, `PTTL` and `PERSIST` work on every type. The error changes nothing, and it waits for the commit of the value it found ([WrongTypeTest](../engine/src/test/java/io/github/garima24112000/strata/engine/WrongTypeTest.java)) | same (compat.sh: `string-commands-on-a-list`, `list-commands-on-a-string`, `set-and-mset-replace-a-list`) |
| The commit of a write, or of a write a reply depended on, failed, or was not finished when the server stopped because the disk did not answer | `-UNCERTAIN persistence failed at seq F; ...` | no equivalent |
| A write after such a failure | `-READONLY persistence failed at seq F; no writes are accepted until restart` | `-READONLY` exists for replicas, with another text |
| More than 10,000 connections | `-ERR max number of clients reached`, then close | same (compat.sh: `max-clients-reached`, against `redis-server --maxclients 1`) |

Tests: `CommandsTest`, `CodecTest`, `ConnectionEndTest.connectionsBeyondTheLimitAreRefused`.

## Expiry (step 4.1, ADR-009)

| Topic | Strata | Redis | Effect |
|---|---|---|---|
| Time | One clock reading per command: every key a command touches is judged at the same instant, and a relative time becomes absolute from that reading. The executor's time never goes back: if the system clock jumps backwards, time stands still until the clock passes it again (TTLs stop counting down meanwhile; logged when more than 1 s) | One cached time per command | Same results; after a backwards jump keys live up to that long longer, never shorter |
| A key's last millisecond | Live while now ≤ its expiry time (`PTTL` 0) | same | none |
| Expired keys | Never in a read executed after the expiry. A reply computed before the expiry and released after it (it waited for a commit) is sent as computed: the result belongs to the command's position and time (ADR-009, section 2d) | Replies are not held for commits | A client can receive a value shortly after its key expired, if the read happened before |
| A pending write that expired before its commit | A read that finds it (nil, `:0`, `-2`) waits for that write's commit, and gets `-UNCERTAIN` if the commit fails | no equivalent | none for a client of Redis |
| Removal | Expired keys are removed when a command finds them and by random sampling (32 keys per slice, one slice per 8 commands while slices find expired keys, else one per 1,024, and on an idle server every 100 ms). Removal is not logged as a write | Similar sampling (`hz 10`); removals are propagated as `DEL` | Memory only, never visible |
| Refused options | `SET` `KEEPTTL`, `GET`, `EXAT`, `PXAT`; `EXPIRE`/`PEXPIRE` `NX`, `XX`, `GT`, `LT`: `-ERR SET option KEEPTTL is not supported`, `-ERR EXPIRE option NX is not supported` (the first such option, as sent, escaped) | supported | listed differences |

How time-dependent replies are compared with Redis: TTLs only where rounding absorbs the delay
between two pipelined commands; `PTTL` of a live key by range (within 1,000 ms below what was set);
expiries that must have happened after a 50 ms pause; integer overflow far from the boundary that
depends on the current time (that boundary is tested in the engine with a manual clock).

## Counters and multi-key commands (steps 4.2 and 4.3, ADR-009)

| Topic | Strata | Redis | Effect |
|---|---|---|---|
| Integers | One rule for arguments and stored values: an optional `-`, then digits without a leading zero (`0` alone), not `-0`, within a signed 64-bit range | same (observed on 8.12.2) | none |
| A failed counter | Changes nothing and is not a write; its error is a read of the value it found | same reply | none |
| Large array replies | Written element by element: a value is never copied into a buffer sized by the reply, so an `MGET` naming one 64 MiB value 40 times (about 2.5 GiB) is streamed (`MgetCommandsTest.aReplyAboveTwoGiBIsStreamed`). The whole reply counts as output at once, so the connection stops reading until the client has read it; it is never cut off for its size alone | The reply is buffered in full in the server's memory | A client must read such a reply as it arrives; one that stops reading is closed by the stall rule (see Connection limits) |
| `MSET` and concurrent readers | One logical write: every key is set together, so an `MGET` (or any read) on another connection sees all of an `MSET`'s values or none. If its commit fails, none of its keys change, and every reply that read one of them is `-UNCERTAIN` | Atomic: Redis runs it as one command | none; Strata adds the failure case, which Redis has no equivalent for |

| Client | Version | What is tested |
|---|---|---|
| `redis-cli` | 8.12.2 | Each supported command, errors, piped input (`printf ... \| redis-cli`), a 500-command piped batch, every byte value through `-x` and `--no-raw`, and the worked timelines ([RedisCliTest](../server/src/test/java/io/github/garima24112000/strata/server/RedisCliTest.java), `FailureEndToEndTest`). These tests fail when `redis-cli` is missing. |
| Jedis | 7.5.3 (test dependency) | `SET`, `GET`, `DEL`, `EXISTS`, counters, lists, hashes, `mget`, `mset` (its arity error sent with `sendCommand`, because Jedis's `mset` refuses an odd count itself), binary values, pipelines, a pipelined `SET` then `GET` held by a commit, and both worked timelines including the failed commit, where Jedis raises the `-UNCERTAIN` and `-READONLY` errors as `JedisDataException` ([JedisTest](../server/src/test/java/io/github/garima24112000/strata/server/JedisTest.java), [FailureEndToEndTest](../server/src/test/java/io/github/garima24112000/strata/server/FailureEndToEndTest.java)). With its default settings Jedis sent nothing on connecting besides the commands it was given. |

A client's read timeout covers the whole wait, the commit included: a Jedis `GET` whose reply waited
for a commit that did not come failed with a read timeout with Jedis's default settings.

## Protocol parsing

These are the parser's rules from [ADR-008](adr/008-resp2-parser.md), implemented and tested in the
`protocol` module (step 1.2); the server uses them for every connection (step 2.3).

### Request framing

- Requests are RESP2 arrays of one or more bulk strings, or inline lines (below). RESP3 and
  `HELLO` are not supported.
- `*0` and `*-1` from a client are skipped silently, as in Redis. Any other negative count is a
  protocol error; **Redis skips every count of 0 or below** (compat.sh: `proto-negative-multibulk`).
- Any other element type inside a request array, or a negative bulk length (`$-1`), is a protocol
  error.
- After any protocol error the server replies `-ERR Protocol error: <reason>` and closes the
  connection, as Redis does (compat.sh: the `proto-` cases). The reason never contains raw client
  bytes: they are escaped and at most 32 are shown. The reason is Redis's where both detect the
  same error; a CR not followed by LF in a header line is `expected CRLF` in Strata and a different
  error in Redis (`proto-cr-without-lf-in-header`).
- The two bytes after a bulk string's payload must be CR LF; otherwise it is a protocol error.
  **Redis does not check them** and skips them (compat.sh: `proto-bulk-without-crlf`).

### Limits

| Limit | Strata | Redis default | Difference |
|---|---|---|---|
| Bulk string length | 64 MiB | 512 MB (`proto-max-bulk-len`) | **Strata rejects values Redis accepts**: a 64 MiB to 512 MB value is a protocol error (compat.sh: `proto-bulk-over-64mib`, `proto-bulk-over-512mb`). |
| Bytes in one request | 128 MiB | 1 GB query buffer (`client-query-buffer-limit`) | Strata is stricter. |
| Elements in one request | 1,048,576 | `INT_MAX` | Strata is stricter: a larger count is a protocol error, where Redis waits for the elements (compat.sh: `proto-multibulk-too-long`). |
| Keys in one command | No limit beyond the 1,048,576 elements of a request (ADR-009, section 8) | same | One command naming 1,048,575 keys holds every other client up while it executes, as in Redis: a `PING` on another connection waited up to 40, 51 and 159 ms (median of 3 rounds, threads layer) during `EXISTS`, `MGET` and `DEL` of 1,048,575 keys, against 150, 200 and 255 ms on redis-server; during an `MSET` of 524,287 pairs, 45 ms on the threads layer and 67 ms on the event loop (median of 3 rounds) against 165 ms on redis-server (results log, `scripts/bench-multikey.sh`, dc0098a and 8e26d0d). |
| Inline line | 64 KiB of content | 64 KiB (`PROTO_INLINE_MAX_SIZE`) | Same limit and the same error (compat.sh: `inline-too-long`). CR and LF do not count. |

Lengths and counts must be `-1`, `0`, or digits without a leading zero or `+`, as in Redis
(compat.sh: `proto-plus-sign-length`, `proto-leading-zero-length`).

### Inline commands

| Rule | Strata | Redis |
|---|---|---|
| Detection | first byte of a request is not `*` | same |
| Line end | LF; a CR only directly before it; any other CR is a protocol error | LF, with an optional CR before it; a CR inside the line separates words (compat.sh: `inline-lf-only`, `inline-cr-in-middle`) |
| Word separators | space and tab only | space, tab and CR (compat.sh: `inline-extra-spaces`, `inline-tab-separated`, `inline-cr-in-middle`); other `isspace` bytes unverified |
| Quotes `"` and `'` | protocol error `quotes are not supported in inline requests` | quoted arguments with escapes; unbalanced quotes are `unbalanced quotes in request` (compat.sh: `inline-double-quotes`, `inline-single-quotes`, `inline-unbalanced-quotes`, `inline-quote-then-text`) |
| NUL byte | protocol error | no reply: Redis keeps waiting for the line (compat.sh: `inline-nul`) |
| Empty or blank line | skipped silently | skipped silently (compat.sh: `inline-empty-lines`, `inline-blank-line`) |
| First word `POST` or `Host:` (any case) | protocol error reply, then close; inline only | connection closed without a reply, inline or array (compat.sh: `inline-post`, `inline-host`, `array-post`) |

## Connection limits

From [ADR-002](adr/002-io-model.md), section 4, implemented in step 2.3 (`CreditsTest`,
`BackpressureTest`, `ListenAddressTest`).

| Rule | Strata | Redis default | Difference |
|---|---|---|---|
| Replies not yet read by the client | The server stops reading a connection whose unread and pending replies reach 16 MiB (each reply counted as its payload plus 64 bytes). If the socket then accepts none of the released reply bytes in 60 s, the connection is closed and the reason logged: the event loop, the default, counts any byte accepted as progress. With `--server threads` the socket must accept at least 64 KiB in 60 s (the virtual-thread writer sees progress per piece of up to 64 KiB), so that server is the stricter of the two (ADR-001). Replies only waiting for a commit do not run this timer. | No limit for normal clients (`client-output-buffer-limit normal 0 0 0`): replies are buffered without bound. | **A client whose unread replies exceed about 16 MiB must read while it sends.** A client that writes a whole large pipeline before reading any reply (for example a hand-written script) can stall and be closed after 60 s. On the development Mac, 1,000,000 `PING`s sent before reading needed socket buffers of 4 MiB on both sides to finish; with the default buffers the client was closed by this rule (`BackpressureTest`). Such a client is caught when its sending blocks: its requests no longer fit in the socket buffers, so it can neither send nor read. How much the buffers take varies; on the development Mac a client once finished writing about 22 MB of requests the server had not yet read. A Jedis pipeline is read only at `sync()`: 200,000 pipelined `GET`s of a 1 KiB value, sent through a 16 KiB socket send buffer, were closed by this rule, while 1,000 pipelined commands were not (`JedisTest`). A client that has sent everything and then reads nothing for the stall time is closed the same way (`BackpressureTest`). Whether `redis-cli --pipe` reads while it sends is unverified. |
| A client closes its side of the connection (half-close) | End of input means no more commands: every command already received is executed and its reply written, then the connection is closed. A partial command at the end is dropped. If the client stops reading, the stall rule above still applies. | Redis closes the connection when it reads end of input; replies it has already written arrive. Small replies arrived in 200 of 200 tries (`SET`, `GET`, half-close), and compat.sh finds them the same (`halfclose-set-get`, `halfclose-partial-command`). Replies larger than the socket buffers are cut (`halfclose-large-reply`: two 4 MiB `GET` replies arrived in part). | Strata writes every reply; Redis may cut large ones. |
| Unanswered commands | The server stops reading a connection with 1,024 commands, or 16 MiB of request bytes, whose replies are not yet released; it resumes as soon as they are, without the client having to read. | No such limit. | Only slows a client down; never closes it. |
| Listening address | `127.0.0.1` unless `bind` is set; another address logs a warning, because there is no authentication. | `bind 127.0.0.1 -::1` with protected mode. | Similar intent; no protected mode. |

## Client libraries (scripts/clients.sh)

[scripts/clients.sh](../scripts/clients.sh) starts the production server and runs
[compat/redis-py/suite](../compat/redis-py/suite) against it, once per connection layer. `scripts/ci.sh` runs it on
every commit. It accepts no failed or skipped test. Nearly every test runs twice: with redis-py's defaults, and with
`protocol=2`.

- redis-py asks for RESP3 with `HELLO 3`. Strata does not know `HELLO`; redis-py logs a warning and goes on in RESP2.
  With `protocol=3` set explicitly it refuses to connect. Set `protocol=2` to avoid the warning.
- redis-py's pipelines are transactions unless made with `pipeline(transaction=False)`. Strata has no `MULTI`.

`scripts/clients.sh --upstream` runs redis-py's own command tests that use only Strata's commands, with a fresh
server for each, and must pass before a section closes. [upstream.tsv](../compat/redis-py/upstream.tsv) lists each one as
"pass" or "differs", with the reason; every reason is a difference in the table above.

## Checked against redis-server (scripts/compat.sh)

[scripts/compat.sh](../scripts/compat.sh) starts a real `redis-server` and the production Strata
server on free loopback ports, sends the same raw bytes to both, and compares the replies byte for
byte and how each connection ended (closed, open, reset). The cases are in
[CompatCompare](../server/src/test/java/io/github/garima24112000/strata/server/CompatCompare.java):
the supported commands, `DBSIZE` and `INFO`, errors, expiry, counters, `MGET`, `MSET`, lists, hashes, inline commands, pipelines, input split byte by byte and between
CR and LF, half-close, `QUIT`, protocol errors, and the reply to a connection beyond the limit. It
needs `redis-server`, so it is not part of `scripts/ci.sh`; it must pass before a section closes.

Every difference it finds is listed, with its reason, in
[scripts/compat/known-differences.tsv](../scripts/compat/known-differences.tsv) and explained in
the tables above; the script fails on a difference that is not listed and on a listed case that no
longer differs. The last run's counts are in the [results log](../results/results-log.md).

It runs against both connection layers (`--server event-loop`, the default, and `--server threads`,
ADR-001), one after the other, each named on the command line. Each run must pass on its own, and Strata's outcome of every case (its reply bytes
and how the connection ended) must be identical on the two layers, so everything in this document
holds for both.

Fixed after the first run (step 2.4): the unknown-command error now omits
`, with args beginning with:` when there are no arguments, and lists arguments while the list is
under 128 characters instead of at most 8, as Redis does (`CommandsTest.unknownCommandErrorListsArgumentsLikeRedis`).
