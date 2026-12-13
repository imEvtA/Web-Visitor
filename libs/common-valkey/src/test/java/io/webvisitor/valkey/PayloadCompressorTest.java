package io.webvisitor.valkey;

import io.webvisitor.contracts.enums.CompressionType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PayloadCompressorTest {

    @ParameterizedTest
    @EnumSource(CompressionType.class)
    void roundTripsEmptyAsciiUtf8AndJsonPayloads(CompressionType type) {
        byte[][] samples = new byte[][]{
                new byte[0],
                "hello world".getBytes(StandardCharsets.UTF_8),
                ("<html><body><h1>Билеты на концерт</h1>" + "<div>VIP sector 15000</div>".repeat(40) + "</body></html>")
                        .getBytes(StandardCharsets.UTF_8),
                "{\"sector\":\"VIP\",\"price\":15000,\"available\":2}".repeat(20)
                        .getBytes(StandardCharsets.UTF_8)
        };

        for (byte[] sample : samples) {
            byte[] compressed = PayloadCompressor.compress(sample, type);
            byte[] decompressed = PayloadCompressor.decompress(compressed, type);
            assertArrayEquals(sample, decompressed);
        }

        if (type != CompressionType.NONE) {
            byte[] largeHtml = ("<div>row</div>".repeat(100)).getBytes(StandardCharsets.UTF_8);
            byte[] compressed = PayloadCompressor.compress(largeHtml, type);
            assertTrue(compressed.length < largeHtml.length);
        }
    }

    @Test
    void rejectsMalformedCompressedInputs() {
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(new byte[]{1, 2}, CompressionType.LZ4));
        byte[] hugeHeader = ByteBuffer.allocate(4).putInt(Integer.MAX_VALUE).array();
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(hugeHeader, CompressionType.LZ4));
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(new byte[0], CompressionType.ZSTD));
    }
}
