package io.webvisitor.parser.vm.domain;

import java.util.Map;
import java.util.Objects;

public record ScriptExecutionResult(
        boolean success,
        Object payload,
        Map<String, Object> transition,
        String errorReason,
        String errorMessage,
        long durationNanos
) {
    public ScriptExecutionResult {
        Objects.requireNonNull(transition, "transition must not be null");
        if (durationNanos < 0) {
            throw new IllegalArgumentException("durationNanos must be >= 0, got: " + durationNanos);
        }
    }

    public long durationMs() {
        return durationNanos / 1_000_000L;
    }

    public static ScriptExecutionResult ok(Object payload, Map<String, Object> transition, long durationMs) {
        if (durationMs < 0) {
            throw new IllegalArgumentException("durationMs must be >= 0, got: " + durationMs);
        }
        return okNanos(payload, transition, durationMs * 1_000_000L);
    }

    public static ScriptExecutionResult okNanos(Object payload, Map<String, Object> transition, long durationNanos) {
        return new ScriptExecutionResult(
                true,
                payload,
                transition != null ? transition : Map.of(),
                null,
                null,
                durationNanos
        );
    }

    public static ScriptExecutionResult error(String errorReason, String errorMessage, long durationMs) {
        if (durationMs < 0) {
            throw new IllegalArgumentException("durationMs must be >= 0, got: " + durationMs);
        }
        return errorNanos(errorReason, errorMessage, durationMs * 1_000_000L);
    }

    public static ScriptExecutionResult errorNanos(String errorReason, String errorMessage, long durationNanos) {
        return new ScriptExecutionResult(false, null, Map.of(), errorReason, errorMessage, durationNanos);
    }
}
