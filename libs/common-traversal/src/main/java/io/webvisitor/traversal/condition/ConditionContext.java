package io.webvisitor.traversal.condition;

import java.util.Map;

/**
 * Execution context passed into {@link ConditionEvaluator} covering all 5 dot-path roots.
 */
public record ConditionContext(
        Map<String, Object> transition,
        Map<String, Object> frame,
        Map<String, Object> shared,
        Object item,
        Map<String, Object> meta
) {

    public ConditionContext {
        transition = transition != null ? transition : Map.of();
        frame = frame != null ? frame : Map.of();
        shared = shared != null ? shared : Map.of();
        meta = meta != null ? meta : Map.of();
    }

    public static ConditionContext ofTransition(Map<String, Object> transition) {
        return new ConditionContext(transition, Map.of(), Map.of(), null, Map.of());
    }
}
