package io.webvisitor.contracts.util;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UuidV7Test {

    @Test
    void generatesValidUniqueRfc9562Version7Uuids() {
        long beforeMs = System.currentTimeMillis();
        Set<UUID> generated = new HashSet<>();

        for (int i = 0; i < 1_000; i++) {
            UUID uuid = UuidV7.randomUuid();
            assertEquals(7, uuid.version());
            assertEquals(2, uuid.variant());
            assertTrue(generated.add(uuid), "Duplicate UUIDv7 generated: " + uuid);
        }

        long afterMs = System.currentTimeMillis();
        UUID sample = UuidV7.randomUuid();
        long embeddedMs = (sample.getMostSignificantBits() >>> 16) & 0xFFFFFFFFFFFFL;
        assertTrue(embeddedMs >= beforeMs && embeddedMs <= afterMs + 1_000L,
                "Embedded timestamp out of range: " + embeddedMs);
    }
}
