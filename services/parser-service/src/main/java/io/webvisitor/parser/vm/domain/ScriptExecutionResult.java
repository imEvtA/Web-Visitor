package io.webvisitor.parser.vm.domain;

import java.util.Map;

public record ScriptExecutionResult(
        boolean success,
        Object payload,
        Map<String, Object> transition,
        String errorReason,
        String errorMessage,
        long durationMs
) {
    public static ScriptExecutionResult ok(Object payload, Map<String, Object> transition, long durationMs) {
        return new ScriptExecutionResult(
                true,
                payload,
                transition != null ? transition : Map.of(),
                null,
                null,
                durationMs
        );
    }

    public static ScriptExecutionResult error(String errorReason, String errorMessage, long durationMs) {
        return new ScriptExecutionResult(false, null, Map.of(), errorReason, errorMessage, durationMs);
    }
}
