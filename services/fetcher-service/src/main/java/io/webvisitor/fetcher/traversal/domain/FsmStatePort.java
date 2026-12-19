package io.webvisitor.fetcher.traversal.domain;

import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.traversal.model.FrontierMode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface FsmStatePort {

    StartRunResult tryStartRun(
            String targetId,
            String runId,
            long nowMs,
            long intervalMs,
            long timeoutAtMs,
            Duration stateTtl
    );

    Optional<FsmSnapshot> getFsmState(String targetId);

    boolean enqueueTask(
            String targetId,
            TraversalTask task,
            FrontierMode frontierMode,
            int maxTasksPerRun,
            Duration runTtl
    );

    Optional<TraversalTask> claimNextTask(
            String targetId,
            String runId,
            List<String> nodeIds,
            Map<String, Integer> nodeMaxConcurrency,
            int globalMaxConcurrency,
            Map<String, Integer> nodeMaxVisits,
            long deadlineEpochMs,
            Duration runTtl
    );

    Optional<TraversalTask> claimParsedTask(
            String targetId,
            String runId,
            String taskId,
            String nodeId,
            long processingDeadlineMs,
            Duration runTtl
    );

    Optional<TraversalTask> releaseInflightTask(
            String targetId,
            String runId,
            String taskId,
            String nodeId,
            boolean markVisitedBlack,
            boolean deleteTask,
            Duration runTtl
    );

    List<String> reapTimedOutTasks(
            String targetId,
            String runId,
            long nowMs,
            int maxBatch,
            Duration runTtl
    );

    boolean putShared(
            String targetId,
            String runId,
            String key,
            Object value,
            Duration runTtl
    );

    Map<String, Object> getSharedContext(String targetId, String runId);

    Optional<TraversalTask> getTask(String targetId, String runId, String taskId);

    NodeColor getNodeColor(String targetId, String runId, String nodeId);

    RunStats getRunStats(String targetId, String runId, String nodeId, List<String> allNodeIds);

    int pruneFrontier(
            String targetId,
            String runId,
            String parentTaskId,
            boolean siblingsOnly,
            String targetNodeId,
            Integer minDepth,
            List<String> allNodeIds,
            long nowMs,
            Duration statusTtl
    );

    boolean isRunQueueEmpty(String targetId, String runId, List<String> allNodeIds);

    boolean completeIfIdle(
            String targetId,
            String runId,
            List<String> allNodeIds,
            long nowMs,
            Duration statusTtl
    );

    boolean finishRun(
            String targetId,
            String runId,
            RunStatus finalStatus,
            List<String> allNodeIds,
            long nowMs,
            Duration statusTtl
    );

    void cleanupRunKeys(String targetId, String runId, List<String> allNodeIds);

    enum RunStatus {
        IN_PROGRESS,
        COMPLETED,
        ABORTED
    }

    record StartRunResult(boolean started, String supersededRunId) {
    }

    record RunStats(int taskCount, int nodeVisits, long queueSize, int inFlightCount) {
    }

    record FsmSnapshot(
            String runId,
            RunStatus status,
            long lastTransitionAtMs,
            long timeoutAtMs
    ) {
    }
}
