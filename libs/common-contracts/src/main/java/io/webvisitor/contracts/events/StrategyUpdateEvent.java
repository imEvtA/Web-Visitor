package io.webvisitor.contracts.events;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.webvisitor.contracts.enums.DeliveryMode;
import io.webvisitor.contracts.enums.StrategyStatus;

import java.time.Instant;

/**
 * Compacted state event published to {@code visitor.strategy-updates}.
 */
public record StrategyUpdateEvent(
        @JsonProperty("target_id") String targetId,
        @JsonProperty("node_id") String nodeId,
        @JsonProperty("strategy_version") int strategyVersion,
        @JsonProperty("status") StrategyStatus status,
        @JsonProperty("delivery_mode") DeliveryMode deliveryMode,
        @JsonProperty("script_body") String scriptBody,
        @JsonProperty("script_uri") String scriptUri,
        @JsonProperty("updated_at") Instant updatedAt
) {
}
