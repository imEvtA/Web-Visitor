package io.webvisitor.contracts.enums;

import com.fasterxml.jackson.annotation.JsonProperty;

public enum CompressionType {
    @JsonProperty("none")
    NONE,
    @JsonProperty("lz4")
    LZ4,
    @JsonProperty("zstd")
    ZSTD
}
