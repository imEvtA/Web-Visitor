package io.webvisitor.fetcher.traversal.domain;

import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.traversal.model.FrontierMode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shared contract test suite verifying {@link FsmStatePort} semantics identically against both
 * {@code InMemoryFsmState} (unit) and {@code ValkeyFsmStateAdapter} (Testcontainers Valkey integration).
 */
public abstract class FsmStatePortContractTest {

    private static final Duration TTL = Duration.ofSeconds(120);

    protected abstract FsmStatePort fsm();

    protected abstract String uniqueTarget(String suffix);

    @Test
    void tryStartRunEnforcesIntervalActiveGuardAndTimeoutTakeover() {
        String target = uniqueTarget("start");
        long now = System.currentTimeMillis();

        FsmStatePort.StartRunResult s1 = fsm().tryStartRun(target, "r1", now, 5_000, now + 10_000, TTL);
        assertTrue(s1.started());
        assertEquals(FsmStatePort.RunStatus.IN_PROGRESS, fsm().getFsmState(target).orElseThrow().status());

        // Active run cannot be clobbered before timeoutAtMs
        assertFalse(fsm().tryStartRun(target, "r2", now + 100, 5_000, now + 10_100, TTL).started());

        // Timed-out active run can be superseded
        FsmStatePort.StartRunResult s2 = fsm().tryStartRun(target, "r2", now + 11_000, 5_000, now + 21_000, TTL);
        assertTrue(s2.started());
        assertEquals("r1", s2.supersededRunId());

        // Completed run respects intervalMs
        assertTrue(fsm().completeIfIdle(target, "r2", List.of("root"), now + 12_000, TTL));
        assertFalse(fsm().tryStartRun(target, "r3", now + 13_000, 5_000, now + 23_000, TTL).started());
        FsmStatePort.StartRunResult s3 = fsm().tryStartRun(target, "r3", now + 18_000, 5_000, now + 28_000, TTL);
        assertTrue(s3.started());
        assertEquals("r2", s3.supersededRunId());
    }

    @Test
    void enqueueAndClaimRespectPriorityFifoBfsDfsAndConcurrencyVisitLimits() {
        String targetP = uniqueTarget("prio");
        long now = System.currentTimeMillis();
        List<String> nodes = List.of("a", "b");
        assertTrue(fsm().tryStartRun(targetP, "r1", now, 1_000, now + 10_000, TTL).started());

        assertTrue(fsm().enqueueTask(targetP, task("t-low", "r1", "a", null, 0, 10.0, true, "a:1"), FrontierMode.PRIORITY, 10, TTL));
        assertTrue(fsm().enqueueTask(targetP, task("t-hi1", "r1", "b", null, 0, 50.0, true, "b:1"), FrontierMode.PRIORITY, 10, TTL));
        assertTrue(fsm().enqueueTask(targetP, task("t-hi2", "r1", "b", null, 0, 50.0, true, "b:2"), FrontierMode.PRIORITY, 10, TTL));

        // FIFO tie-breaking for equal priority + per-node concurrency cap of 1
        TraversalTask c1 = fsm().claimNextTask(targetP, "r1", nodes, Map.of("a", 2, "b", 1), 2, Map.of("b", 1), now + 5_000, TTL).orElseThrow();
        assertEquals("t-hi1", c1.taskId());
        // Node 'b' hit concurrency=1 -> claims 'a'
        TraversalTask c2 = fsm().claimNextTask(targetP, "r1", nodes, Map.of("a", 2, "b", 1), 2, Map.of("b", 1), now + 5_000, TTL).orElseThrow();
        assertEquals("t-low", c2.taskId());
        // Global concurrency=2 saturated
        assertTrue(fsm().claimNextTask(targetP, "r1", nodes, Map.of("a", 2, "b", 2), 2, Map.of("b", 1), now + 5_000, TTL).isEmpty());
        // Release both -> node 'b' hit maxVisits=1, so 't-hi2' cannot be claimed
        fsm().releaseInflightTask(targetP, "r1", "t-hi1", "b", true, true, TTL);
        fsm().releaseInflightTask(targetP, "r1", "t-low", "a", true, true, TTL);
        assertTrue(fsm().claimNextTask(targetP, "r1", nodes, Map.of("a", 2, "b", 2), 2, Map.of("b", 1), now + 5_000, TTL).isEmpty());

        // BFS order: oldest first; DFS order: newest first
        String targetBfs = uniqueTarget("bfs");
        assertTrue(fsm().tryStartRun(targetBfs, "rb", now, 1_000, now + 10_000, TTL).started());
        assertTrue(fsm().enqueueTask(targetBfs, task("b1", "rb", "a", null, 0, 1.0, true, "a:1"), FrontierMode.BFS, 10, TTL));
        assertTrue(fsm().enqueueTask(targetBfs, task("b2", "rb", "a", null, 0, 99.0, true, "a:2"), FrontierMode.BFS, 10, TTL));
        assertEquals("b1", fsm().claimNextTask(targetBfs, "rb", List.of("a"), Map.of("a", 2), 2, Map.of(), now + 5_000, TTL).orElseThrow().taskId());

        String targetDfs = uniqueTarget("dfs");
        assertTrue(fsm().tryStartRun(targetDfs, "rd", now, 1_000, now + 10_000, TTL).started());
        assertTrue(fsm().enqueueTask(targetDfs, task("d1", "rd", "a", null, 0, 99.0, true, "a:1"), FrontierMode.DFS, 10, TTL));
        assertTrue(fsm().enqueueTask(targetDfs, task("d2", "rd", "a", null, 0, 1.0, true, "a:2"), FrontierMode.DFS, 10, TTL));
        assertEquals("d2", fsm().claimNextTask(targetDfs, "rd", List.of("a"), Map.of("a", 2), 2, Map.of(), now + 5_000, TTL).orElseThrow().taskId());
    }

    @Test
    void claimParsedTaskBindsNodeIdPreventsDuplicatesAndBlocksPrematureCompletion() {
        String target = uniqueTarget("parsed");
        long now = System.currentTimeMillis();
        List<String> nodes = List.of("root");
        assertTrue(fsm().tryStartRun(target, "r1", now, 1_000, now + 10_000, TTL).started());
        assertTrue(fsm().enqueueTask(target, task("t1", "r1", "root", null, 0, 1.0, false, "root"), FrontierMode.PRIORITY, 10, TTL));
        assertEquals("t1", fsm().claimNextTask(target, "r1", nodes, Map.of("root", 1), 1, Map.of(), now + 5_000, TTL).orElseThrow().taskId());

        // Mismatched nodeId must not consume task
        assertTrue(fsm().claimParsedTask(target, "r1", "t1", "other", now + 10_000, TTL).isEmpty());
        // Valid claim returns task and keeps it in inflight
        Optional<TraversalTask> claimed = fsm().claimParsedTask(target, "r1", "t1", "root", now + 10_000, TTL);
        assertTrue(claimed.isPresent());
        assertEquals("t1", claimed.get().taskId());
        // Duplicate claim rejected
        assertTrue(fsm().claimParsedTask(target, "r1", "t1", "root", now + 10_000, TTL).isEmpty());
        // Run MUST NOT complete while task is still in inflight lease
        assertFalse(fsm().completeIfIdle(target, "r1", nodes, now + 100, TTL));
        // Final release allows completion
        fsm().releaseInflightTask(target, "r1", "t1", "root", true, true, TTL);
        assertEquals(NodeColor.BLACK, fsm().getNodeColor(target, "r1", "root"));
        assertTrue(fsm().completeIfIdle(target, "r1", nodes, now + 200, TTL));
    }

    @Test
    void releaseInflightPreservesGrayWasBlackAndSkipsWithoutBlackOnWhite() {
        String target = uniqueTarget("colors");
        long now = System.currentTimeMillis();
        List<String> nodes = List.of("n1");
        assertTrue(fsm().tryStartRun(target, "r1", now, 1_000, now + 10_000, TTL).started());

        // Skip white task without marking BLACK -> returns to WHITE
        assertTrue(fsm().enqueueTask(target, task("w1", "r1", "n1", null, 0, 1.0, false, "k1"), FrontierMode.PRIORITY, 10, TTL));
        assertEquals("w1", fsm().claimNextTask(target, "r1", nodes, Map.of("n1", 2), 2, Map.of(), now + 5_000, TTL).orElseThrow().taskId());
        assertEquals(NodeColor.GRAY, fsm().getNodeColor(target, "r1", "k1"));
        fsm().releaseInflightTask(target, "r1", "w1", "n1", false, true, TTL);
        assertEquals(NodeColor.WHITE, fsm().getNodeColor(target, "r1", "k1"));

        // Mark BLACK, then revisit -> GRAY_WAS_BLACK exposed as GRAY -> skip still restores BLACK
        assertTrue(fsm().enqueueTask(target, task("b1", "r1", "n1", null, 0, 1.0, false, "k1"), FrontierMode.PRIORITY, 10, TTL));
        assertEquals("b1", fsm().claimNextTask(target, "r1", nodes, Map.of("n1", 2), 2, Map.of(), now + 5_000, TTL).orElseThrow().taskId());
        fsm().releaseInflightTask(target, "r1", "b1", "n1", true, true, TTL);
        assertEquals(NodeColor.BLACK, fsm().getNodeColor(target, "r1", "k1"));

        assertTrue(fsm().enqueueTask(target, task("b2", "r1", "n1", null, 0, 1.0, true, "k1"), FrontierMode.PRIORITY, 10, TTL));
        assertEquals("b2", fsm().claimNextTask(target, "r1", nodes, Map.of("n1", 2), 2, Map.of(), now + 5_000, TTL).orElseThrow().taskId());
        assertEquals(NodeColor.GRAY, fsm().getNodeColor(target, "r1", "k1"));
        fsm().releaseInflightTask(target, "r1", "b2", "n1", false, true, TTL);
        assertEquals(NodeColor.BLACK, fsm().getNodeColor(target, "r1", "k1"));
    }

    @Test
    void reapTimedOutTasksFreesExpiredInflightSlots() {
        String target = uniqueTarget("reap");
        long now = System.currentTimeMillis();
        List<String> nodes = List.of("n1");
        assertTrue(fsm().tryStartRun(target, "r1", now, 1_000, now + 10_000, TTL).started());
        assertTrue(fsm().enqueueTask(target, task("t1", "r1", "n1", null, 0, 1.0, false, "k1"), FrontierMode.PRIORITY, 10, TTL));
        assertEquals("t1", fsm().claimNextTask(target, "r1", nodes, Map.of("n1", 1), 1, Map.of(), now + 50, TTL).orElseThrow().taskId());

        assertTrue(fsm().reapTimedOutTasks(target, "r1", now + 10, 5, TTL).isEmpty());
        assertEquals(List.of("t1"), fsm().reapTimedOutTasks(target, "r1", now + 100, 5, TTL));
        assertTrue(fsm().completeIfIdle(target, "r1", nodes, now + 150, TTL));
    }

    @Test
    void sharedContextWritesOnlyWhileInProgress() {
        String target = uniqueTarget("shared");
        long now = System.currentTimeMillis();
        assertTrue(fsm().tryStartRun(target, "r1", now, 1_000, now + 10_000, TTL).started());
        assertTrue(fsm().putShared(target, "r1", "best", 42, TTL));
        assertFalse(fsm().putShared(target, "wrong", "x", 1, TTL));
        assertEquals(42, fsm().getSharedContext(target, "r1").get("best"));

        assertTrue(fsm().completeIfIdle(target, "r1", List.of("n1"), now + 10, TTL));
        assertFalse(fsm().putShared(target, "r1", "late", true, TTL));
    }

    @Test
    void pruneFrontierRemovesMatchingQueuedTasksWithoutTouchingInflight() {
        String target = uniqueTarget("prune");
        long now = System.currentTimeMillis();
        List<String> nodes = List.of("a", "b");
        assertTrue(fsm().tryStartRun(target, "r1", now, 1_000, now + 10_000, TTL).started());
        assertTrue(fsm().enqueueTask(target, task("s1", "r1", "a", "p1", 1, 1.0, true, "a:1"), FrontierMode.PRIORITY, 10, TTL));
        assertTrue(fsm().enqueueTask(target, task("s2", "r1", "a", "p1", 1, 1.0, true, "a:2"), FrontierMode.PRIORITY, 10, TTL));
        assertTrue(fsm().enqueueTask(target, task("other", "r1", "b", "p2", 2, 1.0, true, "b:1"), FrontierMode.PRIORITY, 10, TTL));

        // Claim s1 so it is in-flight
        assertEquals("s1", fsm().claimNextTask(target, "r1", nodes, Map.of("a", 1, "b", 1), 1, Map.of(), now + 5_000, TTL).orElseThrow().taskId());
        // Siblings prune removes s2 (queued) but NOT s1 (in-flight) and NOT other (different parent)
        assertEquals(1, fsm().pruneFrontier(target, "r1", "p1", true, null, null, nodes, now + 10, TTL));
        assertFalse(fsm().isRunQueueEmpty(target, "r1", nodes));
        // Prune by target node removes 'other'
        assertEquals(1, fsm().pruneFrontier(target, "r1", null, false, "b", null, nodes, now + 20, TTL));
        assertTrue(fsm().isRunQueueEmpty(target, "r1", nodes));
    }

    @Test
    void finishRunAndCleanupRunKeysTransitionTerminalState() {
        String target = uniqueTarget("finish");
        long now = System.currentTimeMillis();
        List<String> nodes = List.of("a");
        assertTrue(fsm().tryStartRun(target, "r1", now, 1_000, now + 10_000, TTL).started());
        assertTrue(fsm().putShared(target, "r1", "k", "v", TTL));
        assertTrue(fsm().enqueueTask(target, task("t1", "r1", "a", null, 0, 1.0, false, "a"), FrontierMode.PRIORITY, 10, TTL));
        assertTrue(fsm().finishRun(target, "r1", FsmStatePort.RunStatus.ABORTED, nodes, now + 10, TTL));
        assertEquals(FsmStatePort.RunStatus.ABORTED, fsm().getFsmState(target).orElseThrow().status());
        assertFalse(fsm().finishRun(target, "r1", FsmStatePort.RunStatus.COMPLETED, nodes, now + 20, TTL));
        assertTrue(fsm().getSharedContext(target, "r1").isEmpty());
    }

    private static TraversalTask task(
            String taskId,
            String runId,
            String nodeId,
            String parentTaskId,
            int depth,
            double priority,
            boolean allowRevisit,
            String visitKey
    ) {
        return new TraversalTask(
                taskId, runId, nodeId, parentTaskId, parentTaskId != null ? "pnode" : null,
                depth, priority, 0L, 1, false, allowRevisit, visitKey, Map.of(), null
        );
    }
}
