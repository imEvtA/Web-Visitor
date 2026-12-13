package io.webvisitor.contracts.events;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.webvisitor.contracts.enums.ParseSource;
import io.webvisitor.contracts.enums.ValidationStatus;

import java.time.Instant;

/**
 * External output event published to {@code visitor.exec} for downstream Executors.
 */
public record ExecEvent(
        @JsonProperty("trace_id") String traceId,
        @JsonProperty("target_id") String targetId,
        @JsonProperty("policy_id") String policyId,
        @JsonProperty("emitted_at") Instant emittedAt,
        @JsonProperty("source") ParseSource source,
        @JsonProperty("confidence") double confidence,
        @JsonProperty("validation_status") ValidationStatus validationStatus,
        @JsonProperty("payload") Object payload
) {
}
