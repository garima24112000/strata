package io.github.garima24112000.strata.protocol;

/** RESP2 null array, {@code *-1\r\n}. A value, not a Java null. */
public enum NullArray implements RespValue {
    INSTANCE;

    @Override
    public String toString() {
        return "NullArray";
    }
}
