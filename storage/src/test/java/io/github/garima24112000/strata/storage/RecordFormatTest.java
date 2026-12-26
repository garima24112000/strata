package io.github.garima24112000.strata.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.garima24112000.strata.faults.PowerLossDisk;
import io.github.garima24112000.strata.faults.RecordingDisk;
import io.github.garima24112000.strata.storage.TestLog.Rec;
import io.github.garima24112000.strata.storage.TestLog.Started;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The bytes of format version 1 (ADR-004, section 1). */
class RecordFormatTest {
    private static final String FIRST = LogFormat.logName(1);
    private static final long GOLDEN_ID = 0x0123456789ABCDEFL;
    private static final int HEADER = TestLog.HEADER;
    /** The secret is the bytes 00 to 0f, the key of the SipHash paper's example. */
    private static final LogIdentity GOLDEN =
            new LogIdentity(GOLDEN_ID, 0x0706050403020100L, 0x0F0E0D0C0B0A0908L);
    private static final SegmentHeader GOLDEN_HEADER = new SegmentHeader(1, 0, GOLDEN, 0xF0E1D2C3B4A59687L);

    /** Header and records of {@code log-v1.hex}, which was made by a separate program from ADR-004's tables. */
    private static List<byte[]> golden() throws IOException {
        try (InputStream in = RecordFormatTest.class.getResourceAsStream("/log-v1.hex")) {
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII).lines().map(HexFormat.of()::parseHex).toList();
        }
    }

    private static byte[] effectsOf(byte[] record) {
        return Arrays.copyOfRange(record, 33, record.length - 12);
    }

    @Test
    void aStoredVersionOneFileIsReadAndWrittenByteForByte() throws IOException {
        List<byte[]> parts = golden();
        byte[] file = TestLog.join(parts.toArray(byte[][]::new));
        List<Rec> expected = List.of(new Rec(1, 1000, 1, effectsOf(parts.get(1))),
                new Rec(2, 1000, 2, effectsOf(parts.get(2))), new Rec(3, 1005, 1, effectsOf(parts.get(3))));

        PowerLossDisk disk = new PowerLossDisk();
        disk.put(FIRST, file);
        assertEquals(expected, TestLog.start(disk).records());

        PowerLossDisk written = new PowerLossDisk();
        try (LogWriter writer = new LogWriter(written, GOLDEN_HEADER, TestLog.SMALL,
                LogWriter.createSegment(written, GOLDEN_HEADER), List.of(), HEADER, 0, 0)) {
            writer.append(expected.get(0));
            writer.flush();
            writer.sync();
            writer.append(expected.get(1));
            writer.append(expected.get(2));
            writer.flush();
        }
        assertArrayEquals(file, written.bytes(FIRST));
    }

    @Test
    void everyChangedByteIsDetected() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        Started started = TestLog.start(disk);
        started.append(20, 3);
        byte[] good = disk.bytes(FIRST);
        int size = 45 + 20;
        for (int at = HEADER; at < HEADER + size; at++) {
            for (int flip = 1; flip < 256; flip++) {
                byte[] changed = good.clone();
                changed[at] ^= (byte) flip;
                PowerLossDisk other = new PowerLossDisk();
                other.put(FIRST, changed);
                // Records 2 and 3 were written without a sync, so nothing proves damage and all is cut.
                Started next = TestLog.start(other);
                assertEquals(List.of(), next.records(), "byte " + at + " changed by " + flip);
                assertEquals(HEADER, next.log().cut().offset());
            }
        }

        // A length that was changed so that the record ends inside its own value, where the value happens to hold
        // the checksum of the bytes before it. Only the length itself gives the change away.
        SegmentHeader file = TestLog.headerOf(good);
        LogIdentity id = file.log();
        byte[] value = new byte[60];
        ByteBuffer body = ByteBuffer.allocate(29 + 30);
        body.put((byte) 1).putLong(1).putLong(1001).putLong(0).putInt(1);
        CRC32C checksum = new CRC32C();
        checksum.update(ByteBuffer.allocate(8).putLong(0, id.logId()));
        checksum.update(body.array());
        int sum = (int) checksum.getValue();
        // The tag of the same bytes with the changed length: harder than anything damage can do.
        byte[] tagged = ByteBuffer.allocate(45).putLong(file.fileValue()).putInt(29 + 30).put(body.array(), 0, 29).putInt(sum).array();
        ByteBuffer.wrap(value).putInt(30, sum).putLong(34, Long.reverseBytes(id.tag(tagged)));
        byte[] record = TestLog.raw(file, 1, 1, 1001, 0, 1, value);
        ByteBuffer.wrap(record).putInt(0, 29 + 30);
        PowerLossDisk other = new PowerLossDisk();
        other.put(FIRST, TestLog.join(Arrays.copyOf(good, HEADER), record));
        assertEquals(List.of(), TestLog.start(other).records(), "the length was changed");
    }

    @Test
    void theLargestRecordGoesThroughTheBufferInPieces(@TempDir Path temp) throws IOException {
        int effects = LogFormat.MAX_BODY_BYTES - LogFormat.BODY_FIXED_BYTES;
        LogRecord largest = new LogRecord() {
            @Override
            public long seq() {
                return 2;
            }

            @Override
            public long time() {
                return 2000;
            }

            @Override
            public int count() {
                return 1;
            }

            @Override
            public int effectBytes() {
                return effects;
            }

            @Override
            public void writeEffects(RecordOutput out) throws IOException {
                byte[] part = new byte[1 << 20];
                int rest = effects;
                for (int i = 0; rest > 0; i++) {
                    Arrays.fill(part, (byte) i);
                    out.putBytes(rest >= part.length ? part : Arrays.copyOf(part, rest));
                    rest -= part.length;
                }
            }
        };
        try (RealDirectory real = RealDirectory.open(temp, warning -> { })) {
            RecordingDisk disk = new RecordingDisk(real);
            try (LogWriter writer = TestLog.start(disk, LogSettings.DEFAULT).writer()) {
                writer.append(Rec.of(1, 10));
                writer.append(largest);
                assertEquals(1, writer.written().seq(), "not reported before its last byte is written");
                writer.append(new Rec(3, 2000, 1, new byte[10]));
                writer.flush();
                assertEquals(3, writer.written().seq());
            }
            assertTrue(disk.calls().stream().allMatch(call -> call.bytes() <= LogFormat.BUFFER_BYTES));
        }
        try (RealDirectory real = RealDirectory.open(temp, warning -> { })) {
            List<Long> seqs = new ArrayList<>();
            OpenedLog log = WriteAheadLog.open(real, LogSettings.DEFAULT, (seq, time, count, bytes) -> {
                seqs.add(seq);
                if (seq == 2) {
                    assertEquals(effects, bytes.remaining());
                    for (int at = 0; at < effects; at += 1 << 20) {
                        assertEquals((byte) (at >> 20), bytes.get(bytes.position() + at));
                    }
                }
            });
            log.writer().close();
            assertEquals(List.of(1L, 2L, 3L), seqs);
        }
    }

    @Test
    void aRecordAboveTheLimitIsNeverWritten() throws IOException {
        PowerLossDisk disk = new PowerLossDisk();
        LogWriter writer = TestLog.start(disk).writer();
        Rec tooLarge = new Rec(1, 0, 1, new byte[LogFormat.MAX_BODY_BYTES - LogFormat.BODY_FIXED_BYTES + 1]);
        assertThrows(IllegalArgumentException.class, () -> writer.append(tooLarge));
        assertEquals(HEADER, disk.bytes(FIRST).length);
    }

    @Test
    void recordsOutOfOrderAreNeverWritten() throws IOException {
        LogWriter writer = TestLog.start(new PowerLossDisk()).writer();
        writer.append(Rec.of(1, 5));
        for (Rec wrong : List.of(Rec.of(1, 5), Rec.of(3, 5), new Rec(2, 1000, 1, new byte[5]), new Rec(2, 2000, 0, new byte[5]),
                new Rec(2, 2000, 1, new byte[4]))) {
            assertThrows(IllegalArgumentException.class, () -> writer.append(wrong), wrong::toString);
        }
        writer.append(Rec.of(2, 5));
    }

    /** A damaged length must not cost memory: it is refused by the limit, or by the end of the file. */
    @Test
    void aDamagedLengthIsFoundBeforeMemoryIsTaken() throws IOException {
        for (int length : new int[] {-1, 0, 33, LogFormat.MAX_BODY_BYTES, LogFormat.MAX_BODY_BYTES + 1, Integer.MAX_VALUE}) {
            PowerLossDisk disk = new PowerLossDisk();
            TestLog.start(disk).append(50, 1);
            byte[] bytes = disk.bytes(FIRST);
            ByteBuffer.wrap(bytes).putInt(HEADER, length);
            PowerLossDisk damaged = new PowerLossDisk();
            damaged.put(FIRST, bytes);
            Started next = TestLog.start(damaged);
            assertEquals(List.of(), next.records());
            String reason = next.log().cut().reason();
            assertEquals(length == LogFormat.MAX_BODY_BYTES ? "the file ends inside the record"
                    : "no record has a length of " + length, reason);
        }
    }

    @Test
    void aNewerVersionIsRefusedAndNothingIsChanged() throws IOException {
        for (int length : new int[] {HEADER, HEADER + 65}) {
            byte[] file = Arrays.copyOf(TestLog.join(golden().toArray(byte[][]::new)), length);
            ByteBuffer.wrap(file).putInt(8, 2);
            PowerLossDisk disk = new PowerLossDisk();
            disk.put(FIRST, file);
            StartRefusedException refused = assertThrows(StartRefusedException.class, () -> TestLog.start(disk));
            assertTrue(refused.getMessage().startsWith(FIRST + " has format version 2; this server knows versions up to 1"),
                    refused.getMessage());
            assertArrayEquals(file, disk.bytes(FIRST));
        }
    }

    @Test
    void anUnknownRecordTypeIsRefusedNotSkipped() throws IOException {
        byte[] unknown = TestLog.raw(GOLDEN_HEADER, 2, 1, 1000, 0, 1, new byte[5]);
        PowerLossDisk disk = new PowerLossDisk();
        disk.put(FIRST, TestLog.join(golden().get(0), unknown));
        StartRefusedException refused = assertThrows(StartRefusedException.class, () -> TestLog.start(disk));
        assertTrue(refused.getMessage().contains("unknown type 2"), refused.getMessage());
    }

    @Test
    void theLogIdAndTheSecretAreDifferentForEachLogAndNeverShown() throws IOException {
        PowerLossDisk one = new PowerLossDisk();
        PowerLossDisk two = new PowerLossDisk();
        Started first = TestLog.start(one);
        first.append(400, 4);
        TestLog.start(two).append(400, 4);
        LogIdentity id = TestLog.identityOf(one.bytes(FIRST));
        LogIdentity otherId = TestLog.identityOf(two.bytes(FIRST));
        assertNotEquals(id.logId(), otherId.logId());
        assertNotEquals(id.secret0(), otherId.secret0());
        assertNotEquals(id.secret1(), otherId.secret1());

        // Every kind of refusal that has seen an identity: files of two logs mixed, and a damaged record.
        List<String> shown = new ArrayList<>(List.of(id.toString(), first.log().toString(),
                SegmentHeader.decode(Arrays.copyOf(one.bytes(FIRST), HEADER)).toString()));
        String second = TestLog.logFiles(one).get(1);
        PowerLossDisk mixed = one.afterProcessCrash();
        mixed.put(second, two.bytes(second));
        DamagedLogException other = assertThrows(DamagedLogException.class, () -> TestLog.start(mixed));
        assertTrue(other.getMessage().contains("belongs to another log"), other.getMessage());
        shown.add(other.toString());
        PowerLossDisk damaged = one.afterProcessCrash();
        byte[] bytes = one.bytes(FIRST);
        bytes[100]++;
        damaged.put(FIRST, bytes);
        shown.add(assertThrows(DamagedLogException.class, () -> TestLog.start(damaged)).toString());
        for (String text : shown) {
            for (LogIdentity secret : List.of(id, otherId)) {
                assertEquals(List.of(), SecretForms.in(text.getBytes(StandardCharsets.UTF_8), secret), text);
            }
        }
    }
}
