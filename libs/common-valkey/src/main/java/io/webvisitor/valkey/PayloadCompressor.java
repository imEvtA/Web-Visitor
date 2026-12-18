package io.webvisitor.valkey;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdException;
import com.github.luben.zstd.ZstdInputStreamNoFinalizer;
import io.webvisitor.contracts.enums.CompressionType;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Exception;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Payload compression helper supporting {@code none}, {@code lz4}, and {@code zstd}.
 */
public final class PayloadCompressor {

    private static final int LZ4_HEADER_BYTES = Integer.BYTES;
    private static final int MAX_DECOMPRESSED_BYTES = 64 * 1024 * 1024;
    private static final long MAX_LZ4_EXPANSION_RATIO = 256L;
    private static final long LZ4_EXPANSION_SLACK_BYTES = 64L;
    private static final LZ4Factory LZ4_FACTORY = LZ4Factory.fastestInstance();
    private static final LZ4Compressor LZ4_COMPRESSOR = LZ4_FACTORY.fastCompressor();
    private static final LZ4SafeDecompressor LZ4_DECOMPRESSOR = LZ4_FACTORY.safeDecompressor();

    private PayloadCompressor() {
    }

    public static byte[] compress(byte[] payload, CompressionType compressionType) {
        Objects.requireNonNull(payload, "payload must not be null");
        Objects.requireNonNull(compressionType, "compressionType must not be null");
        if (payload.length > MAX_DECOMPRESSED_BYTES) {
            throw new IllegalArgumentException(
                    "Payload exceeds max allowed size of " + MAX_DECOMPRESSED_BYTES + " bytes: " + payload.length
            );
        }

        return switch (compressionType) {
            case NONE -> payload;
            case LZ4 -> compressLz4(payload);
            case ZSTD -> Zstd.compress(payload);
        };
    }

    public static byte[] decompress(byte[] compressed, CompressionType compressionType) {
        Objects.requireNonNull(compressed, "compressed must not be null");
        Objects.requireNonNull(compressionType, "compressionType must not be null");

        return switch (compressionType) {
            case NONE -> {
                if (compressed.length > MAX_DECOMPRESSED_BYTES) {
                    throw new IllegalArgumentException(
                            "Payload exceeds max decompressed size of " + MAX_DECOMPRESSED_BYTES + " bytes: " + compressed.length
                    );
                }
                yield compressed;
            }
            case LZ4 -> decompressLz4(compressed);
            case ZSTD -> decompressZstd(compressed);
        };
    }

    private static byte[] compressLz4(byte[] payload) {
        if (payload.length == 0) {
            return ByteBuffer.allocate(LZ4_HEADER_BYTES).putInt(0).array();
        }
        int maxCompressedLength = LZ4_COMPRESSOR.maxCompressedLength(payload.length);
        byte[] buffer = new byte[LZ4_HEADER_BYTES + maxCompressedLength];
        ByteBuffer.wrap(buffer, 0, LZ4_HEADER_BYTES).putInt(payload.length);
        int compressedLength = LZ4_COMPRESSOR.compress(
                payload, 0, payload.length,
                buffer, LZ4_HEADER_BYTES, maxCompressedLength
        );
        byte[] result = new byte[LZ4_HEADER_BYTES + compressedLength];
        System.arraycopy(buffer, 0, result, 0, result.length);
        return result;
    }

    private static byte[] decompressLz4(byte[] compressed) {
        if (compressed.length < LZ4_HEADER_BYTES) {
            throw new IllegalArgumentException("Invalid LZ4 payload: missing length header");
        }
        int originalLength = ByteBuffer.wrap(compressed, 0, LZ4_HEADER_BYTES).getInt();
        if (originalLength < 0 || originalLength > MAX_DECOMPRESSED_BYTES) {
            throw new IllegalArgumentException("Invalid LZ4 payload: original length out of bounds " + originalLength);
        }
        if (originalLength == 0) {
            if (compressed.length != LZ4_HEADER_BYTES) {
                throw new IllegalArgumentException("Invalid LZ4 payload: unexpected trailing bytes for empty payload");
            }
            return new byte[0];
        }
        int srcLen = compressed.length - LZ4_HEADER_BYTES;
        if (srcLen <= 0) {
            throw new IllegalArgumentException("Invalid LZ4 payload: missing compressed block");
        }
        if ((long) originalLength > (long) srcLen * MAX_LZ4_EXPANSION_RATIO + LZ4_EXPANSION_SLACK_BYTES) {
            throw new IllegalArgumentException(
                    "Invalid LZ4 payload: declared length " + originalLength
                            + " exceeds maximum possible expansion for " + srcLen + " compressed bytes"
            );
        }
        byte[] restored = new byte[originalLength];
        int decompressedLength;
        try {
            decompressedLength = LZ4_DECOMPRESSOR.decompress(
                    compressed, LZ4_HEADER_BYTES, srcLen,
                    restored, 0, originalLength
            );
        } catch (LZ4Exception ex) {
            throw new IllegalArgumentException("Invalid LZ4 payload: " + ex.getMessage(), ex);
        }
        if (decompressedLength != originalLength) {
            throw new IllegalArgumentException(
                    "Invalid LZ4 payload: decompressed length " + decompressedLength
                            + " does not match header " + originalLength
            );
        }
        return restored;
    }

    private static byte[] decompressZstd(byte[] compressed) {
        if (compressed.length == 0) {
            throw new IllegalArgumentException("Invalid ZSTD payload: empty input");
        }
        try (ZstdInputStreamNoFinalizer zis = new ZstdInputStreamNoFinalizer(new ByteArrayInputStream(compressed))) {
            byte[] data = zis.readNBytes(MAX_DECOMPRESSED_BYTES + 1);
            if (data.length > MAX_DECOMPRESSED_BYTES) {
                throw new IllegalArgumentException("ZSTD payload exceeds max decompressed size of " + MAX_DECOMPRESSED_BYTES + " bytes");
            }
            return data;
        } catch (IOException | ZstdException ex) {
            throw new IllegalArgumentException("Invalid ZSTD payload: " + ex.getMessage(), ex);
        }
    }
}
