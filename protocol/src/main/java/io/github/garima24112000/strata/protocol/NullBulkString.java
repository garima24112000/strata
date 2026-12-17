package io.github.garima24112000.strata.protocol;

/** RESP2 null bulk string, {@code $-1\r\n}. A value, not a Java null. */
public enum NullBulkString implements RespValue {
    INSTANCE;

    @Override
    public String toString() {
        return "NullBulkString";
    }
}
