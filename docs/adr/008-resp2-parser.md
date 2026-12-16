# ADR-008: RESP2 parser and encoder

- Status: Proposed
- Date: 2026-12-16
- Step: 1.2 (part A: design note; no code yet)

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
  not apply to Strata).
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
    1 KiB reads is re-parsed up to 1,024 times, about 512 MiB of scanning. A client can cause this on purpose by sending
    slowly. The whole unfinished value must stay buffered contiguously, so the server's input
    buffer grows to the largest value (up to the bulk limit), and the bytes are copied when the
    buffer grows or is compacted.
  - Against: "incomplete" and "malformed" must be told apart at every point; mistakes there are
    the classic split-dependent bug.
- **A2, explicit state machine (chosen).** Each byte is consumed exactly once, moving a small
  automaton between states; what is needed later is kept in fields, not re-read.
  - For: linear work however the input is split; the caller's buffer can be reused after every
    call; the parser decides validity byte by byte, so errors do not depend on where reads end.
  - Against: more code and more states, each a place for a bug. The property tests below exist to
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
  counted limit rather than a `StackOverflowError`.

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
  inline command if question Q1 is decided yes. The result has the same type as an ordinary array
  value, so the command layer sees one shape. `*0` and `*-1` from a client are skipped without a
  value and without a reply, as Redis does (question Q2).
- The encoder writes every RESP2 value in canonical form (below). "Encode then parse is identity"
  is claimed for `REPLY` mode on every value within the limits.
- Not in scope: RESP3, the `HELLO` command, the meaning of commands, and the server's I/O.

### 2. Value model

- `RespValue` is a sealed interface with seven immutable records or final classes:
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
- `ArrayValue` holds an unmodifiable list of elements.

### 3. Canonical encoding

- Integers: optional `-`, then `0` or digits without a leading zero. No `+`.
- Lengths and counts: `-1` (nulls only) or `0` or digits without a leading zero.
- Every line ends in `\r\n`; a bulk payload is followed by `\r\n`.

### 4. Grammar the parser accepts

- Integer line (`:`): `0`, or an optional `+` or `-` followed by digits that do not start with
  `0`. The spec allows a `+`; Strata accepts it in replies even though it never writes one. `-0`,
  `+0`, leading zeros and an empty value are errors. The value must fit in a signed 64-bit long,
  `-9223372036854775808` included.
- Length and count lines (`$`, `*`): `-1`, `0`, or digits without a leading zero; no `+`. This is
  the same set `string2ll` accepts for Redis, restricted to `>= -1` (Redis's own lower bound for
  bulk lengths is 0 for clients).
- Simple string and error lines: any bytes except CR and LF, then CRLF.
- CR must be followed by LF, everywhere. A bare LF is an error, except in inline commands (Q1).
- After a bulk payload of exactly the declared length, the next two bytes must be CR and LF.

### 5. The state machine

States (the parser is in exactly one):

| State | Waiting for | Kept fields |
|---|---|---|
| `START` | a type byte | none |
| `NUM` | digits of an integer, bulk length or array count, or CR | `kind` (INT, BULK_LEN, ARRAY_LEN), `sign`, `magnitude`, `lineLen` |
| `NUM_LF` | LF ending a number line | the finished number and its `kind` |
| `LINE` | bytes of a simple string or error, or CR | `kind` (SIMPLE, ERROR), growable line buffer |
| `LINE_LF` | LF ending that line | the line buffer |
| `BULK` | payload bytes | `declared`, payload array, `filled` |
| `BULK_CR` | CR after the payload | the payload |
| `BULK_LF` | LF after the payload | the payload |
| `INLINE`, `INLINE_CR` | inline command bytes (only if Q1 is yes) | line buffer, `lineLen` |
| `FAILED` | nothing; terminal | the `RespProtocolException` |

Also kept, whatever the state:

- `stack`: one frame per open array, holding its declared count and the elements so far.
- `offset`: total bytes consumed since the parser was created. Error offsets and limits use it.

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

 Any byte not allowed by the current state (and any limit exceeded) -> FAILED.
```

`REQUEST` mode differences:

- At the top level (empty stack), `START` accepts only `*`; any other byte starts `INLINE` if Q1
  is yes, and is an error otherwise.
- `*0` and `*-1` at the top level go back to `START` without returning a value (Q2).
- With a frame open, `START` accepts only `$`, and the `$` line must not be `-1`. So the depth is
  always 1 and the elements are always non-null bulk strings.

Each transition depends only on the current state, its fields and the one byte being read. No
state ever needs to look at a byte after the current one: a value is complete when its final LF
is consumed. That is what makes splitting irrelevant (invariant 1).

### 6. Invariants

1. **Split independence.** For any byte sequence and any way of cutting it into pieces (including
   empty pieces and one byte per piece), calling `next` until it returns null on each piece in turn
   yields the same sequence of values, and then the same error (same kind, same offset) or none,
   as giving the whole sequence in one piece. Reason: the parser is a deterministic function of
   the bytes read so far (section 5); a piece boundary only pauses it between two bytes.
2. **No rescanning; linear work.** Every input byte is read from the caller's buffer exactly once
   (singly, or in one bulk copy for payloads). Per-byte work is constant, except payload array
   growth, which doubles and so costs at most one extra copy per payload byte in total. Total work
   is O(bytes + calls), whether the input arrives in one piece or one byte at a time.
3. **Several values per buffer, in order; leftovers kept.** `next` returns the first complete
   value and leaves the buffer's position just after its last byte, so later values are still in
   the caller's buffer and come out, in order, from later calls. If the buffer ends inside a value,
   `next` consumes those bytes into its own state (section 5), returns null, and finishes the value
   from the next piece.
4. **Bytes, not text.** Payloads and lines are copied byte for byte. Any byte 0x00–0xFF may appear
   in a bulk string, including CR, LF and invalid UTF-8.
5. **Returned values do not change when the input buffer is reused.** Every returned value owns its
   bytes (section 2). After `next` returns, the caller may overwrite, compact or free its buffer.
6. **No allocation ahead of data.** A declared bulk length or array count is a number, not a size
   to allocate. A bulk payload array starts at `min(declared, 16 KiB)` and doubles as bytes arrive,
   never above `declared`; so its capacity is at most `max(16 KiB, 2 × bytes received)`. An array's
   element list starts at `min(count, 16)` and grows the same way.
7. **After a failure, nothing more.** Once `FAILED`, every later call throws (section 8).

### 7. Limits for hostile input

All limits are fields of a `RespLimits` record passed to the parser, so tests can use small
values. Defaults:

| Limit | Default | Error when | Reason |
|---|---|---|---|
| Bulk string length | 512 MiB (536,870,912) | the digit that makes the declared length exceed it | Redis's default `proto-max-bulk-len`, so a value that Redis accepts is not rejected for size (Q3). Allocation still follows the data (invariant 6). |
| Array count | 1,048,576 (2^20) | the digit that makes the count exceed it | Redis allows `INT_MAX`. Each element costs an object even when empty, several times its 6 wire bytes (an estimate, not measured), so 2^20 bounds that at tens of MiB. It allows an `MSET` of 524,287 pairs; the plan caps batch-record size separately (Day 6). |
| Total bytes of one value | 1 GiB | the byte that would make the current value's consumed bytes exceed it | Without it, 2^20 elements × 512 MiB is unbounded. Equals Redis's default `client-query-buffer-limit`. |
| Nesting depth | `REQUEST`: 1 (structural); `REPLY`: 32 | the `*` that would open frame 33 | The planned command set's replies are flat arrays (depth 1); 32 leaves room. The stack is explicit, so the limit bounds frames, not the Java stack. |
| Number line length | 20 bytes after the type byte | the 21st byte | The longest valid number, `-9223372036854775808`, is 20 bytes. Matches `string2ll`'s 21-byte rejection. |
| Simple string / error / inline line length | 64 KiB (65,536 bytes) | the 65,537th byte | Redis's `PROTO_INLINE_MAX_SIZE`. Strata's own error and status replies are far shorter. |
| Integer range | signed 64-bit | the digit that overflows | The spec's range. Checked before each multiply-add, accumulating negatively so `Long.MIN_VALUE` fits. |

Each limit is checked on the byte that breaks it, so the error offset does not depend on how the
input was split. There is no limit on the number of values per buffer: the caller pulls them one at
a time.

What the parser does **not** bound: memory across many connections. That is the server's memory
accounting (plan, later sections), not this ADR.

### 8. Errors

Every error is a `RespProtocolException` with a `kind`, a message, and the stream `offset` of the
byte that made the input invalid.

| Kind | Cases | Redis's reason text (for the reply) |
|---|---|---|
| `BAD_TYPE` | `REPLY`: first byte of a value not one of `+ - : $ *`. `REQUEST` with a frame open: not `$`. `REQUEST` at top level, not `*`, inline off. | `expected '$', got 'x'` (in a frame); otherwise Strata's own: `invalid type byte` |
| `BAD_NUMBER` | empty number; a non-digit; misplaced or `+` sign in a length; leading zero; `-0`; overflow; line over 20 bytes | `invalid bulk length` / `invalid multibulk length` for lengths; Strata's own for integers |
| `BAD_LENGTH` | bulk length or array count below -1 or above its limit; `$-1` inside a `REQUEST` array | `invalid bulk length` / `invalid multibulk length` |
| `BAD_LINE_END` | CR not followed by LF; bare LF; the two bytes after a bulk payload are not CR LF | Strata's own: `expected CRLF` |
| `LINE_TOO_LONG` | simple string, error or inline line over 64 KiB | `too big inline request` for inline; Strata's own otherwise |
| `TOO_DEEP` | nesting over the depth limit | Strata's own: `nesting too deep` |
| `VALUE_TOO_LARGE` | one value over 1 GiB in total | Strata's own: `request too large` |
| `INLINE` (if Q1 yes) | NUL byte; a quote character (Q1) | `NUL byte in inline request`; Strata's own for quotes |

What the caller sees:

- Every value completed before the bad byte has already been returned by earlier `next` calls
  (invariant 1 covers this too). The call that reads the bad byte throws.
- After a throw the parser is `FAILED`. Every later `next` throws `IllegalStateException` whose
  cause is the original exception, without reading the buffer. There is no reset: framing is lost,
  because the parser cannot know where the next value begins.
- **The connection cannot continue.** Both servers do what Redis does: after every reply for
  commands before the error has been sent (ADR-003's ordering), send
  `-ERR Protocol error: <reason>\r\n`, then close the connection. The reason text uses Redis's
  string where Redis has one (table above), so clients that match on it behave the same.
- End of input in the middle of a value is not a parser error. The server asks
  `hasPartialValue()` when the client closes, and simply closes its side. Some bytes of a command
  were received; no part of it executed.
- In `REPLY` mode (tests, clients), any exception is a test failure or a broken connection.

### 9. API sketch (signatures are a sketch; part B may rename)

```java
// protocol module, package io.github.garima24112000.strata.protocol
public sealed interface RespValue permits SimpleString, ErrorValue, IntegerValue,
        BulkString, NullBulkString, ArrayValue, NullArray { }

public record RespLimits(long maxBulkLength, int maxArrayCount, long maxValueBytes,
                         int maxDepth, int maxLineLength) {
    public static RespLimits defaults();
}

public final class RespParser {          // one per connection; not thread-safe
    public static RespParser forRequests(RespLimits limits);
    public static RespParser forReplies(RespLimits limits);

    /** Reads from in.position() up to in.limit(). Returns the next complete value and leaves
     *  in.position() just after it; or consumes every remaining byte, keeps the partial value,
     *  and returns null. Throws RespProtocolException on malformed input; afterwards always
     *  throws IllegalStateException. Never keeps a reference to in. */
    public RespValue next(ByteBuffer in) throws RespProtocolException;

    public boolean hasPartialValue();     // for end of input
    public long offset();                 // bytes consumed so far
}

public final class RespEncoder {
    public static int encodedLength(RespValue v);
    public static void encode(RespValue v, ByteBuffer out); // BufferOverflowException if too small
    public static byte[] encode(RespValue v);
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
on RespProtocolException: queue the error reply after earlier replies, flush, close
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

## Consequences

- Easier: both servers share one parser with one test suite; input buffers can be small and
  reused; a slow or hostile client cannot make the parser do quadratic work or allocate memory it
  has not sent.
- Harder: the state machine has about ten states and a frame stack; a bug in a rarely hit
  transition (for example CR as the last byte of a piece) would only show under particular splits.
  The test plan is built around this.
- Given up: zero-copy payloads (one copy per payload byte); recovery after a protocol error (the
  connection is closed, as in Redis); parsing `+`-signed or zero-padded lengths (Redis rejects
  them too).

## Failure modes

| What goes wrong | What happens |
|---|---|
| Client sends malformed bytes | `RespProtocolException` at the bad byte; earlier commands still answered; error reply; connection closed. |
| Client declares a huge bulk or count and sends nothing | Within the limit: a 16 KiB array at most, or a 16-slot list; nothing more until bytes arrive. Over the limit: error at the digit that crosses it. |
| Client sends a valid but enormous value slowly | Memory grows with bytes received, at most 2× plus 16 KiB, up to the 1 GiB per-value cap. Server-wide memory limits are the server's job. |
| Client nests arrays deeply | `REQUEST`: impossible, a nested `*` is `BAD_TYPE`. `REPLY`: `TOO_DEEP` at depth 33. |
| Client closes in the middle of a command | Not an error; the partial command never runs. |
| Caller reuses the parser after an error | `IllegalStateException`; no further bytes read. |
| A parser bug drops or reorders a value under some split | Caught by the split properties (below), not in production. |

## How it is tested

Part B (parser, encoder, example tests) and step 1.3 (properties). Tests live in `protocol`; the
temporary smoke tests from step 1.1 are deleted when these replace them. Every property runs
10,000 tries (the plan's Day 1 check), with generators that include: empty and 1-byte pieces,
cuts at every structural position (inside a number, between CR and LF, at payload boundaries),
bulk payloads with all 256 byte values including CR and LF, empty strings and arrays, nulls,
nesting to the depth limit, and the integers `0`, `±1`, `Long.MIN_VALUE`, `Long.MAX_VALUE`.

### Part B: example tests (JUnit)

- One golden test per type against the spec's own examples (for example `$0\r\n\r\n`, `*0\r\n`,
  `$-1\r\n`, `*-1\r\n`, `:-123\r\n`), in both directions.
- One test per row of the error table, asserting kind and offset; each limit at exactly its value
  (accepted) and one above (rejected).
- `REQUEST` mode: `$-1` in a command, `*` inside a command, `*0`/`*-1` skipped, inline cases if Q1
  is yes.
- Failed parser: the next call throws `IllegalStateException` and the buffer position does not move.
- End of input mid-value: `hasPartialValue()` is true; after a full value it is false.
- Allocation: declare a 512 MiB bulk and send 10 bytes; the parser's retained capacity (a
  package-private test hook) is at most 16 KiB, and the thread's allocated bytes
  (`com.sun.management.ThreadMXBean`) grow by less than 1 MiB.
- Encoder: `SimpleString`/`ErrorValue` with CR or LF cannot be built; `encodedLength` equals the
  bytes written.
- The worked example below, as a test that checks the state after each piece through a
  package-private state view.

### Step 1.3: properties (jqwik)

| Property | Checks invariant |
|---|---|
| Encode then parse (`REPLY`) gives back an equal value | identity |
| Concatenated encodings of a list of values, cut at generated points, give the same list as one piece | 1, 3 |
| Valid streams mutated (one byte changed, inserted, deleted, or truncated) give the same outcome (values, then error kind and offset, or partial) whole and cut | 1 (errors) |
| Several values in one buffer plus a partial one: all complete values come out in order, the position is at the boundary, and the rest completes the last value | 3 |
| After each `next`, the whole input buffer is overwritten with random bytes; every value returned earlier is unchanged | 5 |
| Bytes fed one at a time: the count of bytes read from input (test hook) equals the input length | 2 |
| Generated commands (`REQUEST`) round-trip as arrays of bulk strings; inline commands if Q1 is yes | scope |

### Planted parser bugs the properties must catch

Each is committed alone, marked PLANTED in its message and in the journal, run through
`scripts/ci.sh` to show red, then reverted with `git revert` (the same procedure as step 1.1).
Planted bugs are never counted as real bugs.

| Planted bug | Expected to be caught by |
|---|---|
| P1. The partial number is reset at the end of each piece (lost `magnitude`) | split property |
| P2. CR as the last byte of a piece is treated as a complete line end; the LF that starts the next piece is read as a type byte | split property |
| P3. Off by one when a bulk payload crosses a piece boundary | split property; identity under cuts |
| P4. The line length counter is reset per piece, so an overlong line split in two is accepted | error-equivalence property |
| P5. When a buffer holds two values, the second is dropped (position set to limit after a value) | several-values property |
| P6. A bulk string is returned as a slice of the input buffer | buffer-reuse property |
| P7. `Long.MIN_VALUE` overflows (positive accumulation) | identity property with edge integers |
| P8. The payload array is allocated at the declared length | allocation test (example, part B) |
| P9. An unfinished line is rescanned from its first byte on each call | linear-work property |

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
| 14 | `3` | magnitude 3, lineLen 1 |

Returns null. Buffer fully consumed (position = limit). State kept:
`NUM {kind BULK_LEN, sign +, magnitude 3, lineLen 1}`; stack `[frame {want 3, items [SET]}]`;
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

## Open questions (for the owner to decide)

- **Q1. Inline commands.** Recommendation: **support them, minimally**, in `REQUEST` mode only:
  a top-level request not starting with `*` is one line ending at LF (a CR right before the LF is
  dropped); words are split on spaces and tabs; empty lines are skipped; a NUL byte, a line over
  64 KiB, or a quote character (`"` or `'`) is a protocol error, because Strata will not implement
  Redis's quoting rules; documented in compatibility.md. Why: `redis-benchmark` sends `PING\r\n`
  inline in its default run and with `-t ping` (verified above), and the plan's Day 3 benchmark
  uses redis-benchmark; telnet use also needs it. The alternative, rejecting inline, makes every
  benchmark run exclude `ping_inline`, and a forgotten flag shows as a protocol error rather than
  a number. `redis-cli` itself sends arrays (unverified), so it does not need inline.
- **Q2. `*0` and `*-1` from a client.** Recommendation: **skip silently, as Redis does** (verified
  above). The alternative is a protocol error, which is stricter but differs from Redis for no
  gain.
- **Q3. Default limits.** Recommendation: **accept the table in section 7** (512 MiB bulk, 2^20
  elements, 1 GiB per value, depth 32 for replies, 64 KiB lines). The main alternative is a much
  smaller bulk limit (for example 64 MiB), which protects memory before Strata has memory
  accounting, at the cost of rejecting values Redis would take.
- **Q4. Number.** This is ADR-008, outside the plan's ADR-001 to ADR-007. Recommendation: keep it
  separate, since parsing is independent of connection handling (ADR-001) and the I/O model
  (ADR-002).
