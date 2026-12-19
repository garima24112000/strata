# ADR-008: RESP2 parser and encoder

- Status: Accepted (owner, 2026-12-16, step 1.2 part B)
- Corrected after acceptance (step 1.2 part B, implementation): the `ErrorText` length
  bound (133, not 131, characters) and the cross-protocol precedence note in section 9. Both are
  factual slips; no decision changed. The owner confirmed both corrections in step 1.3.
- Amended in step 1.3, on the owner's instruction: the planted-bug procedure (patch files checked
  by `scripts/planted.sh`, instead of commits that are reverted) and planted bug P10. The step 1.3
  test plan below is updated to what was built: a reference parser, time limits, statistics and
  seeds. The parser's design is unchanged.
- Date: 2026-12-16
- Step: 1.2 (part A: design note; part B: corrections and decisions, then code)

## Context

Strata speaks RESP2 to clients (plan, Day 1: "Parse and encode RESP2 correctly, even when bytes
arrive in pieces"). TCP delivers a byte stream, not messages: one read can end anywhere, including
inside a length or between CR and LF, and one read can hold several pipelined commands. Two servers
will use the same parser: the virtual-thread server (Section 2, plan Day 2) and the NIO event loop
(Section 3, plan Day 3). The plan's Day 1 checks are "encode then parse is identity" and "any split
point still parses", on 10,000 generated inputs.

The parser faces untrusted input. Strata has no authentication (plan Section 3, out of scope), so
every connected client is trusted with nothing: a declared length or count must not be able to make
the server allocate memory it has not received.

### Sources

- Protocol: the official [Redis serialization protocol specification](https://redis.io/docs/latest/develop/reference/protocol-spec/)
  (read 2026-12-16). Everything below about the wire format comes from it unless marked otherwise.
- Redis behaviour beyond the spec comes from the Redis source at commit
  [`3265c9f`](https://github.com/redis/redis/tree/3265c9f52ca35a0a8c8198073be947fb81a01b2a)
  (the `unstable` branch on 2026-12-16), read and grepped in this step. Each such claim links to the
  line. Claims marked **unverified** were not checked in this step.

### What the spec says (summarised, quoted where exact wording matters)

| Type | First byte | Wire form |
|---|---|---|
| Simple string | `+` | `+<text>\r\n`; "mustn't contain a CR (`\r`) or LF (`\n`) character" |
| Simple error | `-` | `-<text>\r\n`; "similar to simple strings" (the spec does not restate the CR/LF rule; Strata applies it) |
| Integer | `:` | `:[<+\|->]<value>\r\n`; "a signed, base-10, 64-bit integer" |
| Bulk string | `$` | `$<length>\r\n<data>\r\n`; empty is `$0\r\n\r\n`; Redis limits it to 512 MB by default (`proto-max-bulk-len`) |
| Array | `*` | `*<count>\r\n<element-1>...<element-n>`; empty is `*0\r\n`; elements can be any type, including arrays |
| Null bulk string | `$` | `$-1\r\n` |
| Null array | `*` | `*-1\r\n` |

The spec says nothing about other negative lengths. It says that "a client sends the Redis server
an array consisting of only bulk strings", and that Redis also accepts *inline commands*
(space-separated words on one line) for use from `telnet`, detected because "no command starts with
`*`". It says that length prefixes make "scanning the payload for special characters unnecessary".
It does not say what a server does with malformed input.

### What Redis does beyond the spec (with sources)

- After any protocol error Redis replies `-ERR Protocol error: <reason>` and closes the connection
  once the reply is written: `setProtocolError` sets `CLIENT_CLOSE_AFTER_REPLY`
  ([networking.c:3413](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/networking.c#L3413)).
  The reasons it sends are listed at
  [networking.c:3774–3816](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/networking.c#L3774-L3816):
  `too big inline request`, `unbalanced quotes in request`, `NUL byte in inline request`,
  `too big mbulk count string`, `too big bulk count string`, `expected '$', got '%c'`,
  `invalid bulk length`, `invalid multibulk length` (plus two for unauthenticated clients, which do
  not apply to Strata). Note that `got '%c'` puts a raw client byte into the reply; Strata does
  not (section 8).
- A request whose first byte is `*` is parsed as an array; any other first byte means inline
  ([networking.c:3910](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/networking.c#L3910)).
- Inside a client's array, every element must start with `$` (the `expected '$'` error). A bulk
  length below 0, including `$-1`, is `invalid bulk length`
  ([networking.c:3538](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/networking.c#L3538)).
- An array count of 0 or below (`*0`, `*-1`) from a client is accepted and ignored: no command runs
  and no reply is sent
  ([networking.c:3466](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/networking.c#L3466),
  [networking.c:4003](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/networking.c#L4003)).
  An array count above `INT_MAX` is `invalid multibulk length`
  ([networking.c:3456](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/networking.c#L3456)).
- Lengths and counts are read with `string2ll`, which rejects an empty string, a `+` sign, leading
  zeros (only `0` itself may start with `0`) and strings of 21 bytes or more
  ([util.c:487–520](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/util.c#L487-L520);
  `LONG_STR_SIZE` is 21 in `util.h`).
- Inline requests and header lines are limited to `PROTO_INLINE_MAX_SIZE`, 64 KiB
  ([server.h:210](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/server.h#L210)).
- Cross-protocol guard: when command lookup fails and the first argument is `host:` or `post`
  (compared with `strcasecmp`, so case-insensitively), Redis calls `securityWarningCommand`, which
  logs a warning at most once a minute and frees the client **without a reply**
  ([server.c:4814](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/server.c#L4814),
  [networking.c:5221](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/networking.c#L5221)).
  The check is at command lookup, so it applies to inline and array requests alike. Its comment
  explains the attack: a browser can be made to send an HTTP request to the server's port, and a
  server that skips invalid lines would run what follows as commands.
- Defaults: `proto-max-bulk-len 512mb`, `client-query-buffer-limit 1gb`
  ([redis.conf:2623](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/redis.conf#L2623),
  [redis.conf:2595](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/redis.conf#L2595)).
- `redis-benchmark` sends the inline bytes `PING\r\n` in its `PING_INLINE` test, which runs when
  no `-t` is given and when `-t` selects `ping`
  ([redis-benchmark.c:1963](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/redis-benchmark.c#L1963),
  [`test_is_selected` at 1739](https://github.com/redis/redis/blob/3265c9f52ca35a0a8c8198073be947fb81a01b2a/src/redis-benchmark.c#L1739-L1749)).
  That its other tests send arrays is **unverified**.
- `redis-cli` (through hiredis), Jedis and redis-py send commands as arrays of bulk strings:
  **unverified** in this step (widely documented, not read here).
- Redis splits inline lines with `sdssplitargs`, which handles quotes and, as far as is known,
  treats every `isspace` byte as a separator: **unverified** (not read in this step).
- **Checked against redis-server 8.12.2 in step 2.4** (scripts/compat.sh; the differences are in
  [compatibility.md](../compatibility.md)). Confirmed: the protocol-error replies and closing; `*0`
  and `*-1` skipped; `+` and leading zeros rejected; the 64 KiB inline limit; empty inline lines
  skipped; `POST` and `Host:` closing without a reply, as arrays too. Found otherwise than read
  above: an inline line containing a NUL got no reply at all (Redis kept waiting); every count of 0
  or below is skipped, not only `*0` and `*-1`; the two bytes after a bulk payload are not checked;
  space, tab and a CR inside an inline line all separate words, and quoted arguments work.
- How Redis keeps state between reads: it keeps the unparsed bytes in a query buffer plus the
  remaining array count and current bulk length, and searches for `\r` again from the start of an
  unfinished header line on the next read. This is from reading `processMultibulkBuffer` in this
  step, summarised; not checked line by line.

## Options

### A. Explicit state machine against retry from the start on incomplete input

- **A1, retry from the start.** Keep every byte of the unfinished value in a buffer. On each read,
  parse the buffered value from its first byte with a simple recursive parser; if it runs out of
  bytes, throw "incomplete" and wait for more.
  - For: the parser is a plain recursive function with no saved state; easy to read.
  - Against: work is quadratic when a value arrives in small pieces. A 3-element command split into
    1-byte reads re-parses the prefix up to 33 times; a 1 MiB `MSET` of small values arriving in
    1 KiB reads is re-parsed up to 1,024 times, about 512 MiB of scanning. A client can cause this
    on purpose by sending slowly. The whole unfinished value must stay buffered contiguously, so
    the server's input buffer grows to the largest value (up to the value limit), and the bytes are
    copied when the buffer grows or is compacted.
  - Against: "incomplete" and "malformed" must be told apart at every point; mistakes there are
    the classic split-dependent bug.
- **A2, explicit state machine (chosen).** Each byte is consumed exactly once, moving a small
  automaton between states; what is needed later is kept in fields, not re-read.
  - For: linear work however the input is split; the caller's buffer can be reused after every
    call; the parser decides validity byte by byte, so errors do not depend on where reads end.
  - Against: more code and more states, each a place for a bug. The split tests below exist to
    catch those bugs, and the planted bugs prove they would.
- **A3, hybrid (what Redis does, as summarised above).** Rescan only unfinished header lines; keep
  the bulk length and array count. Header lines are short, so the rescan is bounded by the 64 KiB
  line limit, but it is still rescanning and still keeps raw bytes. Rejected for the same reasons
  as A1, in a milder form, and because A2 is no harder once arrays are handled by a stack.

### B. Copying bytes against slices of the input buffer

- **B1, slices.** A bulk string is a view (`ByteBuffer.slice()`) into the input buffer.
  - For: zero copies for payloads.
  - Against: a returned value changes when the caller reuses or compacts the buffer, which breaks
    invariant 5 below; the event loop reuses its per-connection buffer on every read. To be safe,
    the buffer must never be reused while any value refers to it, so the server needs reference
    counting or buffer pools. A value split across reads cannot be one slice at all, so the server
    must grow one contiguous buffer up to the largest value anyway.
- **B2, copy (chosen).** Payload bytes are copied once into an array owned by the value; header
  bytes are folded into numbers as they arrive.
  - For: values are independent of the input buffer; buffers can be small, fixed and reused; a
    split value needs no contiguous buffer.
  - Against: one copy per payload byte. For the value sizes Strata's benchmarks use (bytes to
    kilobytes) this is not expected to matter; the cost is not measured yet and no claim is made.
    If Day 3 profiling shows it matters, an ADR change can revisit it.

### C. Recursion against an explicit stack for nested arrays

- Recursion cannot pause in the middle of a nested array without re-parsing (option A1) or
  continuations. An explicit stack of open arrays (chosen) pauses anywhere, and its depth is a
  counted limit rather than a `StackOverflowError`. The encoder uses an explicit stack too
  (section 10).

### D. Push API against pull API

- **D1, push:** `feed(buffer, sink)` consumes all bytes and calls the sink once per value.
  Simple, but the caller cannot stop part way, so backpressure needs a second mechanism.
- **D2, pull (chosen):** `next(buffer)` returns one value and stops right after its last byte, or
  consumes everything and returns null. The caller decides how many commands to take now; bytes
  it has not taken stay in its own buffer. The event loop's capped output buffers (Day 3) rely on
  being able to stop.

### E. One parser for requests and replies, or two

- The parser must read replies so that "encode then parse is identity" can be tested on every
  reply type. Requests are a subset (an array of bulk strings, or an inline line).
- Chosen: one state machine with a **mode**, `REPLY` (any RESP2 value) or `REQUEST` (only what a
  client may send). In `REQUEST` mode a disallowed byte is rejected the moment it arrives (for
  example `*` where `$` must be), so hostile nesting costs nothing. Two separate parsers would
  duplicate the subtle parts (numbers, CRLF, bulk payloads).

## Decision

### 1. Scope

- The parser reads the five RESP2 types: simple string, simple error, integer, bulk string,
  array; plus null bulk string (`$-1`) and null array (`*-1`), which are distinct values, not
  Java `null`s.
- `REPLY` mode accepts any RESP2 value, arrays nested to the depth limit. Strata uses it in tests,
  and later in any client code (benchmarks, the history checker's client).
- `REQUEST` mode accepts what a client sends: an array of one or more non-null bulk strings, or an
  inline command (section 5). Both give the same type, an array of bulk strings, so the command
  layer sees one shape. `*0` and `*-1` from a client are skipped without a value and without a
  reply, as Redis does.
- The encoder writes every RESP2 value in canonical form (below). "Encode then parse is identity"
  is claimed for `REPLY` mode on every value within the limits.
- Not in scope: RESP3, the `HELLO` command, the meaning of commands, and the server's I/O.

### 2. Value model

- `RespValue` is a sealed interface with seven immutable types:
  `SimpleString`, `ErrorValue`, `IntegerValue(long)`, `BulkString`, `NullBulkString` (singleton),
  `ArrayValue`, `NullArray` (singleton).
- Simple strings, errors and bulk strings hold **bytes**, not `String`. No charset is applied
  anywhere in the parser or encoder; `"é"` in UTF-8 is two bytes and stays two bytes. Helpers that
  build values from ASCII text exist for tests and fixed replies only.
- Byte contents are never exposed for writing: accessors return a copy or a read-only
  `ByteBuffer`, and equality and hashing compare contents. Public constructors copy their input;
  the parser uses a package-private constructor that takes ownership of an array it allocated and
  will never touch again.
- `SimpleString` and `ErrorValue` reject CR or LF at construction, so the encoder can never emit
  a broken frame.
- `ArrayValue` holds an unmodifiable list of elements. Its `equals`, `hashCode` and `toString`
  recurse; for values from the parser that is at most 32 levels. A value built by code with
  thousands of levels can overflow the stack in those three methods (not in the encoder). That
  limit is accepted: no Strata command builds such a value.

### 3. Canonical encoding

- Integers: optional `-`, then `0` or digits without a leading zero. No `+`.
- Lengths and counts: `-1` (nulls only) or `0` or digits without a leading zero.
- Every line ends in `\r\n`; a bulk payload is followed by `\r\n`.

### 4. Grammar the parser accepts (RESP values)

- Integer line (`:`): `0`, or an optional `+` or `-` followed by digits that do not start with
  `0`. The spec allows a `+`; Strata accepts it in replies even though it never writes one. `-0`,
  `+0`, leading zeros and an empty value are errors. The value must fit in a signed 64-bit long,
  `-9223372036854775808` included.
- Length and count lines (`$`, `*`): `-1`, `0`, or digits without a leading zero; no `+`. This is
  the same set `string2ll` accepts for Redis, restricted to `>= -1`.
- There is **no separate limit on the length of a number line.** None is reachable: a leading zero
  is rejected at the second digit, an integer overflows by its 20th digit at the latest (19 digits
  plus a sign is the longest valid line), and a length or count fails at the digit that crosses
  its limit (limits are `int`s, so by the 10th digit; with the defaults, by the 9th). A test proves that over-long numbers fail with
  the expected kind and offset.
- Simple string and error lines: any bytes except CR and LF, then CRLF.
- CR must be followed by LF, everywhere. A bare LF inside a line is an error. In inline requests a
  bare LF ends the line (section 5).
- After a bulk payload of exactly the declared length, the next two bytes must be CR and LF.
- Line length limits count content bytes only. **The CR and LF that end a line never count**, so
  a line of exactly the limit followed by CRLF is accepted.

### 5. Inline requests (`REQUEST` mode only)

- A top-level request whose first byte is not `*` is an inline line.
- The line ends at the first LF. A CR is allowed only directly before that LF; a CR followed by any
  other byte is `BAD_LINE_END`, at the offset of the byte after the CR.
- Words are separated by runs of spaces (0x20) and tabs (0x09); leading and trailing separators
  are ignored. Any other byte, including other control bytes, belongs to a word.
- A line with no words (empty, or only spaces and tabs) is skipped: no value, no reply.
- At most 64 KiB of content (the bytes before the final LF, minus a CR directly before it);
  `LINE_TOO_LONG` otherwise.
- A NUL byte, `"` or `'` is `INLINE`. Strata does not implement Redis's quoting rules, so it
  refuses quotes rather than read them differently.
- Cross-protocol guard: if the first word is `POST` or `Host:`, compared case-insensitively
  (ASCII), the request is `CROSS_PROTOCOL`, at the offset of the byte that ends that word (the
  space, tab, CR or LF after it). So an HTTP request cannot have its body run as commands. Strata
  differs from Redis in three ways, all deliberate: the check is in the parser, so it fires before
  the line's end and before any later line is parsed; it applies to inline requests only, because
  an HTTP request is always a text line and never a RESP array; and the client gets the usual
  protocol-error reply before the close, which costs nothing and keeps one error path. An HTTP
  `GET` request line is not caught by its first word; its following `Host:` line is.
- The result is an `ArrayValue` of `BulkString`s, the same as the array form.
- `hasPartialValue()` is true from the first byte of an inline line until its LF, even when only
  spaces have arrived so far. If the client closes at that point, the line was never complete and
  nothing runs.

### 6. The state machine

States (the parser is in exactly one):

| State | Waiting for | Kept fields |
|---|---|---|
| `START` | a type byte (or, at the top level in `REQUEST` mode, the first byte of a request) | none |
| `NUM` | digits of an integer, bulk length or array count, or CR | `kind` (INT, BULK_LEN, ARRAY_LEN), `sign`, `magnitude`, digit count |
| `NUM_LF` | LF ending a number line | the finished number and its `kind` |
| `LINE` | bytes of a simple string or error, or CR | `kind` (SIMPLE, ERROR), growable line buffer |
| `LINE_LF` | LF ending that line | the line buffer |
| `BULK` | payload bytes | `declared`, payload array, `filled` |
| `BULK_CR` | CR after the payload | the payload |
| `BULK_LF` | LF after the payload | the payload |
| `INLINE` | inline line bytes, CR or LF | words so far, current word, content length |
| `INLINE_LF` | LF directly after a CR in an inline line | words so far |
| `FAILED` | nothing; terminal | the `RespProtocolException` |

Also kept, whatever the state:

- `stack`: one frame per open array, holding its declared count and the elements so far.
- `offset`: total bytes consumed since the parser was created. Error offsets use it.
- `itemStart`: the offset of the first byte of the current top-level item (a value, a skipped
  `*0`/`*-1`, or an inline line). The value-size limit uses it.

Nothing else. In particular the parser holds **no reference to any caller buffer**: every byte it
needs later has been copied into a field above before `next` returns.

Transitions (`complete(v)` is the step that hands a finished value up):

```
                     '+' / '-'                    CR              LF
          +-----------------------------> LINE -------> LINE_LF -------> complete(Simple/Error)
          |                              (any byte except CR, LF: append)
          |
          |  ':' / '$' / '*'              CR              LF
 START ---+-----------------------------> NUM -------> NUM_LF ---+--> ':'  -> complete(Integer)
   ^  ^   |                     (digit / sign: fold in)          +--> '$' -1 -> complete(NullBulk)
   |  |   |                                                      +--> '$' 0..L -> BULK (or BULK_CR if 0)
   |  |   |                                                      +--> '*' -1 -> complete(NullArray)
   |  |   |                                                      +--> '*' 0  -> complete(empty Array)
   |  |   |                                                      +--> '*' n>0 -> push frame(n) -> START
   |  |   |
   |  |   |            n bytes copied         CR             LF
   |  |   +--  BULK ------------------> BULK_CR ----> BULK_LF ----> complete(Bulk)
   |  |
   |  |   complete(v):
   |  +---   if stack empty: return v from next(); state = START
   +------   else add v to top frame; if top frame full: pop it, complete(Array of its elements)
                                    else state = START

 REQUEST mode, top level, first byte not '*':
          START --> INLINE --CR--> INLINE_LF --LF--> words? complete(Array of Bulk) : skip
                      |  (space/tab: end word; other: append)
                      +--LF--> same as above

 Any byte not allowed by the current state (and any limit exceeded) -> FAILED.
```

`REQUEST` mode differences:

- At the top level (empty stack), `START` reads `*` as an array; any other byte starts an inline
  line (section 5).
- `*0` and `*-1` at the top level go back to `START` without returning a value.
- With a frame open, `START` accepts only `$`, and the bulk length must not be negative: the `-`
  right after `$` is already `BAD_LENGTH` (section 9). So the depth is always 1 and the elements are
  always non-null bulk strings.

Each transition depends only on the current state, its fields and the one byte being read. No
state ever needs to look at a byte after the current one: a value is complete when its final LF
is consumed. That is what makes splitting irrelevant (invariant 1).

### 7. Invariants

1. **Split independence.** For any byte sequence and any way of cutting it into pieces (including
   empty pieces and one byte per piece), calling `next` until it returns null on each piece in turn
   yields the same sequence of values, and then the same error (same kind, same offset) or none,
   as giving the whole sequence in one piece. Reason: the parser is a deterministic function of
   the bytes read so far (section 6); a piece boundary only pauses it between two bytes. Payload
   copies stop at the value-size limit as well as at the piece end, so even the size limit fails
   at the same byte however the payload is cut (section 8).
2. **No rescanning; linear work.** Every input byte is read from the caller's buffer exactly once
   (singly, or in one bulk copy for payloads). Per-byte work is constant, except payload array
   growth, which doubles and so costs at most one extra copy per payload byte in total. Total work
   is O(bytes + calls), whether the input arrives in one piece or one byte at a time.
3. **Several values per buffer, in order; leftovers kept.** `next` returns the first complete
   value and leaves the buffer's position just after its last byte, so later values are still in
   the caller's buffer and come out, in order, from later calls. If the buffer ends inside a value,
   `next` consumes those bytes into its own state (section 6), returns null, and finishes the value
   from the next piece.
4. **Bytes, not text.** Payloads and lines are copied byte for byte. Any byte 0x00–0xFF may appear
   in a bulk string, including CR, LF and invalid UTF-8.
5. **Returned values do not change when the input buffer is reused.** Every returned value owns its
   bytes (section 2). After `next` returns, the caller may overwrite, compact or free its buffer.
6. **No allocation ahead of data.** A declared bulk length or array count is a number, not a size
   to allocate. A bulk payload array starts at `min(declared, 16 KiB)` and doubles as bytes arrive,
   never above `declared`; so its capacity is at most `max(16 KiB, 2 × bytes received)`. An array's
   element list starts at `min(count, 16)` and grows the same way.
7. **After a failure, nothing more.** Once `FAILED`, every later call throws (section 9).

### 8. Limits for hostile input

All limits are fields of a `RespLimits` record passed to the parser, so tests can use small
values. Defaults:

| Limit | Default | Error when | Reason |
|---|---|---|---|
| Bulk string length | 64 MiB (67,108,864) | the digit that makes the declared length exceed it (`BAD_LENGTH`) | See "why smaller than Redis" below. Allocation still follows the data (invariant 6). |
| Total bytes of one value | 128 MiB (134,217,728) | the first byte past the limit (`VALUE_TOO_LARGE`) | Bounds one request, whatever its shape: without it, 2^20 elements × 64 MiB is unbounded. Counts every byte of the top-level item, from its first byte to its final LF. |
| Array count | 1,048,576 (2^20) | the digit that makes the count exceed it (`BAD_LENGTH`) | Redis allows `INT_MAX`. Each element costs an object even when empty, several times its 6 wire bytes (an estimate, not measured), so 2^20 bounds that at tens of MiB. |
| Nesting depth | `REQUEST`: 1 (structural); `REPLY`: 32 | the `*` that would open an array at depth 33 (`TOO_DEEP`) | The planned command set's replies are flat arrays (depth 1); 32 leaves room. The stack is explicit, so the limit bounds frames, not the Java stack. |
| Simple string / error / inline line length | 64 KiB (65,536 content bytes) | the 65,537th content byte (`LINE_TOO_LONG`); CR and LF do not count | Redis's `PROTO_INLINE_MAX_SIZE`. Strata's own error and status replies are far shorter. |
| Integer range | signed 64-bit | the digit that overflows (`BAD_NUMBER`) | The spec's range. Checked before each multiply-add, accumulating negatively so `Long.MIN_VALUE` fits. |

**Why 64 MiB and 128 MiB, smaller than Redis.** Strata has no server-wide memory accounting until
Section 12, so until then these limits are the only bound on what one request can make the server
hold. And Section 6 caps unsynced bytes, so a write larger than that cap could never be admitted
anyway; accepting it at the protocol layer would only delay the failure. **This rejects values
that Redis accepts** (Redis's default bulk limit is 512 MB, and a 1 GB query buffer): a client
that sends a 100 MiB value gets a protocol error and a closed connection from Strata where Redis
would store it. compatibility.md states this.

The value-size limit is enforced per byte, including inside bulk payloads: a payload copy takes
`min(payload still missing, bytes in the input, bytes left under the value limit)`. When the value
limit is reached and the next byte is present, that byte fails with `VALUE_TOO_LARGE` at offset
`itemStart + maxValueBytes`, however the input was cut.

There is no limit on the number of values per buffer: the caller pulls them one at a time. What
the parser does **not** bound: memory across many connections, and commands waiting for commit
(section 11).

### 9. Errors

Every error is a `RespProtocolException` with a `kind`, a safe reason text, and the stream
`offset` of the byte that made the input invalid. On a throw, the input buffer's position is left
**at** that byte (it is not consumed).

| Kind | Cases | Reason text (Redis's wording where Redis has one) |
|---|---|---|
| `BAD_TYPE` | `REPLY`: first byte of a value not one of `+ - : $ *` (a bare CR or LF there included). `REQUEST` with a frame open: not `$`. | `expected '$', got <byte>` in a request; `invalid type byte <byte>` otherwise |
| `BAD_NUMBER` | a CR or non-digit where a digit is needed (empty number, `+` or other junk in a length, a sign with no digits); a leading zero; `-0`/`+0`; integer overflow | `invalid bulk length` / `invalid multibulk length` for lengths; `invalid integer` for integers |
| `BAD_LENGTH` | bulk length or count below -1 or above its limit; in a `REQUEST` array, the `-` of a negative bulk length | `invalid bulk length` / `invalid multibulk length` |
| `BAD_LINE_END` | CR not followed by LF (offset of the byte after the CR); bare LF in a line or number; the two bytes after a bulk payload are not CR LF | `expected CRLF` |
| `LINE_TOO_LONG` | simple string, error or inline content over 64 KiB | `too big inline request` for inline; `line too long` otherwise |
| `TOO_DEEP` | an array at depth 33 in `REPLY` mode | `nesting too deep` |
| `VALUE_TOO_LARGE` | one top-level item over 128 MiB | `request too large` |
| `INLINE` | NUL byte, `"` or `'` in an inline line | `NUL byte in inline request`; `quotes are not supported in inline requests` |
| `CROSS_PROTOCOL` | first inline word is `POST` or `Host:` (any case) | `possible cross-protocol attack (POST or Host:)` |

**Safe reason text.** A reason never contains a raw client byte. Redis's `got '%c'` would put a CR
or LF into the reply, which `ErrorValue` rejects and which would break the client's framing. Client
bytes enter text only through one helper, `ErrorText.show(byte...)`, which Section 2 will also use
to echo unknown command names:

- bytes 0x20–0x7E are written as themselves, except `\` (written `\\`), `'` and `"` (written
  `\x27` and `\x22`); every other byte is written `\xHH` (lowercase hex);
- at most 32 bytes are shown; if there are more, `...` is appended, so the result, quotes
  included, is at most 133 characters;
- the result is quoted with `'`: `'\x0d'` for a CR.

`ErrorText.error(String)` builds an `ErrorValue` from text and rejects any character outside
printable ASCII, so text that bypassed `show` fails in tests rather than on the wire.

**Which rule wins when one byte breaks two.** Checks for each byte run in this order; the first
that fails decides kind and offset:

1. `VALUE_TOO_LARGE`, if the byte would be number `maxValueBytes + 1` of its top-level item.
2. In `LINE` and `INLINE`: `LINE_TOO_LONG`, if the byte is content (not the ending CR or LF) and
   the content limit is already reached. So a NUL or a quote past the limit is `LINE_TOO_LONG`.
3. In `LINE_LF`, `NUM_LF`, `BULK_CR`, `BULK_LF`, `INLINE_LF`: `BAD_LINE_END` for anything but the
   expected byte. So in an inline line `\r"` is `BAD_LINE_END`, not `INLINE`.
4. The state's own rule: `BAD_TYPE`, `BAD_NUMBER`, `BAD_LENGTH`, `TOO_DEEP` (checked at the `*`
   byte, before its count is read, so `*0` and `*-1` at depth 33 fail too), `INLINE`.
5. `CROSS_PROTOCOL`, at the byte that ends the first word (a space, tab, CR or LF). A CR or LF is
   not content and breaks no other rule. A space or tab is content, so if it is past the line limit
   (possible only after about 64 KiB of leading spaces), rule 2 wins and the error is
   `LINE_TOO_LONG`.

Within a number:

- Lengths: after `-` only `1` may follow; `0` is `BAD_NUMBER` (`-0`), `2`–`9` is `BAD_LENGTH`
  (below -1), CR or anything else is `BAD_NUMBER`. After `-1`, a digit is `BAD_LENGTH` and
  anything but CR is `BAD_NUMBER`. After a leading `0`, a digit is `BAD_NUMBER`. A digit that
  would exceed the limit is `BAD_LENGTH` at that digit.
- **`$-` inside a request:** `BAD_LENGTH` at the offset of the `-`, reason `invalid bulk length`.
  So `$-1\r\n` in a command fails at the `-`, before the `1` arrives.
- `*-` at the top level of a request is allowed (it may be the skipped `*-1`).
- A bare LF anywhere in a number is `BAD_LINE_END`; any other non-digit is `BAD_NUMBER`.

What the caller sees:

- Every value completed before the bad byte has already been returned by earlier `next` calls
  (invariant 1 covers this too). The call that reads the bad byte throws.
- After a throw the parser is `FAILED`. Every later `next` throws `IllegalStateException` whose
  cause is the original exception, without reading the buffer. There is no reset: framing is lost,
  because the parser cannot know where the next value begins.
- **The connection cannot continue.** Both servers do what Redis does: after every reply for
  commands before the error has been sent (ADR-003's ordering), send
  `-ERR Protocol error: <reason>\r\n`, then close the connection. The exception provides this
  reply as an `ErrorValue`.
- End of input in the middle of a value is not a parser error. The server asks
  `hasPartialValue()` when the client closes, and drops the partial command; it still writes the
  replies of the commands before it, then closes (ADR-002, section 6, as corrected in step 2.4). Some bytes of a command
  were received; no part of it executed. `hasPartialValue()` is true whenever at least one byte
  of an unfinished top-level item has been consumed (an inline line included, section 5), and
  false after a failure.
- In `REPLY` mode (tests, clients), any exception is a test failure or a broken connection.

### 10. Encoder

- Writes the canonical form (section 3) of any `RespValue`.
- **No recursion.** `encodedLength` and `encode` walk the value with an explicit stack of
  element iterators, so their Java stack use does not grow with nesting depth; their heap use is
  one iterator per open level. A test encodes a value nested 100,000 levels deep.
- `encodedLength` returns a `long`, because a value can exceed 2 GiB in total. `encode(v, out)`
  checks `out.remaining()` first and throws `BufferOverflowException` without writing anything if
  it is too small. `encode(v)` returns a new array and throws `IllegalArgumentException` if the
  value cannot fit in one.

### 11. API sketch

```java
// protocol module, package io.github.garima24112000.strata.protocol
public sealed interface RespValue permits SimpleString, ErrorValue, IntegerValue,
        BulkString, NullBulkString, ArrayValue, NullArray { }

public record RespLimits(int maxBulkLength, int maxArrayCount, long maxValueBytes,
                         int maxDepth, int maxLineLength) {
    public static RespLimits defaults();
}

public final class RespParser {          // one per connection; not thread-safe
    public static RespParser forRequests(RespLimits limits);
    public static RespParser forReplies(RespLimits limits);

    /** Reads from in.position() up to in.limit(). Returns the next complete value and leaves
     *  in.position() just after it; or consumes every remaining byte, keeps the partial value,
     *  and returns null. Throws RespProtocolException on malformed input, leaving in.position()
     *  at the bad byte; afterwards always throws IllegalStateException. Never keeps a
     *  reference to in. */
    public RespValue next(ByteBuffer in) throws RespProtocolException;

    public boolean hasPartialValue();     // for end of input
    public long offset();                 // bytes consumed so far
}

public final class RespProtocolException extends Exception {
    public Kind kind();  public long offset();  public String reason();
    public ErrorValue toReply();          // "ERR Protocol error: <reason>"
}

public final class RespEncoder {
    public static long encodedLength(RespValue v);
    public static void encode(RespValue v, ByteBuffer out); // BufferOverflowException if too small
    public static byte[] encode(RespValue v);
}

public final class ErrorText {
    public static String show(byte... clientBytes);  // escaped, capped, quoted
    public static ErrorValue error(String text);     // printable ASCII only
}
```

Section 2, virtual-thread server (one virtual thread per connection, blocking I/O):

```
buf = ByteBuffer.allocate(16 KiB)                     // reused for the connection's life
loop:
    n = channel.read(buf)  (blocking)                  // or InputStream.read into buf's array
    if n == -1: close (quietly; hasPartialValue() only decides whether to log)
    buf.flip()
    while ((v = parser.next(buf)) != null): hand v to the executor in order
    buf.clear()                                        // safe: nothing refers to buf (invariant 5)
on RespProtocolException e: queue e.toReply() after earlier replies, flush, close
```

Section 3, event loop (NIO selector, one buffer per connection):

```
on readable:
    channel.read(conn.in); conn.in.flip()
    while conn.output is under its cap and (v = parser.next(conn.in)) != null: submit v
    conn.in.compact()                                  // unread bytes stay in conn.in
    if conn.output is at its cap: stop read interest until it drains,
       then resume by calling next on conn.in before reading the socket again
on RespProtocolException: as above, then cancel the key after the error reply is written
```

Both servers write replies with `RespEncoder` into their output buffer. Because `next` stops after
each value, the event loop can stop taking commands when its output buffer is full without losing
any input.

**Capping the output buffer does not bound commands waiting for commit.** A command whose reply is
held back until the commit point reaches it (ADR-003) occupies no output space yet, so a client
can pipeline many writes whose replies are all pending. The per-connection limit on unanswered
commands is decided in ADR-002/ADR-003 at step 2.1; it is an open question in
[the decision log](../decision-log.md).

## Consequences

- Easier: both servers share one parser with one test suite; input buffers can be small and
  reused; a slow or hostile client cannot make the parser do quadratic work or allocate memory it
  has not sent.
- Harder: the state machine has eleven states and a frame stack; a bug in a rarely hit transition
  (for example CR as the last byte of a piece) would only show under particular splits. The test
  plan is built around this.
- Given up: zero-copy payloads (one copy per payload byte); recovery after a protocol error (the
  connection is closed, as in Redis); parsing `+`-signed or zero-padded lengths (Redis rejects
  them too); values between 64 MiB and Redis's 512 MB; quoted inline arguments.

## Failure modes

| What goes wrong | What happens |
|---|---|
| Client sends malformed bytes | `RespProtocolException` at the bad byte; earlier commands still answered; error reply; connection closed. |
| Client declares a huge bulk or count and sends nothing | Within the limit: a 16 KiB array at most, or a 16-slot list; nothing more until bytes arrive. Over the limit: error at the digit that crosses it. |
| Client sends a valid but enormous request slowly | Memory grows with bytes received, at most 2× plus 16 KiB, up to the 128 MiB per-value cap. Server-wide memory limits are the server's job (Section 12). |
| Client nests arrays deeply | `REQUEST`: impossible, a nested `*` is `BAD_TYPE`. `REPLY`: `TOO_DEEP` at depth 33. |
| A browser is tricked into sending HTTP to the port | The `POST` or `Host:` line fails as `CROSS_PROTOCOL`; the connection closes before the body is read as commands. A `GET` request line itself reaches the command layer as a command named `GET`, as in Redis. |
| Client closes in the middle of a command | Not an error; the partial command never runs. |
| Caller reuses the parser after an error | `IllegalStateException`; no further bytes read. |
| Client input is echoed in an error | Only through `ErrorText.show`; never raw bytes, never more than 32 of them. |
| A parser bug drops or reorders a value under some split | Caught by the split tests (below), not in production. |

## How it is tested

Part B (parser, encoder, example tests, exhaustive split test, planted P8) and step 1.3
(properties, time limits, and the planted-bug check). Tests live in `protocol`. The temporary
JUnit smoke test from step 1.1 was deleted in part B and the temporary jqwik smoke property in
step 1.3. Every property runs 10,000 tries (the plan's Day 1 check), with generators that include:
empty and 1-byte pieces, cuts at every structural position (inside a number, between CR and LF, at
payload boundaries), bulk payloads with all 256 byte values including CR and LF, empty strings and
arrays, nulls, nesting to the depth limit and past it, and the integers `0`, `±1`,
`Long.MIN_VALUE`, `Long.MAX_VALUE`.

### Part B: example tests (JUnit)

- One golden test per type against the spec's own examples (for example `$0\r\n\r\n`, `*0\r\n`,
  `$-1\r\n`, `*-1\r\n`, `:-123\r\n`), in both directions.
- One test per row of the error table, asserting kind and offset; each limit at exactly its value
  (accepted) and one above (rejected); CR not counted toward line limits.
- Over-long numbers: a 20-digit integer, a 30-digit length, an 8-digit count each fail with the
  kind and offset of section 9.
- Each "which rule wins" case of section 9, including `$-` in a request and the value limit
  reached inside a payload.
- `REQUEST` mode: `$-1` in a command, `*` inside a command, `*0`/`*-1` skipped, and inline:
  words, tabs, empty and blank lines, bare LF, CR not before LF, quotes, NUL, line limit,
  `POST`/`Host:` in any case, `hasPartialValue()` during a partial line.
- `ErrorText`: every byte value 0x00–0xFF, the 32-byte cap, and that `error` rejects non-printable
  text; every `RespProtocolException` reason passes `ErrorText.error`.
- Failed parser: the next call throws `IllegalStateException` and the buffer position does not move.
- End of input mid-value: `hasPartialValue()` is true; after a full value it is false.
- Several values in one buffer come out in order with the position at each boundary; a returned
  value is unchanged after its input buffer is overwritten; all 256 byte values survive a round
  trip.
- Allocation: declare a 64 MiB bulk and send 10 bytes; the parser's retained capacity (a
  package-private test hook) is at most 16 KiB, and the thread's allocated bytes
  (`com.sun.management.ThreadMXBean`) grow by less than 1 MiB.
- Encoder: `SimpleString`/`ErrorValue` with CR or LF cannot be built; `encodedLength` equals the
  bytes written; a too-small buffer is left untouched; a value nested 100,000 deep encodes.
- The worked example below, as a test that checks the state after each piece through a
  package-private state view.
- **Exhaustive split test.** A fixed set of short streams covering every type, every error kind
  and inline commands (the test asserts that every kind is covered). For each: the unsplit outcome
  (values, then error kind and offset or a partial value) is compared with every one-cut split,
  every two-cut split, and one byte at a time. Each piece is copied into a reused buffer that is
  overwritten after use, so the same test checks invariant 5.

### Step 1.3: properties (jqwik)

All in `RespProperties`, 10,000 tries each:

| Property | Checks |
|---|---|
| `encodeThenParseGivesTheValueBack`: encode then parse (`REPLY`), whole and cut, gives an equal value | identity |
| `cutStreamsGiveTheSameValues`: concatenated encodings of a list of values, cut at generated points, give the same list | invariants 1, 3 |
| `parserAgreesWithTheReference`: the parser, fed in pieces, gives what the reference parser gives for the whole stream: values, then the same error kind and offset, or the same partial state. Both modes; default limits and tight ones; valid, mutated (a byte changed, inserted or deleted, or the stream truncated) and random streams | invariant 1 for errors; this ADR's rules, read independently |
| `severalValuesInOneBufferComeOutInOrder`: several values in one buffer plus a partial one come out one per call, in order, the position at each boundary; the rest completes the last value | invariant 3 |
| `returnedValuesSurviveBufferReuse`: after every `next`, every consumed byte of the input buffer is overwritten with random bytes; every value returned so far is unchanged | invariant 5 |
| `eachByteIsExaminedOnce`: however the input is cut (one byte at a time included), each consumed byte is examined exactly once (test hook `bytesExamined`) | invariant 2 |
| `commandsRoundTripAsArraysAndInline`: generated commands (`REQUEST`), as arrays and as inline lines, with skipped `*0`, `*-1` and blank lines, give arrays of bulk strings | scope |

The **reference parser** (`ReferenceParser`, test code) is written from this ADR's sections 4 to 9,
not from `RespParser`: recursive descent over the whole input, no state kept between calls,
integers checked with `BigInteger`. Every byte goes through one accessor that applies the
value-size limit first and reports the end of the input, so the first rule broken in the stream
wins. `ReferenceParserTest` checks it on every stream of the exhaustive split test.

**Generators reach the edges, and prove it.** Each property records jqwik statistics and fails
(jqwik coverage checks) if an edge it is meant to cover was never generated: every error kind in
each mode where it can occur, a partial item in each mode, each value edge named above (the edge
integers, empty and null values, payloads holding CR, LF and all 256 byte values, nesting exactly at
the depth limit), and cuts between CR and LF, inside a number, right after a type byte, at the start, inside and at the
end of a payload, inside a line, between values, empty pieces and one byte per piece.

**Seeds and replay.** Each run uses a new random seed, also after a failure. A failing property
prints its seed and the command that replays it (`-PjqwikSeed=<seed>`, read by a jqwik hook,
`PropertyLimitsHook`). A failing input found by a property becomes a permanent example test.

**Time limits.** Every test has one, so a parser that loops forever fails instead of hanging the
build: 30 s for each JUnit Jupiter test, run in a separate thread so that a loop that never checks
for interruption still fails; 10 s for each property try, whose parser work runs on a worker thread
(`TryTimeLimit`; jqwik has no time limit of its own and keeps its per-property state in
thread-locals); 5 minutes for a whole property; 20 minutes for a module's whole test task.

### Planted parser bugs

Each planted bug is a patch file in `scripts/planted/`, listed in `scripts/planted/bugs.tsv` with
the test that must fail. Planted bugs are never committed to the code and never counted as real
bugs. `scripts/planted.sh` checks them all, repeatably:

1. It refuses a dirty working tree and checks out HEAD in a temporary worktree.
2. The unpatched code must pass the test tasks used, with nothing failed, skipped or aborted.
3. Each patch is applied alone to a clean copy and the module's tests are run. The bug is caught
   only if the named test FAILED (for P10, on a time limit). A compile error is not a catch. A patch
   that no longer applies, a missing report or an overlong run is an error.
4. It prints a table (bug, caught or MISSED, by which test) and exits non-zero if any bug is not
   caught.

It is slow (one Gradle run per bug), so it is not part of `scripts/ci.sh`. It must pass before a
section closes. When the parser changes, a patch that no longer applies is remade so that the bug
still means the same thing. P8 was first planted as a commit and reverted (step 1.2 part B); it is
now a patch like the rest.

| Planted bug | Must fail |
|---|---|
| P1. The partial number is reset at the end of each piece (lost `magnitude`) | `cutStreamsGiveTheSameValues` |
| P2. CR as the last byte of a piece is treated as a complete line end; the LF that starts the next piece is read as a type byte | `cutStreamsGiveTheSameValues` |
| P3. Off by one when a bulk payload crosses a piece boundary | `cutStreamsGiveTheSameValues` |
| P4. The line length counters restart with each piece, so an overlong line split in two is accepted | `parserAgreesWithTheReference` |
| P5. When a buffer holds two values, the second is dropped (position set to limit after a value) | `severalValuesInOneBufferComeOutInOrder` |
| P6. A bulk string is returned as a slice of the input buffer | `returnedValuesSurviveBufferReuse` |
| P7. `Long.MIN_VALUE` overflows (positive accumulation) | `encodeThenParseGivesTheValueBack` |
| P8. The payload array is allocated at the declared length | `AllocationTest.aDeclared64MiBBulkWithTenBytesHoldsAtMost16KiB` |
| P9. An unfinished line is rescanned from its first byte on each call | `eachByteIsExaminedOnce` |
| P10. A payload copy makes no progress at the value-size limit, so the parser loops forever | `parserAgreesWithTheReference`, on its time limit |

## Worked example: `SET key value` in three pieces

The command is 33 bytes:

```
offset  0  1  2  3  4  5  6  7  8  9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28 29 30 31 32
byte    *  3 CR LF  $  3 CR LF  S  E  T CR LF  $  3 CR LF  k  e  y CR LF  $  5 CR LF  v  a  l  u  e CR LF
```

Pieces: **A** = offsets 0–14 (ends in the middle of the length line `$3\r\n`, after the digit),
**B** = 15–20 (ends between CR and LF), **C** = 21–32. Mode `REQUEST`.

**Call 1, `next(A)`** (15 bytes):

| Offset | Byte | Transition |
|---|---|---|
| 0 | `*` | `START` → `NUM` (ARRAY_LEN) |
| 1 | `3` | magnitude 3 |
| 2–3 | CR LF | `NUM_LF` → count 3 → push frame {want 3, items []} → `START` |
| 4–7 | `$3` CR LF | `NUM` (BULK_LEN) → length 3 → `BULK` {declared 3, capacity 3, filled 0} |
| 8–10 | `SET` | one copy of 3 bytes → `BULK_CR` |
| 11–12 | CR LF | complete(Bulk "SET") → frame items [SET] (1 of 3) → `START` |
| 13 | `$` | `NUM` (BULK_LEN) |
| 14 | `3` | magnitude 3, 1 digit |

Returns null. Buffer fully consumed (position = limit). State kept:
`NUM {kind BULK_LEN, sign +, magnitude 3, 1 digit}`; stack `[frame {want 3, items [SET]}]`;
offset 15. No reference to piece A. (Had the length been `$12` cut after the `1`, the state would
be `magnitude 1`, and the `2` from the next piece would make it 12.)

**Call 2, `next(B)`** (6 bytes):

| Offset | Byte | Transition |
|---|---|---|
| 15 | CR | `NUM` → `NUM_LF` |
| 16 | LF | length 3 → `BULK` {declared 3, filled 0} |
| 17–19 | `key` | copy 3 bytes → `BULK_CR` |
| 20 | CR | `BULK_LF` |

Returns null. State kept: `BULK_LF {payload "key"}`; stack `[frame {want 3, items [SET]}]`;
offset 21.

**Call 3, `next(C)`** (12 bytes):

| Offset | Byte | Transition |
|---|---|---|
| 21 | LF | complete(Bulk "key") → items [SET, key] (2 of 3) → `START` |
| 22–25 | `$5` CR LF | → `BULK` {declared 5} |
| 26–30 | `value` | copy 5 bytes → `BULK_CR` |
| 31–32 | CR LF | complete(Bulk "value") → items full → pop → complete(Array) → stack empty |

Returns `Array[Bulk "SET", Bulk "key", Bulk "value"]`; position = 33 (end of C); state `START`;
`hasPartialValue()` false. A fourth call on the empty buffer returns null.

Fed one byte at a time, the same input takes 33 calls: 32 return null and the last returns the
same array; each byte is read once. Fed as one piece, the first call returns the array.

## Decisions taken on the step 1.2 open questions (owner, 2026-12-16)

- **Q1, inline commands: yes, minimal**, as in section 5. Reason: `redis-benchmark` sends
  `PING\r\n` inline in its default run and with `-t ping`, and the plan's Day 3 benchmark uses it.
- **Q2, `*0` and `*-1` from a client: skipped silently**, as Redis does.
- **Q3, limits: 64 MiB per bulk string, 128 MiB per value**; 2^20 elements, depth 32 for replies
  and 64 KiB lines unchanged. Reasons in section 8. This rejects values Redis accepts.
- **Q4, numbering: a separate ADR-008**, since parsing is independent of connection handling
  (ADR-001) and the I/O model (ADR-002).
