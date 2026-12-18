# Compatibility

Purpose: the RESP2 command subset Strata supports, how each command differs from Redis, and the test for each.

**Nothing is claimed yet.** No command is supported until it is listed here with a passing test.

## Entry template

| Command | Status | Differences from Redis | Test |
|---|---|---|---|
| `EXAMPLE` | Supported / Partial / Unsupported | | link |

## Protocol parsing (design, not supported commands)

These are the parser's rules from [ADR-008](adr/008-resp2-parser.md), implemented and tested in the
`protocol` module (step 1.2). No server exists yet, so no command is supported by them; this
section records the rules a client will meet once one does.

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

## Connection limits (design, not supported commands)

From [ADR-002](adr/002-io-model.md), section 4. No server exists yet; these are the rules a client
will meet once one does.

| Rule | Strata | Redis default | Difference |
|---|---|---|---|
| Replies not yet read by the client | The server stops reading a connection whose unread and pending replies reach 16 MiB (each reply counted as its payload plus 64 bytes). If the client then reads nothing for 60 s, the connection is closed and the reason logged. | No limit for normal clients (`client-output-buffer-limit normal 0 0 0`): replies are buffered without bound. | **A client whose unread replies exceed about 16 MiB must read while it sends.** A client that writes a whole large pipeline before reading any reply (for example a hand-written script) stalls and is closed after 60 s. Clients that read concurrently, as `redis-cli --pipe` and the usual client libraries do, are unaffected. |
| Unanswered commands | The server stops reading a connection with 1,024 commands, or 16 MiB of request bytes, whose replies are not yet released; it resumes as soon as they are, without the client having to read. | No such limit. | Only slows a client down; never closes it. |
| Listening address | `127.0.0.1` unless `bind` is set; another address logs a warning, because there is no authentication. | `bind 127.0.0.1 -::1` with protected mode. | Similar intent; no protected mode. |

