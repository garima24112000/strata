package io.github.garima24112000.strata.server;

import io.github.garima24112000.strata.protocol.ArrayValue;
import io.github.garima24112000.strata.protocol.BulkString;
import io.github.garima24112000.strata.protocol.RespEncoder;
import io.github.garima24112000.strata.protocol.RespLimits;
import io.github.garima24112000.strata.protocol.RespParser;
import io.github.garima24112000.strata.protocol.RespProtocolException;
import io.github.garima24112000.strata.protocol.RespValue;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * A plain blocking RESP2 client over a real socket, for tests. Every read has a time limit, so a
 * missing reply fails the test instead of hanging it.
 */
final class RespClient implements AutoCloseable {
    static final Duration READ_LIMIT = Duration.ofSeconds(10);

    final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final RespParser parser = RespParser.forReplies(RespLimits.defaults());
    private final ByteBuffer buffer = ByteBuffer.allocate(64 * 1024).flip();

    RespClient(InetSocketAddress address) throws IOException {
        this(address, 0);
    }

    /** {@code receiveBuffer} > 0 sets SO_RCVBUF before connecting. */
    RespClient(InetSocketAddress address, int receiveBuffer) throws IOException {
        this(address, receiveBuffer, 0);
    }

    /** {@code receiveBuffer} and {@code sendBuffer} > 0 set SO_RCVBUF and SO_SNDBUF before connecting. */
    RespClient(InetSocketAddress address, int receiveBuffer, int sendBuffer) throws IOException {
        socket = new Socket();
        if (receiveBuffer > 0) {
            socket.setReceiveBufferSize(receiveBuffer);
        }
        if (sendBuffer > 0) {
            socket.setSendBufferSize(sendBuffer);
        }
        socket.connect(address, (int) READ_LIMIT.toMillis());
        socket.setSoTimeout((int) READ_LIMIT.toMillis());
        socket.setTcpNoDelay(true);
        in = socket.getInputStream();
        out = socket.getOutputStream();
    }

    static byte[] command(String... args) {
        List<RespValue> parts = new ArrayList<>();
        for (String a : args) {
            parts.add(BulkString.ofAscii(a));
        }
        return RespEncoder.encode(ArrayValue.of(parts));
    }

    static byte[] command(byte[]... args) {
        List<RespValue> parts = new ArrayList<>();
        for (byte[] a : args) {
            parts.add(BulkString.of(a));
        }
        return RespEncoder.encode(ArrayValue.of(parts));
    }

    /** Sends several commands in one write (one packet, if they fit). */
    void send(String[]... commands) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (String[] c : commands) {
            all.write(command(c));
        }
        sendRaw(all.toByteArray());
    }

    void send(String... args) throws IOException {
        sendRaw(command(args));
    }

    void sendRaw(byte[] bytes) throws IOException {
        out.write(bytes);
        out.flush();
    }

    void sendRaw(String ascii) throws IOException {
        sendRaw(ascii.getBytes(StandardCharsets.ISO_8859_1));
    }

    /** The next reply; fails after the read limit. */
    RespValue read() throws IOException {
        while (true) {
            try {
                RespValue v = parser.next(buffer);
                if (v != null) {
                    return v;
                }
            } catch (RespProtocolException e) {
                throw new IOException("bad reply from the server", e);
            }
            buffer.clear();
            int n = in.read(buffer.array(), 0, buffer.capacity());
            if (n < 0) {
                throw new java.io.EOFException("the server closed the connection");
            }
            buffer.limit(n);
        }
    }

    /** The next reply in its canonical encoding, as text (e.g. "+OK\r\n"). */
    String readText() throws IOException {
        return new String(RespEncoder.encode(read()), StandardCharsets.ISO_8859_1);
    }

    List<String> readTexts(int n) throws IOException {
        List<String> all = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            all.add(readText());
        }
        return all;
    }

    /** True if the server has closed the connection (end of input), with nothing more to read. */
    boolean atEnd() throws IOException {
        if (buffer.hasRemaining()) {
            return false;
        }
        try {
            return in.read() < 0;
        } catch (SocketTimeoutException e) {
            return false;
        } catch (IOException e) {
            return true; // reset
        }
    }

    /** Bytes already received and not yet read, without waiting. */
    int available() throws IOException {
        return buffer.remaining() + in.available();
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
