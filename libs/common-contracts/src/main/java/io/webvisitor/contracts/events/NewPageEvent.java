package io.webvisitor.contracts.events;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.webvisitor.contracts.enums.CompressionType;

import java.time.Instant;

/**
 * Event published to {@code visitor.new-pages} after Fetcher stores raw content in Valkey.
 */
public record NewPageEvent(
        @JsonProperty("trace_id") String traceId,
        @JsonProperty("target_id") String targetId,
        @JsonProperty("node_id") String nodeId,
        @JsonProperty("url") String url,
        @JsonProperty("fetched_at") Instant fetchedAt,
        @JsonProperty("http_status") int httpStatus,
        @JsonProperty("content_type") String contentType,
        @JsonProperty("valkey_key") String valkeyKey,
        @JsonProperty("compression") CompressionType compression,
        @JsonProperty("content_hash") String contentHash
) {
}
