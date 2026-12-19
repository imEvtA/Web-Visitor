package io.webvisitor.fetcher.traversal.support;

import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.fetcher.traversal.domain.TraversalTask;
import io.webvisitor.traversal.model.FrontierMode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shared faithful in-memory {@link FsmStatePort} matching {@code ValkeyFsmStateAdapter} Lua semantics,
 * verified continuously via {@code InMemoryFsmStateContractTest} against the same contract test suite
 * as {@code ValkeyFsmStateContractIntegrationTest}.
 */
public class InMemoryFsmState implements FsmStatePort {

    private static final String GRAY_WAS_BLACK = "GRAY_WAS_BLACK";

    private final Map<String, FsmSnapshot> snapshots = new HashMap<>();
    private final Map<String, Map<String, String>> rawColors = new HashMap<>();
    private final Map<String, Map<String, Integer>> visits = new HashMap<>();
    private final Map<String, Map<String, Integer>> inflightNodes = new HashMap<>();
    private final Map<String, Map<String, Integer>> visitInflight = new HashMap<>();
    private final Map<String, Map<String, Long>> inflightDeadlines = new HashMap<>();
    private final Map<String, Map<String, List<QueuedEntry>>> nodeQueues = new HashMap<>();
    private final Map<String, Map<String, TraversalTask>> tasks = new HashMap<>();
    private final Map<String, Map<String, Set<String>>> children = new HashMap<>();
    private final Map<String, Map<String, Object>> shared = new HashMap<>();
    private final Map<String, Integer> taskCounts = new HashMap<>();
    private final Map<String, AtomicLong> sequences = new HashMap<>();

    @Override
    public synchronized StartRunResult tryStartRun(
            String targetId,
            String runId,
            long nowMs,
            long intervalMs,
            long timeoutAtMs,
            Duration stateTtl
    ) {
        FsmSnapshot existing = snapshots.get(targetId);
        String oldRunId = existing != null ? existing.runId() : null;
        if (existing != null) {
            if (existing.status() != RunStatus.IN_PROGRESS) {
                if ((nowMs - existing.lastTransitionAtMs()) < intervalMs) {
                    return new StartRunResult(false, null);
                }
            } else if (nowMs < existing.timeoutAtMs()) {
                return new StartRunResult(false, null);
            }
        }
        snapshots.put(targetId, new FsmSnapshot(runId, RunStatus.IN_PROGRESS, nowMs, timeoutAtMs));
        String rk = runKey(targetId, runId);
        rawColors.put(rk, new HashMap<>());
        visits.put(rk, new HashMap<>());
        inflightNodes.put(rk, new HashMap<>());
        visitInflight.put(rk, new HashMap<>());
        inflightDeadlines.put(rk, new HashMap<>());
        nodeQueues.put(rk, new HashMap<>());
        tasks.put(rk, new HashMap<>());
        children.put(rk, new HashMap<>());
        shared.put(rk, new LinkedHashMap<>());
        taskCounts.put(rk, 0);
        sequences.put(rk, new AtomicLong(0));
        return new StartRunResult(true, oldRunId);
    }

    @Override
    public synchronized Optional<FsmSnapshot> getFsmState(String targetId) {
        return Optional.ofNullable(snapshots.get(targetId));
    }

    @Override
    public synchronized boolean enqueueTask(
            String targetId,
            TraversalTask task,
            FrontierMode frontierMode,
            int maxTasksPerRun,
            Duration runTtl
    ) {
        FsmSnapshot snap = snapshots.get(targetId);
        if (snap == null || !snap.runId().equals(task.runId()) || snap.status() != RunStatus.IN_PROGRESS) {
            return false;
        }
        String rk = runKey(targetId, task.runId());
        int curCount = taskCounts.getOrDefault(rk, 0);
        if (curCount >= maxTasksPerRun) {
            return false;
        }
        long seq = sequences.computeIfAbsent(rk, ignored -> new AtomicLong(0)).getAndIncrement();
        taskCounts.put(rk, curCount + 1);
        FrontierMode mode = frontierMode != null ? frontierMode : FrontierMode.PRIORITY;
        double score = switch (mode) {
            case BFS -> -seq;
            case DFS -> seq;
            case PRIORITY -> task.priority();
        };
        TraversalTask stored = new TraversalTask(
                task.taskId(),
                task.runId(),
                task.nodeId(),
                task.parentTaskId(),
                task.parentNodeId(),
                task.depth(),
                task.priority(),
                seq,
                task.attempt(),
                task.knownTerminal(),
                task.allowRevisit(),
                task.visitKey() != null ? task.visitKey() : task.nodeId(),
                task.frameContext(),
                task.parentUrl()
        );
        tasks.computeIfAbsent(rk, ignored -> new HashMap<>()).put(stored.taskId(), stored);
        nodeQueues.computeIfAbsent(rk, ignored -> new HashMap<>())
                .computeIfAbsent(stored.nodeId(), ignored -> new ArrayList<>())
                .add(new QueuedEntry(stored.taskId(), stored.nodeId(), stored.visitKey(), stored.allowRevisit(), score, seq));
        if (stored.parentTaskId() != null && !stored.parentTaskId().isBlank()) {
            children.computeIfAbsent(rk, ignored -> new HashMap<>())
                    .computeIfAbsent(stored.parentTaskId(), ignored -> new HashSet<>())
                    .add(stored.taskId());
        }
        return true;
    }

    @Override
    public synchronized Optional<TraversalTask> claimNextTask(
            String targetId,
            String runId,
            List<String> nodeIds,
            Map<String, Integer> nodeMaxConcurrency,
            int globalMaxConcurrency,
            Map<String, Integer> nodeMaxVisits,
            long deadlineEpochMs,
            Duration runTtl
    ) {
        if (nodeIds == null || nodeIds.isEmpty()) {
            return Optional.empty();
        }
        FsmSnapshot snap = snapshots.get(targetId);
        if (snap == null || !snap.runId().equals(runId) || snap.status() != RunStatus.IN_PROGRESS) {
            return Optional.empty();
        }
        String rk = runKey(targetId, runId);
        Map<String, Long> inf = inflightDeadlines.computeIfAbsent(rk, ignored -> new HashMap<>());
        Map<String, Integer> nInf = inflightNodes.computeIfAbsent(rk, ignored -> new HashMap<>());
        Map<String, Integer> vMap = visits.computeIfAbsent(rk, ignored -> new HashMap<>());
        Map<String, Integer> vInf = visitInflight.computeIfAbsent(rk, ignored -> new HashMap<>());
        Map<String, String> cMap = rawColors.computeIfAbsent(rk, ignored -> new HashMap<>());
        Map<String, List<QueuedEntry>> qByNode = nodeQueues.computeIfAbsent(rk, ignored -> new HashMap<>());
        Map<String, TraversalTask> tMap = tasks.computeIfAbsent(rk, ignored -> new HashMap<>());

        for (int attempt = 0; attempt < 64; attempt++) {
            if (inf.size() >= globalMaxConcurrency) {
                return Optional.empty();
            }
            QueuedEntry best = null;
            List<QueuedEntry> bestQueue = null;
            for (String nodeId : nodeIds) {
                int maxConc = nodeMaxConcurrency.getOrDefault(nodeId, globalMaxConcurrency);
                int curNodeInf = nInf.getOrDefault(nodeId, 0);
                Integer maxV = nodeMaxVisits.get(nodeId);
                int curNodeV = vMap.getOrDefault(nodeId, 0);
                if (curNodeInf >= maxConc || (maxV != null && curNodeV >= maxV)) {
                    continue;
                }
                List<QueuedEntry> q = qByNode.get(nodeId);
                if (q == null || q.isEmpty()) {
                    continue;
                }
                q.sort(Comparator.comparingDouble(QueuedEntry::score).reversed()
                        .thenComparingLong(QueuedEntry::seq));
                QueuedEntry candidate = q.get(0);
                if (best == null
                        || candidate.score() > best.score()
                        || (candidate.score() == best.score() && candidate.seq() < best.seq())) {
                    best = candidate;
                    bestQueue = q;
                }
            }
            if (best == null) {
                return Optional.empty();
            }
            bestQueue.remove(0);
            TraversalTask task = tMap.get(best.taskId());
            if (task == null) {
                continue;
            }
            String curColor = cMap.get(best.visitKey());
            if (!best.allowRevisit() && ("GRAY".equals(curColor) || GRAY_WAS_BLACK.equals(curColor) || "BLACK".equals(curColor))) {
                tMap.remove(best.taskId());
                continue;
            }
            String nextColor = ("BLACK".equals(curColor) || GRAY_WAS_BLACK.equals(curColor)) ? GRAY_WAS_BLACK : "GRAY";
            cMap.put(best.visitKey(), nextColor);
            vInf.merge(best.visitKey(), 1, Integer::sum);
            nInf.merge(best.nodeId(), 1, Integer::sum);
            vMap.merge(best.nodeId(), 1, Integer::sum);
            inf.put(best.taskId(), deadlineEpochMs);
            return Optional.of(task);
        }
        return Optional.empty();
    }

    @Override
    public synchronized Optional<TraversalTask> claimParsedTask(
            String targetId,
            String runId,
            String taskId,
            String nodeId,
            long processingDeadlineMs,
            Duration runTtl
    ) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be null or blank");
        }
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be null or blank");
        }
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId must not be null or blank");
        }
        FsmSnapshot snap = snapshots.get(targetId);
        if (snap == null || !snap.runId().equals(runId) || snap.status() != RunStatus.IN_PROGRESS) {
            return Optional.empty();
        }
        String rk = runKey(targetId, runId);
        Map<String, Long> inf = inflightDeadlines.get(rk);
        if (inf == null || !inf.containsKey(taskId)) {
            return Optional.empty();
        }
        Map<String, TraversalTask> tMap = tasks.get(rk);
        TraversalTask task = tMap != null ? tMap.get(taskId) : null;
        if (task == null || !task.nodeId().equals(nodeId)) {
            return Optional.empty();
        }
        tMap.remove(taskId);
        inf.put(taskId, processingDeadlineMs);
        return Optional.of(task);
    }

    @Override
    public synchronized Optional<TraversalTask> releaseInflightTask(
            String targetId,
            String runId,
            String taskId,
            String nodeId,
            boolean markVisitedBlack,
            boolean deleteTask,
            Duration runTtl
    ) {
        FsmSnapshot snap = snapshots.get(targetId);
        if (snap == null || !snap.runId().equals(runId)) {
            return Optional.empty();
        }
        String rk = runKey(targetId, runId);
        Map<String, Long> inf = inflightDeadlines.get(rk);
        if (inf == null || inf.remove(taskId) == null) {
            return Optional.empty();
        }
        Map<String, TraversalTask> tMap = tasks.computeIfAbsent(rk, ignored -> new HashMap<>());
        TraversalTask task = deleteTask ? tMap.remove(taskId) : tMap.get(taskId);
        String realNodeId = task != null ? task.nodeId() : nodeId;
        String visitKey = task != null ? task.visitKey() : nodeId;

        Map<String, Integer> nInf = inflightNodes.computeIfAbsent(rk, ignored -> new HashMap<>());
        int nextNodeInf = nInf.getOrDefault(realNodeId, 0) - 1;
        if (nextNodeInf <= 0) {
            nInf.remove(realNodeId);
        } else {
            nInf.put(realNodeId, nextNodeInf);
        }

        Map<String, Integer> vInf = visitInflight.computeIfAbsent(rk, ignored -> new HashMap<>());
        Map<String, String> cMap = rawColors.computeIfAbsent(rk, ignored -> new HashMap<>());
        int nextVInf = vInf.getOrDefault(visitKey, 0) - 1;
        String prevColor = cMap.get(visitKey);
        if (nextVInf <= 0) {
            vInf.remove(visitKey);
            if (markVisitedBlack || GRAY_WAS_BLACK.equals(prevColor) || "BLACK".equals(prevColor)) {
                cMap.put(visitKey, "BLACK");
            } else if ("GRAY".equals(prevColor)) {
                cMap.remove(visitKey);
            }
        } else {
            vInf.put(visitKey, nextVInf);
            if (markVisitedBlack) {
                cMap.put(visitKey, GRAY_WAS_BLACK);
            }
        }
        return Optional.ofNullable(task);
    }

    @Override
    public synchronized List<String> reapTimedOutTasks(
            String targetId,
            String runId,
            long nowMs,
            int maxBatch,
            Duration runTtl
    ) {
        String rk = runKey(targetId, runId);
        Map<String, Long> inf = inflightDeadlines.get(rk);
        if (inf == null || inf.isEmpty()) {
            return List.of();
        }
        List<String> expired = inf.entrySet().stream()
                .filter(e -> e.getValue() <= nowMs)
                .map(Map.Entry::getKey)
                .limit(maxBatch)
                .toList();
        List<String> reaped = new ArrayList<>();
        for (String taskId : expired) {
            TraversalTask task = tasks.getOrDefault(rk, Map.of()).get(taskId);
            String nodeId = task != null ? task.nodeId() : taskId;
            releaseInflightTask(targetId, runId, taskId, nodeId, false, true, runTtl);
            reaped.add(taskId);
        }
        return reaped;
    }

    @Override
    public synchronized boolean putShared(String targetId, String runId, String key, Object value, Duration runTtl) {
        FsmSnapshot snap = snapshots.get(targetId);
        if (snap == null || !snap.runId().equals(runId) || snap.status() != RunStatus.IN_PROGRESS) {
            return false;
        }
        String rk = runKey(targetId, runId);
        Map<String, Object> map = shared.computeIfAbsent(rk, ignored -> new LinkedHashMap<>());
        if (!map.containsKey(key) && map.size() >= TraversalTask.MAX_SHARED_CONTEXT_KEYS) {
            return false;
        }
        map.put(key, value);
        return true;
    }

    @Override
    public synchronized Map<String, Object> getSharedContext(String targetId, String runId) {
        return new LinkedHashMap<>(shared.getOrDefault(runKey(targetId, runId), Map.of()));
    }

    @Override
    public synchronized Optional<TraversalTask> getTask(String targetId, String runId, String taskId) {
        return Optional.ofNullable(tasks.getOrDefault(runKey(targetId, runId), Map.of()).get(taskId));
    }

    @Override
    public synchronized NodeColor getNodeColor(String targetId, String runId, String nodeId) {
        String raw = rawColors.getOrDefault(runKey(targetId, runId), Map.of()).get(nodeId);
        if (raw == null) {
            return NodeColor.WHITE;
        }
        if (GRAY_WAS_BLACK.equals(raw)) {
            return NodeColor.GRAY;
        }
        return NodeColor.valueOf(raw);
    }

    @Override
    public synchronized RunStats getRunStats(String targetId, String runId, String nodeId, List<String> allNodeIds) {
        String rk = runKey(targetId, runId);
        long qSize = 0L;
        Map<String, List<QueuedEntry>> qByNode = nodeQueues.getOrDefault(rk, Map.of());
        for (String nid : allNodeIds) {
            qSize += qByNode.getOrDefault(nid, List.of()).size();
        }
        return new RunStats(
                taskCounts.getOrDefault(rk, 0),
                visits.getOrDefault(rk, Map.of()).getOrDefault(nodeId, 0),
                qSize,
                inflightDeadlines.getOrDefault(rk, Map.of()).size()
        );
    }

    @Override
    public synchronized int pruneFrontier(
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
        FsmSnapshot snap = snapshots.get(targetId);
        if (snap == null || !snap.runId().equals(runId) || snap.status() != RunStatus.IN_PROGRESS) {
            return 0;
        }
        String rk = runKey(targetId, runId);
        Set<String> sibSet = siblingsOnly && parentTaskId != null
                ? new HashSet<>(children.getOrDefault(rk, Map.of()).getOrDefault(parentTaskId, Set.of()))
                : Set.of();
        if (siblingsOnly && sibSet.isEmpty()) {
            return 0;
        }
        Map<String, Long> inf = inflightDeadlines.getOrDefault(rk, Map.of());
        Map<String, TraversalTask> tMap = tasks.getOrDefault(rk, Map.of());
        Map<String, List<QueuedEntry>> qByNode = nodeQueues.getOrDefault(rk, Map.of());
        List<String> scopeNodes = targetNodeId != null ? List.of(targetNodeId) : allNodeIds;
        int pruned = 0;
        for (String nid : scopeNodes) {
            List<QueuedEntry> q = qByNode.get(nid);
            if (q == null || q.isEmpty()) {
                continue;
            }
            var it = q.iterator();
            while (it.hasNext()) {
                QueuedEntry entry = it.next();
                if (inf.containsKey(entry.taskId())) {
                    continue;
                }
                if (siblingsOnly && !sibSet.contains(entry.taskId())) {
                    continue;
                }
                if (minDepth != null) {
                    TraversalTask t = tMap.get(entry.taskId());
                    if (t == null || t.depth() < minDepth) {
                        continue;
                    }
                }
                it.remove();
                tMap.remove(entry.taskId());
                if (siblingsOnly && parentTaskId != null) {
                    Set<String> pKids = children.getOrDefault(rk, Map.of()).get(parentTaskId);
                    if (pKids != null) {
                        pKids.remove(entry.taskId());
                    }
                }
                pruned++;
            }
        }
        completeIfIdle(targetId, runId, allNodeIds, nowMs, statusTtl);
        return pruned;
    }

    @Override
    public synchronized boolean isRunQueueEmpty(String targetId, String runId, List<String> allNodeIds) {
        Map<String, List<QueuedEntry>> qByNode = nodeQueues.getOrDefault(runKey(targetId, runId), Map.of());
        for (String nid : allNodeIds) {
            List<QueuedEntry> q = qByNode.get(nid);
            if (q != null && !q.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    @Override
    public synchronized boolean completeIfIdle(
            String targetId,
            String runId,
            List<String> allNodeIds,
            long nowMs,
            Duration statusTtl
    ) {
        FsmSnapshot prev = snapshots.get(targetId);
        if (prev == null || !runId.equals(prev.runId()) || prev.status() != RunStatus.IN_PROGRESS) {
            return false;
        }
        String rk = runKey(targetId, runId);
        if (!inflightDeadlines.getOrDefault(rk, Map.of()).isEmpty() || !isRunQueueEmpty(targetId, runId, allNodeIds)) {
            return false;
        }
        snapshots.put(targetId, new FsmSnapshot(prev.runId(), RunStatus.COMPLETED, nowMs, prev.timeoutAtMs()));
        return true;
    }

    @Override
    public synchronized boolean finishRun(
            String targetId,
            String runId,
            RunStatus finalStatus,
            List<String> allNodeIds,
            long nowMs,
            Duration statusTtl
    ) {
        FsmSnapshot prev = snapshots.get(targetId);
        if (prev == null || !runId.equals(prev.runId()) || prev.status() != RunStatus.IN_PROGRESS) {
            return false;
        }
        snapshots.put(targetId, new FsmSnapshot(prev.runId(), finalStatus, nowMs, prev.timeoutAtMs()));
        cleanupRunKeys(targetId, runId, allNodeIds);
        return true;
    }

    @Override
    public synchronized void cleanupRunKeys(String targetId, String runId, List<String> allNodeIds) {
        String rk = runKey(targetId, runId);
        rawColors.remove(rk);
        visits.remove(rk);
        inflightNodes.remove(rk);
        visitInflight.remove(rk);
        inflightDeadlines.remove(rk);
        nodeQueues.remove(rk);
        tasks.remove(rk);
        children.remove(rk);
        shared.remove(rk);
        taskCounts.remove(rk);
        sequences.remove(rk);
    }

    public synchronized void expireTimeout(String targetId) {
        FsmSnapshot prev = snapshots.get(targetId);
        snapshots.put(targetId, new FsmSnapshot(
                prev.runId(), prev.status(), prev.lastTransitionAtMs(), System.currentTimeMillis() - 1
        ));
    }

    public synchronized void backdateLastTransition(String targetId, long deltaMs) {
        FsmSnapshot prev = snapshots.get(targetId);
        snapshots.put(targetId, new FsmSnapshot(
                prev.runId(), prev.status(), System.currentTimeMillis() - deltaMs, prev.timeoutAtMs()
        ));
    }

    public synchronized List<TraversalTask> allTasks(String targetId, String runId) {
        return List.copyOf(tasks.getOrDefault(runKey(targetId, runId), Map.of()).values());
    }

    private static String runKey(String targetId, String runId) {
        return targetId + ":" + runId;
    }

    private record QueuedEntry(
            String taskId,
            String nodeId,
            String visitKey,
            boolean allowRevisit,
            double score,
            long seq
    ) {
    }
}
