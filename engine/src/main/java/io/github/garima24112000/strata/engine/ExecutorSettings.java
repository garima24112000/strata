package io.github.garima24112000.strata.engine;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * The executor's clock and active-expiry settings (ADR-009, sections 1 and 4), and its {@code INFO} text.
 *
 * @param clock where the time comes from; {@link Clock#SYSTEM} in production
 * @param sliceSize entries sampled per expiry slice (32)
 * @param sliceInterval under load, a slice after this many commands while the last slice removed a
 *     key (8: ADR-009, section 4, the arithmetic and measurements behind it)
 * @param probeInterval under load, a slice after this many commands when the last slice removed
 *     nothing (1,024)
 * @param idleTick while idle and the last slice removed 25% or less, the time limit of the park
 *     before the next slice (100 ms)
 * @param seed the seed of the sampling's random source
 * @param log where clock jumps are reported (one line each)
 * @param info writes {@code INFO}'s reply; the server adds what the engine does not know (ADR-010, section 7)
 * @param memtables when a memtable is frozen (ADR-011, section 1); null for no memtables. That is the default until
 *     something writes them into tables and frees them
 */
public record ExecutorSettings(Clock clock, int sliceSize, int sliceInterval, int probeInterval, Duration idleTick,
        long seed, Consumer<String> log, EngineInfo.Text info, MemtableLimits memtables) {

    public static final int DEFAULT_SLICE_SIZE = 32;
    public static final int DEFAULT_SLICE_INTERVAL = 8;
    public static final int DEFAULT_PROBE_INTERVAL = 1024;
    public static final Duration DEFAULT_IDLE_TICK = Duration.ofMillis(100);

    public ExecutorSettings {
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(idleTick, "idleTick");
        Objects.requireNonNull(log, "log");
        Objects.requireNonNull(info, "info");
        if (sliceSize < 1 || sliceInterval < 1 || probeInterval < sliceInterval) {
            throw new IllegalArgumentException("slice size and interval must be positive, and the probe interval at least the interval");
        }
        if (idleTick.isNegative() || idleTick.isZero()) {
            throw new IllegalArgumentException("idle tick must be positive: " + idleTick);
        }
    }

    /** Production defaults: the system clock, a seed from the time, warnings to the platform logger. */
    public static ExecutorSettings defaults() {
        System.Logger logger = System.getLogger("strata.executor");
        return new ExecutorSettings(Clock.SYSTEM, DEFAULT_SLICE_SIZE, DEFAULT_SLICE_INTERVAL, DEFAULT_PROBE_INTERVAL,
                DEFAULT_IDLE_TICK, System.nanoTime(), message -> logger.log(System.Logger.Level.WARNING, message),
                EngineInfo.Text.ENGINE_ONLY, null);
    }

    public ExecutorSettings withClock(Clock c) {
        return new ExecutorSettings(c, sliceSize, sliceInterval, probeInterval, idleTick, seed, log, info, memtables);
    }

    public ExecutorSettings withSlices(int size, int interval, int probe) {
        return new ExecutorSettings(clock, size, interval, probe, idleTick, seed, log, info, memtables);
    }

    public ExecutorSettings withIdleTick(Duration tick) {
        return new ExecutorSettings(clock, sliceSize, sliceInterval, probeInterval, tick, seed, log, info, memtables);
    }

    public ExecutorSettings withSeed(long s) {
        return new ExecutorSettings(clock, sliceSize, sliceInterval, probeInterval, idleTick, s, log, info, memtables);
    }

    public ExecutorSettings withLog(Consumer<String> l) {
        return new ExecutorSettings(clock, sliceSize, sliceInterval, probeInterval, idleTick, seed, l, info, memtables);
    }

    public ExecutorSettings withInfo(EngineInfo.Text text) {
        return new ExecutorSettings(clock, sliceSize, sliceInterval, probeInterval, idleTick, seed, log, text, memtables);
    }

    public ExecutorSettings withMemtables(MemtableLimits limits) {
        return new ExecutorSettings(clock, sliceSize, sliceInterval, probeInterval, idleTick, seed, log, info, limits);
    }
}
