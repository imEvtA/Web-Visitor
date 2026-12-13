package io.webvisitor.valkey;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ValkeyKeysTest {

    @Test
    void buildsExpectedKeyFormats() {
        assertEquals(
                "page:ticket-concert-1:seats-api:019b1234",
                ValkeyKeys.pageKey("ticket-concert-1", "seats-api", "019b1234")
        );
        assertEquals(
                "dedup:ticket-concert-1:seats-api",
                ValkeyKeys.dedupKey("ticket-concert-1", "seats-api")
        );
        assertEquals("fsm:ticket-concert-1", ValkeyKeys.fsmKey("ticket-concert-1"));
        assertEquals("fsm:colors:ticket-concert-1:run-42", ValkeyKeys.fsmColorsKey("ticket-concert-1", "run-42"));
        assertEquals("fsm:queue:ticket-concert-1:run-42", ValkeyKeys.fsmQueueKey("ticket-concert-1", "run-42"));
    }

    @Test
    void rejectsNullBlankOrColonContainingSegments() {
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey(null));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey("   "));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.dedupKey("bad:target", "node"));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.pageKey("t", "", "trace"));
    }
}
