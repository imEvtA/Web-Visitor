package io.webvisitor.valkey;

import com.github.luben.zstd.Zstd;
import io.webvisitor.contracts.enums.CompressionType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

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

        byte[] negativeHeader = ByteBuffer.allocate(5).putInt(-1).put((byte) 0).array();
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(negativeHeader, CompressionType.LZ4));

        byte[] hugeHeader = ByteBuffer.allocate(4).putInt(Integer.MAX_VALUE).array();
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(hugeHeader, CompressionType.LZ4));

        byte[] headerOnlyMaxSize = ByteBuffer.allocate(4).putInt(64 * 1024 * 1024).array();
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(headerOnlyMaxSize, CompressionType.LZ4));

        byte[] amplifiedMaxSize = ByteBuffer.allocate(5).putInt(64 * 1024 * 1024).put((byte) 0).array();
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(amplifiedMaxSize, CompressionType.LZ4));

        byte[] validLz4 = PayloadCompressor.compress("hello world ".repeat(20).getBytes(StandardCharsets.UTF_8), CompressionType.LZ4);
        byte[] truncatedLz4 = java.util.Arrays.copyOf(validLz4, validLz4.length - 3);
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(truncatedLz4, CompressionType.LZ4));

        byte[] trailingBytesLz4 = java.util.Arrays.copyOf(validLz4, validLz4.length + 2);
        trailingBytesLz4[trailingBytesLz4.length - 1] = 0x7f;
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(trailingBytesLz4, CompressionType.LZ4));

        byte[] mismatchedHeaderLz4 = validLz4.clone();
        ByteBuffer.wrap(mismatchedHeaderLz4, 0, 4).putInt(10);
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(mismatchedHeaderLz4, CompressionType.LZ4));

        byte[] emptyWithTrailingLz4 = ByteBuffer.allocate(6).putInt(0).putShort((short) 0x1234).array();
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(emptyWithTrailingLz4, CompressionType.LZ4));

        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(new byte[0], CompressionType.ZSTD));
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(new byte[]{1, 2, 3, 4}, CompressionType.ZSTD));

        byte[] validZstd = PayloadCompressor.compress("hello zstd ".repeat(20).getBytes(StandardCharsets.UTF_8), CompressionType.ZSTD);
        byte[] truncatedZstd = Arrays.copyOf(validZstd, validZstd.length - 3);
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(truncatedZstd, CompressionType.ZSTD));
    }

    @Test
    void enforcesMaxSizeOnCompressAndRejectsZstdDecompressionBombAndNulls() {
        byte[] oversized = new byte[64 * 1024 * 1024 + 1];
        for (CompressionType type : CompressionType.values()) {
            assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.compress(oversized, type));
        }
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(oversized, CompressionType.NONE));

        byte[] zstdBomb = Zstd.compress(oversized);
        assertThrows(IllegalArgumentException.class, () -> PayloadCompressor.decompress(zstdBomb, CompressionType.ZSTD));

        for (CompressionType type : CompressionType.values()) {
            assertThrows(NullPointerException.class, () -> PayloadCompressor.compress(null, type));
            assertThrows(NullPointerException.class, () -> PayloadCompressor.decompress(null, type));
        }
        assertThrows(NullPointerException.class, () -> PayloadCompressor.compress(new byte[0], null));
        assertThrows(NullPointerException.class, () -> PayloadCompressor.decompress(new byte[0], null));
    }

    @Test
    void roundTripsHighlyCompressibleZeroPayloadWithLz4() {
        byte[] zeros = new byte[1_000_000];
        byte[] compressed = PayloadCompressor.compress(zeros, CompressionType.LZ4);
        byte[] decompressed = PayloadCompressor.decompress(compressed, CompressionType.LZ4);
        assertArrayEquals(zeros, decompressed);
    }
}
