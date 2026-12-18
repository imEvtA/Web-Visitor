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

    public static String dedupKey(String targetId, String nodeId, String requestHash) {
        return "dedup:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(nodeId, "nodeId")
                + ":" + requireSegment(requestHash, "requestHash");
    }

    public static String fsmKey(String targetId) {
        return "fsm:" + requireSegment(targetId, "targetId");
    }

    public static String fsmSharedKey(String targetId, String runId) {
        return "fsm:shared:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId");
    }

    public static String fsmTasksKey(String targetId, String runId) {
        return "fsm:tasks:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId");
    }

    public static String fsmTaskVisitKeysKey(String targetId, String runId) {
        return "fsm:task_visit_keys:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId");
    }

    public static String fsmColorsKey(String targetId, String runId) {
        return "fsm:colors:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId");
    }

    public static String fsmVisitsKey(String targetId, String runId) {
        return "fsm:visits:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId");
    }

    public static String fsmQueueKey(String targetId, String runId) {
        return "fsm:queue:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId");
    }

    public static String fsmNodeQueueKey(String targetId, String runId, String nodeId) {
        return "fsm:queue:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId")
                + ":" + requireSegment(nodeId, "nodeId");
    }

    public static String fsmInflightKey(String targetId, String runId) {
        return "fsm:inflight:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId");
    }

    public static String fsmInflightNodesKey(String targetId, String runId) {
        return "fsm:inflight_nodes:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId");
    }

    public static String fsmVisitInflightKey(String targetId, String runId) {
        return "fsm:visit_inflight:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId");
    }

    public static String fsmChildrenKey(String targetId, String runId, String parentTaskId) {
        return "fsm:children:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId")
                + ":" + requireSegment(parentTaskId, "parentTaskId");
    }

    public static String fsmTracesKey(String targetId, String runId) {
        return "fsm:traces:" + requireSegment(targetId, "targetId")
                + ":" + requireSegment(runId, "runId");
    }

    private static String requireSegment(String value, String name) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be null or empty");
        }
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            if (cp == ':') {
                throw new IllegalArgumentException(name + " must not contain ':'");
            }
            if (Character.isWhitespace(cp) || Character.isISOControl(cp)) {
                throw new IllegalArgumentException(
                        name + " must not contain whitespace or control characters"
                );
            }
            i += Character.charCount(cp);
        }
        return value;
    }
}
