package io.webvisitor.traversal.model;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Global traversal safety bounds guarding against unbounded depth, run blow-up, and excessive fan-out.
 */
public record TraversalBounds(
        int maxDepth,
        int maxTasksPerRun,
        Integer maxVisitsPerNode,
        int maxFanOutPerTask
) {

    public static final int DEFAULT_MAX_DEPTH = 16;
    public static final int DEFAULT_MAX_TASKS_PER_RUN = 500;
    public static final int DEFAULT_MAX_FAN_OUT_PER_TASK = 100;

    private static final Set<String> ALLOWED_KEYS = Set.of(
            "max_depth", "max_tasks_per_run", "max_visits_per_node", "max_fan_out_per_task"
    );

    public TraversalBounds {
        if (maxDepth < 1 || maxDepth > 64) {
            throw new IllegalArgumentException("bounds.max_depth must be in [1, 64], got: " + maxDepth);
        }
        if (maxTasksPerRun < 1 || maxTasksPerRun > 10_000) {
            throw new IllegalArgumentException("bounds.max_tasks_per_run must be in [1, 10000], got: " + maxTasksPerRun);
        }
        if (maxVisitsPerNode != null && maxVisitsPerNode < 1) {
            throw new IllegalArgumentException("bounds.max_visits_per_node must be >= 1, got: " + maxVisitsPerNode);
        }
        if (maxFanOutPerTask < 1 || maxFanOutPerTask > 1_000) {
            throw new IllegalArgumentException("bounds.max_fan_out_per_task must be in [1, 1000], got: " + maxFanOutPerTask);
        }
    }

    public static TraversalBounds defaults() {
        return new TraversalBounds(
                DEFAULT_MAX_DEPTH,
                DEFAULT_MAX_TASKS_PER_RUN,
                null,
                DEFAULT_MAX_FAN_OUT_PER_TASK
        );
    }

    public static TraversalBounds fromMap(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return defaults();
        }
        SpecParsers.rejectUnknownKeys(map, ALLOWED_KEYS, "graph_definition.bounds");
        int maxDepth = map.containsKey("max_depth") && map.get("max_depth") != null
                ? SpecParsers.requireIntInRange(map.get("max_depth"), 1, 64, "bounds.max_depth")
                : DEFAULT_MAX_DEPTH;
        int maxTasksPerRun = map.containsKey("max_tasks_per_run") && map.get("max_tasks_per_run") != null
                ? SpecParsers.requireIntInRange(map.get("max_tasks_per_run"), 1, 10_000, "bounds.max_tasks_per_run")
                : DEFAULT_MAX_TASKS_PER_RUN;
        Integer maxVisitsPerNode = map.containsKey("max_visits_per_node") && map.get("max_visits_per_node") != null
                ? SpecParsers.requireIntInRange(map.get("max_visits_per_node"), 1, Integer.MAX_VALUE, "bounds.max_visits_per_node")
                : null;
        int maxFanOutPerTask = map.containsKey("max_fan_out_per_task") && map.get("max_fan_out_per_task") != null
                ? SpecParsers.requireIntInRange(map.get("max_fan_out_per_task"), 1, 1_000, "bounds.max_fan_out_per_task")
                : DEFAULT_MAX_FAN_OUT_PER_TASK;
        return new TraversalBounds(maxDepth, maxTasksPerRun, maxVisitsPerNode, maxFanOutPerTask);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("max_depth", maxDepth);
        out.put("max_tasks_per_run", maxTasksPerRun);
        if (maxVisitsPerNode != null) {
            out.put("max_visits_per_node", maxVisitsPerNode);
        }
        out.put("max_fan_out_per_task", maxFanOutPerTask);
        return Map.copyOf(out);
    }
}
