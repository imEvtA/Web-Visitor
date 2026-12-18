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
        assertEquals("fsm:traces:ticket-concert-1:run-42", ValkeyKeys.fsmTracesKey("ticket-concert-1", "run-42"));
        assertEquals("dedup:t1:n1:abc123", ValkeyKeys.dedupKey("t1", "n1", "abc123"));
        assertEquals("fsm:shared:t1:r1", ValkeyKeys.fsmSharedKey("t1", "r1"));
        assertEquals("fsm:tasks:t1:r1", ValkeyKeys.fsmTasksKey("t1", "r1"));
        assertEquals("fsm:task_visit_keys:t1:r1", ValkeyKeys.fsmTaskVisitKeysKey("t1", "r1"));
        assertEquals("fsm:visits:t1:r1", ValkeyKeys.fsmVisitsKey("t1", "r1"));
        assertEquals("fsm:queue:t1:r1:n1", ValkeyKeys.fsmNodeQueueKey("t1", "r1", "n1"));
        assertEquals("fsm:inflight:t1:r1", ValkeyKeys.fsmInflightKey("t1", "r1"));
        assertEquals("fsm:inflight_nodes:t1:r1", ValkeyKeys.fsmInflightNodesKey("t1", "r1"));
        assertEquals("fsm:visit_inflight:t1:r1", ValkeyKeys.fsmVisitInflightKey("t1", "r1"));
        assertEquals("fsm:children:t1:r1:p1", ValkeyKeys.fsmChildrenKey("t1", "r1", "p1"));
    }

    @Test
    void rejectsNullEmptyColonWhitespaceAndControlCharactersInSegments() {
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey(null));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey(""));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey("   "));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.pageKey("t", "", "trace"));

        // Colon injection across all segment positions
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.dedupKey("bad:target", "node"));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.dedupKey("target", "bad:node"));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.pageKey("t", "n", "tr:ace"));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmColorsKey("t:1", "run-1"));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmQueueKey("t1", "run:1"));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmTracesKey("t1", "run:1"));

        // Leading, trailing, embedded whitespace
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey(" target"));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey("target "));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey("tar get"));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey("tar\tget"));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey("tar\nget"));

        // ISO control characters
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey("target\u0000"));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey("tar\u0007get"));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey("tar\u001Fget"));
        assertThrows(IllegalArgumentException.class, () -> ValkeyKeys.fsmKey("tar\u007Fget"));
    }
}
