package io.webvisitor.fetcher.traversal.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.contracts.enums.ParseSource;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.contracts.events.ParsedDataEvent;
import io.webvisitor.fetcher.classifier.domain.ResponseClassification;
import io.webvisitor.fetcher.classifier.domain.ResponseClassifierPort;
import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import io.webvisitor.fetcher.http.domain.HttpClientPort;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.fetcher.traversal.domain.TraversalTask;
import io.webvisitor.fetcher.traversal.guard.VisitGuardRegistry;
import io.webvisitor.fetcher.traversal.navigator.GraalJsNavigatorRunner;
import io.webvisitor.traversal.condition.Conditions;
import io.webvisitor.traversal.guard.VisitDecision;
import io.webvisitor.traversal.model.FrontierMode;
import io.webvisitor.traversal.model.NavigatorMode;
import io.webvisitor.traversal.model.VisitedPolicy;
import io.webvisitor.traversal.sdk.TraversalGraph;
import io.webvisitor.traversal.terminal.TerminalRules;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphTraversalServiceStage15Test {

    @Test
    void fanOutIsolatesFrameContextCanonicalizesPerRequestAndEnforcesTerminalRule() {
        InMemoryFsm fsm = new InMemoryFsm();
        List<FetchRequest> fetched = new CopyOnWriteArrayList<>();
        List<String> dispatchedTraces = new CopyOnWriteArrayList<>();
        Executor direct = Runnable::run;

        HttpClientPort http = req -> {
            fetched.add(req);
            return new FetchResponse(200, "application/json", "{}".getBytes(StandardCharsets.UTF_8), 2, null);
        };
        ResponseClassifierPort classifier = (req, resp, dedup, comp) -> {
            dispatchedTraces.add(req.traceId());
            return new ResponseClassifierPort.ClassificationOutcome(ResponseClassification.VALID, true);
        };
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        GraalJsNavigatorRunner navRunner = new GraalJsNavigatorRunner(50_000L, 10_000L, 300L);
        GraphTraversalService service = new GraphTraversalService(
                new GraphCache(), fsm, http, classifier, new VisitGuardRegistry(), navRunner, metrics, 3600, 15_000
        );

        Map<String, Object> def = TraversalGraph.bfs()
                .maxConcurrency(4)
                .visitedPolicy(VisitedPolicy.PER_REQUEST)
                .bounds(b -> b.maxDepth(3).maxTasksPerRun(50).maxFanOutPerTask(10))
                .guards(g -> g.originScope(o -> o.sameOriginAsRoot(true).blockPrivateNetworks(false)).excludeStaticAssets())
                .terminalRule(TerminalRules.urlPathRegex(".*/items/\\d+$"))
                .root("catalog", "https://shop.example/catalog")
                .node("detail", "https://shop.example/items/{id}", n -> n.eagerSlotRelease(false))
                .fanOut("catalog", "detail", f -> f.itemsKey("items").mapItemField("id", "id"))
                .buildDefinition();

        service.onGraphUpdate(new GraphUpdateEvent("t-fo", 1, TargetStatus.ACTIVE, Map.of(), def, Instant.now()));
        service.tickRootTriggers();

        waitFor(() -> dispatchedTraces.size() >= 1, 2000);
        String rootTrace = dispatchedTraces.get(0);

        service.onParsedData(new ParsedDataEvent(
                rootTrace, "t-fo", "catalog", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("items", List.of(
                        Map.of("id", "1"),
                        Map.of("id", "2"),
                        Map.of("id", "1")
                ))
        ));

        waitFor(() -> fetched.size() >= 3, 2000);
        long detailFetches = fetched.stream().filter(r -> r.nodeId().equals("detail")).count();
        assertTrue(detailFetches >= 2, "Expected detail fetches for item 1 and 2");
        assertTrue(fetched.stream().anyMatch(r -> r.url().equals("https://shop.example/items/1")));
        assertTrue(fetched.stream().anyMatch(r -> r.url().equals("https://shop.example/items/2")));
        // Attempt to expand from terminal node must NOT enqueue anything
        String itemTrace = dispatchedTraces.stream().filter(t -> !t.equals(rootTrace)).findFirst().orElseThrow();
        service.onParsedData(new ParsedDataEvent(
                itemTrace, "t-fo", "detail", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("items", List.of(Map.of("id", "99")))
        ));
        assertFalse(fetched.stream().anyMatch(r -> r.url().contains("/99")));
        navRunner.shutdown();
        service.shutdown();
    }

    @Test
    void preFetchGuardSkipReleasesSlotWithoutBlackAndEagerSlotReleaseCompletesRun() {
        InMemoryFsm fsm = new InMemoryFsm();
        AtomicInteger classifierCalls = new AtomicInteger();
        HttpClientPort http = req -> new FetchResponse(200, "application/json", "{}".getBytes(StandardCharsets.UTF_8), 1, null);
        ResponseClassifierPort classifier = (req, resp, dedup, comp) -> {
            classifierCalls.incrementAndGet();
            return new ResponseClassifierPort.ClassificationOutcome(ResponseClassification.VALID, true);
        };
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        GraphTraversalService service = new GraphTraversalService(
                new GraphCache(), fsm, http, classifier, 3600, 15_000, Runnable::run
        );

        Map<String, Object> def = TraversalGraph.priority()
                .maxConcurrency(2)
                .visitedPolicy(VisitedPolicy.PER_NODE)
                .guards(g -> g.originScope(o -> o.sameOriginAsRoot(true).blockPrivateNetworks(false)).excludeStaticAssets())
                .terminalNode("leaf", "https://shop.example/static/banner.png", n -> n.eagerSlotRelease(true))
                .root("root", "https://shop.example/static/banner.png")
                .buildDefinition();
        // Root triggers static asset guard skip -> must NOT mark node BLACK
        service.onGraphUpdate(new GraphUpdateEvent("t-skip", 1, TargetStatus.ACTIVE, Map.of(), def, Instant.now()));
        service.tickRootTriggers();
        assertEquals(0, classifierCalls.get());
        String runId = fsm.getFsmState("t-skip").orElseThrow().runId();
        assertEquals(NodeColor.WHITE, fsm.getNodeColor("t-skip", runId, "root"));

        // Eager slot release on terminal node frees slot immediately after classifier dispatch
        Map<String, Object> eagerDef = Map.of(
                "max_concurrency", 2,
                "visited_policy", "PER_NODE",
                "nodes", List.of(Map.of(
                        "id", "eager-root",
                        "url", "https://shop.example/items/1",
                        "root", true,
                        "terminal", true,
                        "eager_slot_release", true
                ))
        );
        service.onGraphUpdate(new GraphUpdateEvent("t-eager", 1, TargetStatus.ACTIVE, Map.of(), eagerDef, Instant.now()));
        service.tickRootTriggers();
        assertEquals(1, classifierCalls.get());
        assertEquals(FsmStatePort.RunStatus.COMPLETED, fsm.getFsmState("t-eager").orElseThrow().status());
        service.shutdown();
    }

    @Test
    void navigatorAppendAndAbortRunDiscardsInFlightHttpResult() {
        InMemoryFsm fsm = new InMemoryFsm();
        AtomicInteger classifierCalls = new AtomicInteger();
        HttpClientPort http = req -> new FetchResponse(200, "application/json", "{}".getBytes(StandardCharsets.UTF_8), 1, null);
        ResponseClassifierPort classifier = (req, resp, dedup, comp) -> {
            classifierCalls.incrementAndGet();
            return new ResponseClassifierPort.ClassificationOutcome(ResponseClassification.VALID, true);
        };
        GraalJsNavigatorRunner navRunner = new GraalJsNavigatorRunner(50_000L, 10_000L, 300L);
        GraphTraversalService service = new GraphTraversalService(
                new GraphCache(), fsm, http, classifier, new VisitGuardRegistry(), navRunner, new SimpleMeterRegistry(), 3600, 15_000
        );

        Map<String, Object> def = TraversalGraph.priority()
                .maxConcurrency(2)
                .root("r", "https://shop.example/r")
                .node("child", "https://shop.example/child")
                .navigator(
                        "function navigate(ctx, tools) { tools.setShared('seen', true); tools.enqueue('child'); }",
                        NavigatorMode.APPEND
                )
                .buildDefinition();

        service.onGraphUpdate(new GraphUpdateEvent("t-nav", 1, TargetStatus.ACTIVE, Map.of(), def, Instant.now()));
        service.tickRootTriggers();
        waitFor(() -> classifierCalls.get() >= 1, 2000);
        String runId = fsm.getFsmState("t-nav").orElseThrow().runId();
        TraversalTask rootTask = fsm.allTasks(runId).stream().filter(t -> t.nodeId().equals("r")).findFirst().orElseThrow();
        service.onParsedData(new ParsedDataEvent(rootTask.taskId(), "t-nav", "r", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()));
        waitFor(() -> classifierCalls.get() >= 2, 2000);
        assertEquals(true, fsm.getSharedContext("t-nav", runId).get("seen"));

        // Abort run when navigator emits abortRun
        Map<String, Object> abortDef = TraversalGraph.priority()
                .maxConcurrency(2)
                .root("r", "https://shop.example/r")
                .navigator("function navigate(ctx, tools) { tools.abortRun('STOP_NOW'); }", NavigatorMode.REPLACE)
                .buildDefinition();
        service.onGraphUpdate(new GraphUpdateEvent("t-abort", 1, TargetStatus.ACTIVE, Map.of(), abortDef, Instant.now()));
        service.tickRootTriggers();
        waitFor(() -> classifierCalls.get() >= 3, 2000);
        String abortRunId = fsm.getFsmState("t-abort").orElseThrow().runId();
        TraversalTask abortTask = fsm.allTasks(abortRunId).stream().findFirst().orElseThrow();
        service.onParsedData(new ParsedDataEvent(abortTask.taskId(), "t-abort", "r", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()));
        assertEquals(FsmStatePort.RunStatus.ABORTED, fsm.getFsmState("t-abort").orElseThrow().status());

        navRunner.shutdown();
        service.shutdown();
    }

    private static void waitFor(java.util.function.BooleanSupplier cond, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!cond.getAsBoolean() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static final class InMemoryFsm implements FsmStatePort {
        private final Map<String, FsmSnapshot> states = new ConcurrentHashMap<>();
        private final Map<String, List<TraversalTask>> queues = new ConcurrentHashMap<>();
        private final Map<String, TraversalTask> tasks = new ConcurrentHashMap<>();
        private final Map<String, TraversalTask> inflight = new ConcurrentHashMap<>();
        private final Map<String, NodeColor> colors = new ConcurrentHashMap<>();
        private final Map<String, Map<String, Object>> shared = new ConcurrentHashMap<>();
        private final AtomicLong seq = new AtomicLong();

        List<TraversalTask> allTasks(String runId) {
            return tasks.values().stream().filter(t -> t.runId().equals(runId)).toList();
        }

        @Override
        public synchronized StartRunResult tryStartRunV2(String targetId, String runId, long nowMs, long intervalMs, long timeoutAtMs, Duration stateTtl) {
            FsmSnapshot existing = states.get(targetId);
            if (existing != null && existing.status() == RunStatus.IN_PROGRESS && nowMs < existing.timeoutAtMs()) {
                return new StartRunResult(false, null);
            }
            if (existing != null && existing.status() != RunStatus.IN_PROGRESS && (nowMs - existing.lastTransitionAtMs()) < intervalMs) {
                return new StartRunResult(false, null);
            }
            states.put(targetId, new FsmSnapshot(runId, RunStatus.IN_PROGRESS, Map.of(), nowMs, timeoutAtMs));
            queues.put(runId, new ArrayList<>());
            shared.put(runId, new LinkedHashMap<>());
            return new StartRunResult(true, existing != null ? existing.runId() : null);
        }

        @Override
        public synchronized boolean enqueueTask(String targetId, TraversalTask task, FrontierMode mode, int maxTasks, Duration runTtl) {
            long s = seq.getAndIncrement();
            double score = switch (mode) {
                case BFS -> -s;
                case DFS -> s;
                case PRIORITY -> task.priority();
            };
            TraversalTask stored = new TraversalTask(
                    task.taskId(), task.runId(), task.nodeId(), task.parentTaskId(), task.parentNodeId(),
                    task.depth(), score, s, task.attempt(), task.knownTerminal(), task.allowRevisit(),
                    task.visitKey(), task.frameContext(), task.parentUrl()
            );
            tasks.put(stored.taskId(), stored);
            queues.computeIfAbsent(task.runId(), k -> new ArrayList<>()).add(stored);
            return true;
        }

        @Override
        public synchronized Optional<TraversalTask> claimNextTask(
                String targetId, String runId, List<String> nodeIds,
                Map<String, Integer> nodeMaxConc, int globalMaxConc, Map<String, Integer> nodeMaxVisits,
                long deadlineMs, Duration runTtl
        ) {
            List<TraversalTask> q = queues.getOrDefault(runId, List.of());
            if (q.isEmpty()) return Optional.empty();
            q.sort(Comparator.comparingDouble(TraversalTask::priority).reversed()
                    .thenComparingLong(TraversalTask::sequenceNo));
            while (!q.isEmpty()) {
                TraversalTask next = q.remove(0);
                String cKey = runId + ":" + next.visitKey();
                NodeColor c = colors.getOrDefault(cKey, NodeColor.WHITE);
                if (!next.allowRevisit() && (c == NodeColor.GRAY || c == NodeColor.BLACK)) {
                    continue;
                }
                colors.put(cKey, NodeColor.GRAY);
                inflight.put(next.taskId(), next);
                return Optional.of(next);
            }
            return Optional.empty();
        }

        @Override
        public synchronized Optional<TraversalTask> releaseInflightTask(
                String targetId, String runId, String taskId, String nodeId,
                boolean markVisitedBlack, boolean deleteTask, Duration runTtl
        ) {
            TraversalTask t = inflight.remove(taskId);
            if (t == null) return Optional.empty();
            String cKey = runId + ":" + t.visitKey();
            if (markVisitedBlack) {
                colors.put(cKey, NodeColor.BLACK);
            } else {
                colors.remove(cKey);
            }
            if (deleteTask) {
                tasks.remove(taskId);
            }
            return Optional.of(t);
        }

        @Override
        public synchronized boolean putShared(String targetId, String runId, String key, Object value, Duration runTtl) {
            shared.computeIfAbsent(runId, k -> new LinkedHashMap<>()).put(key, value);
            return true;
        }

        @Override
        public synchronized Map<String, Object> getSharedContext(String targetId, String runId) {
            return new LinkedHashMap<>(shared.getOrDefault(runId, Map.of()));
        }

        @Override
        public synchronized boolean isRunQueueEmpty(String targetId, String runId, List<String> allNodeIds) {
            return queues.getOrDefault(runId, List.of()).isEmpty();
        }

        @Override
        public synchronized boolean completeIfIdleV2(String targetId, String runId, List<String> allNodeIds, long nowMs, Duration statusTtl) {
            FsmSnapshot snap = states.get(targetId);
            if (snap == null || !snap.runId().equals(runId) || snap.status() != RunStatus.IN_PROGRESS) return false;
            boolean hasInflight = inflight.values().stream().anyMatch(t -> t.runId().equals(runId));
            if (hasInflight || !isRunQueueEmpty(targetId, runId, allNodeIds)) return false;
            states.put(targetId, new FsmSnapshot(runId, RunStatus.COMPLETED, Map.of(), nowMs, snap.timeoutAtMs()));
            return true;
        }

        @Override
        public synchronized boolean finishRun(String targetId, String runId, RunStatus finalStatus, List<String> allNodeIds, long nowMs, Duration statusTtl) {
            FsmSnapshot snap = states.get(targetId);
            if (snap == null || !snap.runId().equals(runId)) return false;
            states.put(targetId, new FsmSnapshot(runId, finalStatus, Map.of(), nowMs, snap.timeoutAtMs()));
            queues.remove(runId);
            return true;
        }

        @Override
        public synchronized NodeColor getNodeColor(String targetId, String runId, String visitKey) {
            return colors.getOrDefault(runId + ":" + visitKey, NodeColor.WHITE);
        }

        @Override public synchronized boolean tryStartRun(String t, String r, Map<String, Object> c, long n, long i, long to, Duration ttl) { return false; }
        @Override public synchronized Optional<FsmSnapshot> getFsmState(String t) { return Optional.ofNullable(states.get(t)); }
        @Override public boolean updateContext(String t, String r, Map<String, Object> c, long to, Duration ttl) { return false; }
        @Override public void markRunCompleted(String t, String r, Duration ttl) {}
        @Override public Optional<ClaimedNode> claimNextNode(String t, String r, String tr, Set<String> rev, Duration ttl) { return Optional.empty(); }
        @Override public boolean completeIfIdle(String t, String r, long n, Duration ttl) { return false; }
        @Override public void setNodeColor(String t, String r, String n, NodeColor c, Duration ttl) {}
        @Override public boolean hasActiveGrayNodes(String t, String r) { return false; }
        @Override public void enqueueNode(String t, String r, String n, double p, Duration ttl) {}
        @Override public Optional<String> popHighestPriorityNode(String t, String r) { return Optional.empty(); }
        @Override public boolean isQueueEmpty(String t, String r) { return true; }
        @Override public void registerTrace(String t, String r, String tr, String n, Duration ttl) {}
        @Override public boolean consumeTrace(String t, String r, String tr, String n) { return false; }
    }
}
