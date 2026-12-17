package io.github.garima24112000.strata.protocol;

/**
 * One RESP2 value (ADR-008, section 2). Every implementation is immutable, and the byte-holding
 * types never expose their arrays for writing.
 */
public sealed interface RespValue
        permits SimpleString, ErrorValue, IntegerValue, BulkString, NullBulkString, ArrayValue, NullArray {
}
