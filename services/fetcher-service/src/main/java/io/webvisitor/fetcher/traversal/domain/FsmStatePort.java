package io.webvisitor.fetcher.traversal.domain;

import io.webvisitor.contracts.enums.NodeColor;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public interface FsmStatePort {

    boolean tryStartRun(
            String targetId,
            String runId,
            Map<String, Object> context,
            long nowMs,
            long intervalMs,
            long timeoutAtMs,
            Duration ttl
    );

    Optional<FsmSnapshot> getFsmState(String targetId);

    boolean updateContext(String targetId, String runId, Map<String, Object> context, long timeoutAtMs, Duration ttl);

    void markRunCompleted(String targetId, String runId, Duration ttl);

    Optional<ClaimedNode> claimNextNode(
            String targetId,
            String runId,
            String traceId,
            Set<String> revisitAllowedNodeIds,
            Duration ttl
    );

    boolean completeIfIdle(String targetId, String runId, long nowMs, Duration ttl);

    void setNodeColor(String targetId, String runId, String nodeId, NodeColor color, Duration ttl);

    NodeColor getNodeColor(String targetId, String runId, String nodeId);

    boolean hasActiveGrayNodes(String targetId, String runId);

    void enqueueNode(String targetId, String runId, String nodeId, double priority, Duration ttl);

    Optional<String> popHighestPriorityNode(String targetId, String runId);

    boolean isQueueEmpty(String targetId, String runId);

    void registerTrace(String targetId, String runId, String traceId, String nodeId, Duration ttl);

    boolean consumeTrace(String targetId, String runId, String traceId, String nodeId);

    enum RunStatus {
        IN_PROGRESS,
        COMPLETED
    }

    record ClaimedNode(String nodeId, Map<String, Object> context) {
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
