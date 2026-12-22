package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bulk;
import static io.github.garima24112000.strata.engine.Cmd.get;
import static io.github.garima24112000.strata.engine.Cmd.incr;
import static io.github.garima24112000.strata.engine.Cmd.integer;
import static io.github.garima24112000.strata.engine.Cmd.notAnInteger;
import static io.github.garima24112000.strata.engine.Cmd.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ADR-009, section 5: Redis's strict integers, for arguments (the codec parses times and increments
 * with {@link StrictInteger}; its own test sends the same strings over the codec) and for stored
 * values ({@code INCR} of a stored value), every string of the section's lists.
 */
class IntegerParsingTest {
    /** Rejected by Redis 8.12.2 (observed) and by Strata. */
    static final List<String> REJECTED = List.of("007", " 1", "1 ", "+1", "-0", "", "-", "1e3", "0x10", "1.0", "1\n",
            "9223372036854775808", "-9223372036854775809", "00", "01", "-01", "--1", "1-", "12345678901234567890123");
    /** Accepted, with their values. */
    static final List<String> ACCEPTED = List.of("0", "1", "-1", "10", "-10", "9223372036854775807", "-9223372036854775808");

    @Test
    void onlyRedisCanonicalIntegersAreAccepted() {
        for (String text : REJECTED) {
            assertFalse(StrictInteger.isValid(Cmd.bytes(text)), "accepted: '" + text + "'");
        }
        for (String text : ACCEPTED) {
            assertTrue(StrictInteger.isValid(Cmd.bytes(text)), "rejected: '" + text + "'");
            assertEquals(Long.parseLong(text), StrictInteger.parse(Cmd.bytes(text)), text);
        }
        // As stored values: INCR fails and changes nothing, or adds one.
        try (Harness h = new Harness()) {
            Client c = h.client();
            for (String text : REJECTED) {
                c.send(set("k", text), incr("k"), get("k"));
                h.sync();
                h.stage.releaseAll();
                h.sync();
                assertEquals(List.of(Result.OK, notAnInteger(), bulk(text)), c.results().subList(c.results().size() - 3,
                        c.results().size()), "stored '" + text + "'");
            }
            for (String text : ACCEPTED) {
                if (text.equals("9223372036854775807")) {
                    continue; // overflows: CounterTest
                }
                c.send(set("k", text), incr("k"));
                h.sync();
                h.stage.releaseAll();
                h.sync();
                assertEquals(integer(Long.parseLong(text) + 1), c.results().get(c.results().size() - 1), "stored '" + text + "'");
            }
            h.sync();
        }
    }
}
