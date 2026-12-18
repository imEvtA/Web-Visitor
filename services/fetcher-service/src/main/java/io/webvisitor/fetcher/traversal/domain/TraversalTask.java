package io.webvisitor.fetcher.traversal.domain;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Immutable queue/execution unit for Stage 1.5 traversal with isolated per-branch {@code frameContext}.
 */
public record TraversalTask(
        String taskId,
        String runId,
        String nodeId,
        String parentTaskId,
        String parentNodeId,
        int depth,
        double priority,
        long sequenceNo,
        int attempt,
        boolean knownTerminal,
        boolean allowRevisit,
        String visitKey,
        Map<String, Object> frameContext,
        String parentUrl
) {

    public static final int MAX_FRAME_CONTEXT_BYTES = 32 * 1024;
    public static final int MAX_SHARED_CONTEXT_BYTES = 64 * 1024;
    public static final int MAX_SHARED_CONTEXT_KEYS = 256;

    public TraversalTask {
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("TraversalTask.taskId must not be null or blank");
        }
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("TraversalTask.runId must not be null or blank");
        }
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("TraversalTask.nodeId must not be null or blank");
        }
        if (depth < 0) {
            throw new IllegalArgumentException("TraversalTask.depth must be >= 0, got: " + depth);
        }
        if (!Double.isFinite(priority)) {
            throw new IllegalArgumentException("TraversalTask.priority must be finite");
        }
        if (attempt < 1) {
            throw new IllegalArgumentException("TraversalTask.attempt must be >= 1, got: " + attempt);
        }
        frameContext = frameContext == null || frameContext.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(frameContext));
    }

    public static final long MAX_SEQUENCE_PREFIX = 0x0000FFFFFFFFFFFFL; // 2^48 - 1 (exact in Lua 5.1 IEEE-754 double)

    public static String queueMember(long sequenceNo, String taskId) {
        if (sequenceNo < 0 || sequenceNo > MAX_SEQUENCE_PREFIX) {
            throw new IllegalArgumentException("sequenceNo must be in [0, " + MAX_SEQUENCE_PREFIX + "], got: " + sequenceNo);
        }
        return String.format("%016x:%s", MAX_SEQUENCE_PREFIX - sequenceNo, taskId);
    }

    public static String extractTaskIdFromMember(String member) {
        if (member == null) {
            throw new IllegalArgumentException("Queue member must not be null");
        }
        int sep = member.indexOf(':');
        if (sep < 0 || sep + 1 >= member.length()) {
            return member;
        }
        return member.substring(sep + 1);
    }

    public TraversalTask withVisitKey(String newVisitKey) {
        return new TraversalTask(
                taskId, runId, nodeId, parentTaskId, parentNodeId,
                depth, priority, sequenceNo, attempt, knownTerminal,
                allowRevisit, newVisitKey, frameContext, parentUrl
        );
    }
}
