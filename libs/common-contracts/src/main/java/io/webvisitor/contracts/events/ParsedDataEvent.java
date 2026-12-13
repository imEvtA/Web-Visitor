package io.webvisitor.contracts.events;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.webvisitor.contracts.enums.ParseSource;

import java.time.Instant;
import java.util.Map;

/**
 * Internal event published to {@code visitor.parsed-data} for FSM graph transitions.
 */
public record ParsedDataEvent(
        @JsonProperty("trace_id") String traceId,
        @JsonProperty("target_id") String targetId,
        @JsonProperty("node_id") String nodeId,
        @JsonProperty("parsed_at") Instant parsedAt,
        @JsonProperty("strategy_version") int strategyVersion,
        @JsonProperty("source") ParseSource source,
        @JsonProperty("confidence") double confidence,
        @JsonProperty("transition_data") Map<String, Object> transitionData
) {
}
