package io.webvisitor.contracts.events;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/**
 * Failure event routed to {@code visitor.dlq}.
 */
public record DlqEvent(
        @JsonProperty("trace_id") String traceId,
        @JsonProperty("original_topic") String originalTopic,
        @JsonProperty("failed_service") String failedService,
        @JsonProperty("error_code") String errorCode,
        @JsonProperty("error_message") String errorMessage,
        @JsonProperty("failed_at") Instant failedAt,
        @JsonProperty("original_payload") String originalPayload
) {
}
