package io.github.garima24112000.strata.protocol;

import static io.github.garima24112000.strata.protocol.TestSupport.bytes;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

/**
 * ADR-008 invariant 6: a declared length is a number, not a size to allocate. Guards planted bug P8.
 * The retained-capacity hook is the main check; the per-thread allocation counter (HotSpot's
 * com.sun.management.ThreadMXBean) is a cross-check that also covers the array-count case.
 */
class AllocationTest {
    private static final long ONE_MIB = 1 << 20;

    private static long allocatedByThisThread() {
        return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean()).getCurrentThreadAllocatedBytes();
    }

    @Test
    void aDeclared64MiBBulkWithTenBytesHoldsAtMost16KiB() throws RespProtocolException {
        // warm up so class loading and JIT work are not counted below
        RespParser.forRequests(RespLimits.defaults()).next(ByteBuffer.wrap(bytes("*1\r\n$3\r\nabc\r\n")));

        RespParser p = RespParser.forRequests(RespLimits.defaults());
        ByteBuffer input = ByteBuffer.wrap(bytes("*1\r\n$67108864\r\n0123456789"));
        long before = allocatedByThisThread();
        assertNull(p.next(input));
        long allocated = allocatedByThisThread() - before;

        assertTrue(p.retainedCapacity() <= RespParser.INITIAL_PAYLOAD_CAPACITY,
                "retained " + p.retainedCapacity() + " bytes for 10 received");
        assertTrue(allocated < ONE_MIB, "allocated " + allocated + " bytes for 10 received");
    }

    @Test
    void aDeclaredMillionElementArrayAllocatesAlmostNothing() throws RespProtocolException {
        RespParser.forReplies(RespLimits.defaults()).next(ByteBuffer.wrap(bytes("*1\r\n:1\r\n")));

        RespParser p = RespParser.forReplies(RespLimits.defaults());
        ByteBuffer input = ByteBuffer.wrap(bytes("*1048576\r\n:1\r\n"));
        long before = allocatedByThisThread();
        assertNull(p.next(input));
        long allocated = allocatedByThisThread() - before;

        assertTrue(allocated < ONE_MIB, "allocated " + allocated + " bytes for one element");
    }

    @Test
    void payloadCapacityGrowsWithTheBytesReceived() throws RespProtocolException {
        RespParser p = RespParser.forReplies(RespLimits.defaults());
        p.next(ByteBuffer.wrap(bytes("$1000000\r\n")));
        long received = 0;
        byte[] chunk = new byte[40_000];
        for (int i = 0; i < 10; i++) {
            p.next(ByteBuffer.wrap(chunk));
            received += chunk.length;
            long capacity = p.retainedCapacity();
            assertTrue(capacity <= Math.max(RespParser.INITIAL_PAYLOAD_CAPACITY, 2 * received),
                    "capacity " + capacity + " after " + received + " bytes");
            assertTrue(capacity >= received);
        }
    }
}
