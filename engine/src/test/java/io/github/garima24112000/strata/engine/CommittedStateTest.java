package io.github.garima24112000.strata.engine;

import static io.github.garima24112000.strata.engine.Cmd.bytes;
import static io.github.garima24112000.strata.engine.Cmd.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The in-memory store: the shared contract, and its own apply and volatile set (ADR-009, sections 3a, 4 and 7). */
class CommittedStateTest extends CommittedStoreContract {
    @Override
    CommittedStore newStore() {
        return new CommittedState();
    }


    @Test
    void anExpireForAMissingEntryIsABug() {
        CommittedState state = new CommittedState();
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> state.apply(1, new Effect.Expire(key("k"), 1000)));
        assertTrue(e.getMessage().contains("found no committed entry"), e.getMessage());
    }

    @Test
    void theVolatileSetHoldsExactlyTheEntriesWithAnExpiry() {
        CommittedState state = new CommittedState();
        state.apply(1, new Effect.Put(key("a"), bytes("1"), 100));
        state.apply(1, new Effect.Put(key("b"), bytes("2"), 200));
        state.apply(1, new Effect.Put(key("c"), bytes("3"), Expiry.NONE));
        assertEquals(2, state.volatileCount());
        state.apply(1, new Effect.Expire(key("c"), 300)); // gains an expiry
        state.apply(1, new Effect.Expire(key("a"), Expiry.NONE)); // PERSIST
        assertEquals(2, state.volatileCount());
        state.apply(1, new Effect.Put(key("b"), bytes("2b"), Expiry.NONE)); // a plain SET clears it
        assertEquals(1, state.volatileCount());
        state.apply(1, new Effect.Put(key("c"), bytes("3b"), 400)); // replaced, still one
        assertEquals(1, state.volatileCount());
        assertEquals(400, CommittedState.at(state.raw(key("c"))));
        state.apply(1, new Effect.Delete(key("c")));
        assertEquals(0, state.volatileCount());
        assertEquals("", state.checkVolatileSet());
        assertEquals("1", Cmd.text(CommittedState.value(state.raw(key("a")))));
        assertEquals(Expiry.NONE, CommittedState.at(state.raw(key("a"))));
    }

    @Test
    void anExpireKeepsTheValueAndAPutWithAPassedExpiryIsStored() {
        CommittedState state = new CommittedState();
        state.apply(1, new Effect.Put(key("k"), bytes("v"), 5)); // already passed at any later time: stored (E-1)
        state.apply(1, new Effect.Expire(key("k"), 50));
        assertEquals("v", Cmd.text(CommittedState.value(state.raw(key("k")))));
        assertEquals(50, CommittedState.at(state.raw(key("k"))));
    }
}
