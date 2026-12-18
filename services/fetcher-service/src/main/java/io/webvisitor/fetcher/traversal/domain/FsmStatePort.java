package io.webvisitor.fetcher.traversal.domain;

import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.traversal.model.FrontierMode;

import java.time.Duration;
import java.util.List;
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

    // ==================== Stage 1.5 Stackframe & Concurrency Operations ====================

    default StartRunResult tryStartRunV2(
            String targetId,
            String runId,
            long nowMs,
            long intervalMs,
            long timeoutAtMs,
            Duration stateTtl
    ) {
        boolean started = tryStartRun(targetId, runId, Map.of(), nowMs, intervalMs, timeoutAtMs, stateTtl);
        return new StartRunResult(started, null);
    }

    default boolean enqueueTask(
            String targetId,
            TraversalTask task,
            FrontierMode frontierMode,
            int maxTasksPerRun,
            Duration runTtl
    ) {
        throw new UnsupportedOperationException("enqueueTask not implemented");
    }

    default Optional<TraversalTask> claimNextTask(
            String targetId,
            String runId,
            List<String> nodeIds,
            Map<String, Integer> nodeMaxConcurrency,
            int globalMaxConcurrency,
            Map<String, Integer> nodeMaxVisits,
            long deadlineEpochMs,
            Duration runTtl
    ) {
        throw new UnsupportedOperationException("claimNextTask not implemented");
    }

    default Optional<TraversalTask> releaseInflightTask(
            String targetId,
            String runId,
            String taskId,
            String nodeId,
            boolean markVisitedBlack,
            boolean deleteTask,
            Duration runTtl
    ) {
        throw new UnsupportedOperationException("releaseInflightTask not implemented");
    }

    default List<String> reapTimedOutTasks(
            String targetId,
            String runId,
            long nowMs,
            int maxBatch,
            Duration runTtl
    ) {
        return List.of();
    }

    default boolean putShared(
            String targetId,
            String runId,
            String key,
            Object value,
            Duration runTtl
    ) {
        return false;
    }

    default Map<String, Object> getSharedContext(String targetId, String runId) {
        return Map.of();
    }

    default Optional<TraversalTask> getTask(String targetId, String runId, String taskId) {
        return Optional.empty();
    }

    default RunStats getRunStats(String targetId, String runId, String nodeId, List<String> allNodeIds) {
        return new RunStats(0, 0, 0, 0);
    }

    default int pruneFrontier(
            String targetId,
            String runId,
            String parentTaskId,
            boolean siblingsOnly,
            String targetNodeId,
            Integer minDepth,
            List<String> allNodeIds,
            long nowMs,
            Duration statusTtl
    ) {
        return 0;
    }

    default boolean isRunQueueEmpty(String targetId, String runId, List<String> allNodeIds) {
        return isQueueEmpty(targetId, runId);
    }

    default boolean completeIfIdleV2(
            String targetId,
            String runId,
            List<String> allNodeIds,
            long nowMs,
            Duration statusTtl
    ) {
        return completeIfIdle(targetId, runId, nowMs, statusTtl);
    }

    default boolean finishRun(
            String targetId,
            String runId,
            RunStatus finalStatus,
            List<String> allNodeIds,
            long nowMs,
            Duration statusTtl
    ) {
        return false;
    }

    default void cleanupRunKeys(String targetId, String runId, List<String> allNodeIds) {
        // optional cleanup
    }

    enum RunStatus {
        IN_PROGRESS,
        COMPLETED,
        ABORTED
    }

    record ClaimedNode(String nodeId, Map<String, Object> context) {
    }

    record StartRunResult(boolean started, String supersededRunId) {
    }

    record RunStats(int taskCount, int nodeVisits, long queueSize, int inFlightCount) {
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
