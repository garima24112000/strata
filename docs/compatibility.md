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
