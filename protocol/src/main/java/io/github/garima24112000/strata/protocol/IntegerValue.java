package io.github.garima24112000.strata.protocol;

/** RESP2 integer: a signed 64-bit value. */
public record IntegerValue(long value) implements RespValue {
}
