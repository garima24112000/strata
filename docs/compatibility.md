# Compatibility

Purpose: the RESP2 command subset Strata supports, how each command differs from Redis, and the test for each.

A command is supported only when it is listed here with a passing test. **Nothing is persisted
yet** (Section 2): every write is lost when the server stops.

## Entry template

| Command | Status | Differences from Redis | Test |
|---|---|---|---|
| `EXAMPLE` | Supported / Partial / Unsupported | | link |

## Commands (step 2.3)

Names are case-insensitive. Tests run over real sockets.

| Command | Status | Differences from Redis | Test |
|---|---|---|---|
| `PING [message]` | Supported | none known | [CommandsTest](../server/src/test/java/io/github/garima24112000/strata/server/CommandsTest.java) `pingEchoAndQuit` |
| `ECHO message` | Supported | none known | `CommandsTest.pingEchoAndQuit` |
| `GET key` | Supported | The reply waits until the value it read is committed (ADR-003); a read that depended on a write whose commit failed gets `-UNCERTAIN` | `CommandsTest.setGetDelExistsAnyCase`, `WorkedTimelinesSocketTest` |
| `SET key value` | Partial | No options yet: `EX`, `PX`, `EXAT`, `PXAT`, `NX`, `XX`, `KEEPTTL` and `GET` reply `-ERR SET option ... is not supported yet` (Day 4); any other option is `-ERR syntax error` as in Redis. The reply waits for the commit; a failed commit gives `-UNCERTAIN`, and writes after it `-READONLY` | `CommandsTest.errorsAreClearAndTheConnectionStaysUsable`, `WorkedTimelinesSocketTest` |
| `DEL key [key ...]` | Supported | A key named twice is deleted once (as Redis). A `DEL` that deletes nothing is not a write (no seq; ADR-003) | `CommandsTest.setGetDelExistsAnyCase` |
| `EXISTS key [key ...]` | Supported | A key named twice counts twice (as Redis) | `CommandsTest.setGetDelExistsAnyCase` |
| `QUIT` | Supported | Arguments are ignored (as Redis). Commands pipelined after it are not executed | `ConnectionEndTest.nothingAfterQuitIsExecuted` |

### Errors

| Case | Reply | Redis |
|---|---|---|
| Unknown command | `-ERR unknown command '<name>', with args beginning with: '<arg>' ...` (at most 8 arguments shown; client bytes escaped, at most 32 per argument) | same form; Redis shows arguments up to 128 characters in total |
| Wrong number of arguments | `-ERR wrong number of arguments for '<command>' command` | same |
| The commit of a write, or of a write a reply depended on, failed | `-UNCERTAIN persistence failed at seq F; ...` | no equivalent |
| A write after such a failure | `-READONLY persistence failed at seq F; no writes are accepted until restart` | `-READONLY` exists for replicas, with another text |
| More than 10,000 connections | `-ERR max number of clients reached`, then close | same |

Tests: `CommandsTest`, `CodecTest`, `ConnectionEndTest.connectionsBeyondTheLimitAreRefused`.

## Protocol parsing

These are the parser's rules from [ADR-008](adr/008-resp2-parser.md), implemented and tested in the
`protocol` module (step 1.2); the server uses them for every connection (step 2.3).

### Request framing

- Requests are RESP2 arrays of one or more bulk strings, or inline lines (below). RESP3 and
  `HELLO` are not supported.
- `*0` and `*-1` from a client are skipped silently, as in Redis.
- Any other element type inside a request array, or a negative bulk length (`$-1`), is a protocol
  error.
- After any protocol error the server replies `-ERR Protocol error: <reason>` and closes the
  connection, as Redis does. The reason never contains raw client bytes: they are escaped and at
  most 32 are shown.

### Limits

| Limit | Strata | Redis default | Difference |
|---|---|---|---|
| Bulk string length | 64 MiB | 512 MB (`proto-max-bulk-len`) | **Strata rejects values Redis accepts**: a 64 MiB to 512 MB value is a protocol error. |
| Bytes in one request | 128 MiB | 1 GB query buffer (`client-query-buffer-limit`) | Strata is stricter. |
| Elements in one request | 1,048,576 | `INT_MAX` | Strata is stricter. |
| Inline line | 64 KiB of content | 64 KiB (`PROTO_INLINE_MAX_SIZE`) | Same limit. CR and LF do not count. |

Lengths and counts must be `-1`, `0`, or digits without a leading zero or `+`, as in Redis.

### Inline commands

| Rule | Strata | Redis |
|---|---|---|
| Detection | first byte of a request is not `*` | same |
| Line end | LF; a CR only directly before it | LF; an optional CR before it (other CRs unverified) |
| Word separators | space and tab only | `sdssplitargs` (unverified: every `isspace` byte) |
| Quotes `"` and `'` | protocol error | quoted arguments supported |
| NUL byte | protocol error | protocol error |
| Empty or blank line | skipped silently | skipped silently |
| First word `POST` or `Host:` (any case) | protocol error reply, then close; inline only | connection closed without a reply, inline or array |

## Connection limits

From [ADR-002](adr/002-io-model.md), section 4, implemented in step 2.3 (`CreditsTest`,
`BackpressureTest`, `ListenAddressTest`).

| Rule | Strata | Redis default | Difference |
|---|---|---|---|
| Replies not yet read by the client | The server stops reading a connection whose unread and pending replies reach 16 MiB (each reply counted as its payload plus 64 bytes). If the socket then accepts none of the released reply bytes for 60 s, the connection is closed and the reason logged. Replies only waiting for a commit do not run this timer. | No limit for normal clients (`client-output-buffer-limit normal 0 0 0`): replies are buffered without bound. | **A client whose unread replies exceed about 16 MiB must read while it sends.** A client that writes a whole large pipeline before reading any reply (for example a hand-written script) stalls and is closed after 60 s. On the development Mac, 1,000,000 `PING`s sent before reading needed socket buffers of 4 MiB on both sides to finish; with the default buffers the client was closed by this rule (`BackpressureTest`). Clients that read concurrently, as `redis-cli --pipe` and the usual client libraries do, are unaffected. |
| A client closes its side of the connection (half-close) | End of input means no more commands: every command already received is executed and its reply written, then the connection is closed. A partial command at the end is dropped. If the client stops reading, the stall rule above still applies. | Every reply arrived in 200 of 200 tries (`SET`, `GET`, half-close; Redis 8.12.2). | none found for small replies; see `scripts/compat.sh` below for what was compared |
| Unanswered commands | The server stops reading a connection with 1,024 commands, or 16 MiB of request bytes, whose replies are not yet released; it resumes as soon as they are, without the client having to read. | No such limit. | Only slows a client down; never closes it. |
| Listening address | `127.0.0.1` unless `bind` is set; another address logs a warning, because there is no authentication. | `bind 127.0.0.1 -::1` with protected mode. | Similar intent; no protected mode. |

