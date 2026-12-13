package io.webvisitor.valkey;

/**
 * Deterministic Valkey key builders matching {@code docs/mvp.md}.
 */
public final class ValkeyKeys {

    private ValkeyKeys() {
    }

    public static String pageKey(String targetId, String nodeId, String traceId) {
        return "page:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(nodeId, "nodeId")
                + ":" + requireSegment(traceId, "traceId");
    }

    public static String dedupKey(String targetId, String nodeId) {
        return "dedup:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(nodeId, "nodeId");
    }

    public static String fsmKey(String targetId) {
        return "fsm:" + requireSegment(targetId, "targetId");
    }

    public static String fsmColorsKey(String targetId, String runId) {
        return "fsm:colors:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId");
    }

    public static String fsmQueueKey(String targetId, String runId) {
        return "fsm:queue:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId");
    }

    private static String requireSegment(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be null or blank");
        }
        if (value.indexOf(':') >= 0) {
            throw new IllegalArgumentException(name + " must not contain ':'");
        }
        return value;
    }
}
