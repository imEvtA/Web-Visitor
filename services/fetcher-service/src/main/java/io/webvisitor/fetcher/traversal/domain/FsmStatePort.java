package io.webvisitor.fetcher.traversal.domain;

import io.webvisitor.contracts.enums.NodeColor;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

public interface FsmStatePort {

    void initRun(String targetId, String runId, Map<String, Object> context, long timeoutAtMs, Duration ttl);

    Optional<FsmSnapshot> getFsmState(String targetId);

    void updateContext(String targetId, Map<String, Object> context, long timeoutAtMs, Duration ttl);

    void markRunCompleted(String targetId, String runId, Duration ttl);

    void setNodeColor(String targetId, String runId, String nodeId, NodeColor color, Duration ttl);

    NodeColor getNodeColor(String targetId, String runId, String nodeId);

    boolean hasActiveGrayNodes(String targetId, String runId);

    void enqueueNode(String targetId, String runId, String nodeId, double priority, Duration ttl);

    Optional<String> popHighestPriorityNode(String targetId, String runId);

    boolean isQueueEmpty(String targetId, String runId);

    enum RunStatus {
        IN_PROGRESS,
        COMPLETED
    }

    record FsmSnapshot(
            String runId,
            RunStatus status,
            Map<String, Object> context,
            long lastTransitionAtMs,
            long timeoutAtMs
    ) {
    }
}
