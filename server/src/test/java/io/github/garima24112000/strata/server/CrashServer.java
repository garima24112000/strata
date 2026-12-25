package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.engine.Command;
import io.github.garima24112000.strata.engine.Reply;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The server the crash harness kills (ADR-004, section 10): the production server as {@link Main} starts it, which also writes
 * each reply's seq, position, time and outcome to a file before the reply leaves. What was written to a file is still there after
 * {@code kill -9}. Arguments: that file, the size of a log file, then {@code Main}'s.
 */
final class CrashServer {
    private static final int RECORD_BYTES = 6 * Long.BYTES;
    private static final long UNNAMED = -1;

    private CrashServer() {
    }

    public static void main(String[] args) throws Exception {
        String[] options = new String[args.length - 2];
        System.arraycopy(args, 2, options, 0, options.length);
        ServerConfig config = Main.parse(options);
        config = config.withPersistence(config.persistence().withSegmentBytes(Long.parseLong(args[1])));
        FileOutputStream out = new FileOutputStream(args[0]);
        ReentrantLock lock = new ReentrantLock();
        Main.start(config, ServerLog.stderr(), cause -> System.exit(1), (connection, command, reply) -> {
            ByteBuffer record = ByteBuffer.allocate(RECORD_BYTES).putLong(connection).putLong(name(command))
                    .putLong(reply.seq()).putLong(reply.position()).putLong(reply.time())
                    .putLong(History.Outcome.of(command, reply.result()).ordinal());
            lock.lock();
            try {
                out.write(record.array()); // one write, not buffered
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                lock.unlock();
            }
        }).terminated().join();
    }

    /** A client's first command is {@code ECHO <its number>}. */
    private static long name(Command command) {
        return command instanceof Command.Echo e ? Long.parseLong(new String(e.message(), StandardCharsets.US_ASCII)) : UNNAMED;
    }

    /** What the server knew about one reply; see {@link Reply}. */
    record Replied(long seq, long position, long time, History.Outcome outcome) {
    }

    /** Each client's replies in order, without the one that named it. */
    static Map<Integer, List<Replied>> read(Path file) throws IOException {
        Map<Long, List<Replied>> byConnection = new HashMap<>();
        Map<Integer, List<Replied>> byClient = new HashMap<>();
        byte[] bytes = Files.readAllBytes(file);
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        for (int i = 0; i < bytes.length / RECORD_BYTES; i++) { // the last one may be cut
            long connection = in.readLong();
            long name = in.readLong();
            Replied replied = new Replied(in.readLong(), in.readLong(), in.readLong(),
                    History.Outcome.values()[Math.toIntExact(in.readLong())]);
            if (name != UNNAMED) {
                List<Replied> replies = new ArrayList<>();
                byConnection.put(connection, replies);
                byClient.put(Math.toIntExact(name), replies);
            } else {
                byConnection.get(connection).add(replied);
            }
        }
        return byClient;
    }
}
