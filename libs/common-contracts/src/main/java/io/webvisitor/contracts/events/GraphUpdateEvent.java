package io.webvisitor.contracts.events;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.webvisitor.contracts.enums.TargetStatus;

import java.time.Instant;
import java.util.Map;

/**
 * Compacted state event published to {@code visitor.graph-updates} for Fetcher graph cache warmup.
 */
public record GraphUpdateEvent(
        @JsonProperty("target_id") String targetId,
        @JsonProperty("graph_version") int graphVersion,
        @JsonProperty("target_status") TargetStatus targetStatus,
        @JsonProperty("policy") Map<String, Object> policy,
        @JsonProperty("graph_definition") Map<String, Object> graphDefinition,
        @JsonProperty("updated_at") Instant updatedAt
) {
}
