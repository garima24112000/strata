package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Result;
import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.RespValue;
import io.github.garima24112000.strata.server.HistoryChecker.Op;
import java.util.List;

/**
 * What clients sent and what they were told, over one or several starts of a server on the same data (ADR-005, section 3).
 * {@link HistoryFile} writes and reads it, {@link HistoryChecker#check(History)} judges it.
 *
 * @param starts start 1 is the first of the list; it begins with nothing at seq 0
 */
record History(List<Start> starts) {

    /** What a client knows about its command. */
    enum Outcome {
        /** A success reply was released, whether or not it arrived. */
        OK,
        /** The server answered that it did not do it. It never has a seq. */
        REJECTED,
        /** It got {@code -UNCERTAIN}, or no reply was released: it may be there after a restart or not. */
        UNCERTAIN;

        static Outcome of(Command command, Result reply) {
            if (reply instanceof Result.Err e) {
                return e.text().startsWith("UNCERTAIN") ? UNCERTAIN : REJECTED;
            }
            return command instanceof Command.Set && reply.equals(Result.NIL) ? REJECTED : OK; // NX or XX was not met
        }
    }

    /** How a start of the server ended. */
    enum How {
        /** {@code kill -9}, or a process crash on the simulated disk: everything written is still there. */
        KILL,
        /** The machine lost its power. */
        POWER,
        /** The server was stopped, or nothing had happened to it when the history was written. */
        STOP
    }

    /**
     * One life of the server.
     *
     * @param limit B: how many bytes of log records may be lost at {@code everysec} (ADR-004, section 6)
     * @param fromSeq P: the last seq the server had when it began
     * @param entries each client's commands in the order it sent them
     */
    record Start(Persistence.Durability level, long limit, long fromSeq, List<Entry> entries, End end) {
    }

    /**
     * @param committed the last seq that was reported as committed
     * @param failedFrom F, or 0 if the log did not fail
     * @param syncFailed whether it was a sync that failed, and not a write
     * @param lostBytes the log bytes of the records above the next start's P, up to {@code committed}; 0 if that is not known
     * @param checkpoint K: the tables that were left held the writes up to it; 0 for no tables, or if that is not known
     */
    record End(How how, long committed, long failedFrom, boolean syncFailed, long lostBytes, long checkpoint) {
        End(How how, long committed, long failedFrom, boolean syncFailed, long lostBytes) {
            this(how, committed, failedFrom, syncFailed, lostBytes, 0);
        }

        static final End STOPPED = new End(How.STOP, 0, 0, false, 0);

        End withCheckpoint(long k) {
            return new End(how, committed, failedFrom, syncFailed, lostBytes, k);
        }
    }

    /**
     * One command.
     *
     * @param client the connection's number in the test
     * @param index its place among that client's commands
     * @param args the command as it was sent
     * @param seq the write's seq, 0 if it got none, or {@link #UNKNOWN}
     * @param position where it ran in the order, or {@link #UNKNOWN}
     * @param time the executor's time when it ran, or {@link #UNKNOWN}
     * @param sent the client's clock in nanoseconds since the run began, for people: no rule uses it
     * @param received the same for the reply, or {@link #UNKNOWN} if none arrived
     * @param reply what the client received, or null
     */
    record Entry(int client, int index, List<byte[]> args, Outcome outcome, long seq, long position, long time, long sent, long received,
            Result reply) {
        static final long UNKNOWN = -1;

        Command command() {
            return decode(args);
        }

        Op op() {
            return new Op(client, index, command(), reply, seq, position, time);
        }

        /** Whether a reply left the server, so that its promise counts. */
        boolean released() {
            return reply != null || outcome != Outcome.UNCERTAIN;
        }
    }

    /** The seq at which the log failed, as the errors after it say, or 0. */
    static long failedFrom(List<Entry> entries) {
        return entries.stream().map(Entry::reply).filter(History::tellsOfAFailure)
                .mapToLong(r -> Long.parseLong(((Result.Err) r).text().replaceAll(".*failed at seq ([0-9]+).*", "$1"))).findFirst().orElse(0);
    }

    /** The reply of a server whose log has failed. */
    static boolean tellsOfAFailure(Result reply) {
        return reply instanceof Result.Err e && e.text().contains("persistence failed at seq ");
    }

    static Command decode(List<byte[]> args) {
        return CommandCodec.decode(ArrayValue.of(args.stream().map(a -> (RespValue) BulkString.of(a)).toList()));
    }
}
