package io.webvisitor.parser.validator.domain;

import io.webvisitor.contracts.enums.EmitMode;
import io.webvisitor.contracts.enums.ValidationMode;

import java.util.Map;

public record TargetPolicyConfig(
        String targetId,
        String policyId,
        ValidationMode validationMode,
        EmitMode emitMode,
        Map<String, Object> outputSchema
) {
    public static TargetPolicyConfig defaults(String targetId) {
        return new TargetPolicyConfig(targetId, "default", ValidationMode.ASYNC, EmitMode.SINGLE, Map.of());
    }
}
