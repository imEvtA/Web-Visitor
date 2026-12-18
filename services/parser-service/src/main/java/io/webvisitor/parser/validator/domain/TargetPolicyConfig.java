package io.webvisitor.parser.validator.domain;

import io.webvisitor.contracts.enums.EmitMode;
import io.webvisitor.contracts.enums.ValidationMode;

import java.util.Map;
import java.util.Objects;

public record TargetPolicyConfig(
        String targetId,
        String policyId,
        ValidationMode validationMode,
        EmitMode emitMode,
        Map<String, Object> outputSchema
) {
    public TargetPolicyConfig {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalArgumentException("targetId must not be null or blank");
        }
        if (policyId == null || policyId.isBlank()) {
            throw new IllegalArgumentException("policyId must not be null or blank");
        }
        Objects.requireNonNull(validationMode, "validationMode must not be null");
        Objects.requireNonNull(emitMode, "emitMode must not be null");
        Objects.requireNonNull(outputSchema, "outputSchema must not be null");
    }

    public static TargetPolicyConfig defaults(String targetId) {
        return new TargetPolicyConfig(targetId, "default", ValidationMode.ASYNC, EmitMode.SINGLE, Map.of());
    }
}
