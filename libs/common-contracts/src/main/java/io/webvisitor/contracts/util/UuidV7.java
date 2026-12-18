package io.webvisitor.contracts.util;

import java.security.SecureRandom;
import java.util.UUID;

/**
 * RFC 9562 UUIDv7 generator embedding a 48-bit Unix epoch millisecond timestamp
 * and 74 bits of cryptographically strong randomness with zero external dependencies.
 */
public final class UuidV7 {

    private static final SecureRandom RANDOM = new SecureRandom();

    private UuidV7() {
    }

    public static UUID randomUuid() {
        long timestampMs = System.currentTimeMillis() & 0xFFFFFFFFFFFFL;
        long randA = RANDOM.nextInt(1 << 12);
        long msb = (timestampMs << 16) | (0x7L << 12) | randA;

        long randB = RANDOM.nextLong() & 0x3FFFFFFFFFFFFFFFL;
        long lsb = 0x8000000000000000L | randB;
        return new UUID(msb, lsb);
    }

    public static String randomUuidString() {
        return randomUuid().toString();
    }
}
