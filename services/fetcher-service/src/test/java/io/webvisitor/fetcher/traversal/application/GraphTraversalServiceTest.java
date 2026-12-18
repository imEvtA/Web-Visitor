package io.webvisitor.fetcher.traversal.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.contracts.enums.ParseSource;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.contracts.events.ParsedDataEvent;
import io.webvisitor.fetcher.classifier.application.ResponseClassifierService;
import io.webvisitor.fetcher.classifier.domain.EventPublisherPort;
import io.webvisitor.fetcher.classifier.domain.ResponseClassifierPort;
import io.webvisitor.fetcher.classifier.domain.ValkeyCachePort;
import io.webvisitor.fetcher.classifier.domain.ValkeyDedupPort;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import io.webvisitor.fetcher.http.domain.HttpClientPort;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GraphTraversalServiceTest {

    private static final Executor DIRECT_EXECUTOR = Runnable::run;

    @Test
    void traversesThreeNodesByPriorityMaintainsColorsPreventsCyclesAndStopsStickyRevisit() {
        InMemoryFsmState fsm = new InMemoryFsmState();
        GraphCache graphCache = new GraphCache();
        List<String> executedOrder = new ArrayList<>();
        Map<String, List<String>> tracesByNode = new LinkedHashMap<>();

        HttpClientPort httpClient = request -> {
            executedOrder.add(request.nodeId() + ":" + request.url());
            tracesByNode.computeIfAbsent(request.nodeId(), k -> new ArrayList<>()).add(request.traceId());
            return new FetchResponse(200, "application/json", "{}".getBytes(StandardCharsets.UTF_8), 5, null);
        };

        ValkeyCachePort cachePort = mock(ValkeyCachePort.class);
        when(cachePort.writeOnce(any(), any(), any())).thenReturn(true);
        ResponseClassifierService classifier = new ResponseClassifierService(
                cachePort,
                mock(ValkeyDedupPort.class),
                mock(EventPublisherPort.class),
                new SimpleMeterRegistry(),
                120,
                86400
        );

        GraphTraversalService traversal = new GraphTraversalService(
                graphCache, fsm, httpClient, classifier, 3600, 100, DIRECT_EXECUTOR
        );

        GraphUpdateEvent graphEvent = new GraphUpdateEvent(
                "sniper-1",
                1,
                TargetStatus.ACTIVE,
                Map.of("compression", "none", "dedup", false, "interval_ms", 60_000, "run_timeout_ms", 5_000),
                Map.of(
                        "nodes", List.of(
                                Map.of("id", "events-html", "url", "http://mock/events", "root", true, "priority", 1),
                                Map.of("id", "vip-check", "url", "http://mock/api/events/{event_id}/vip-reserve-check", "priority", 100),
                                Map.of("id", "seats-api", "url", "http://mock/api/events/{event_id}/seats?cursor={next_cursor}", "priority", 10)
                        ),
                        "transitions", List.of(
                                Map.of("from", "events-html", "to", "vip-check", "priority", 100),
                                Map.of("from", "events-html", "to", "seats-api", "priority", 10),
                                Map.of("from", "seats-api", "to", "seats-api", "when_key", "has_next_page", "when_equals", true, "priority", 50, "allow_revisit", true)
                        )
                ),
                Instant.now()
        );
        traversal.onGraphUpdate(graphEvent);

        // 1. Root tick executes events-html
        traversal.tickRootTriggers();
        assertEquals(List.of("events-html:http://mock/events"), executedOrder);
        String runId1 = fsm.getFsmState("sniper-1").orElseThrow().runId();
        assertEquals(NodeColor.GRAY, fsm.getNodeColor("sniper-1", runId1, "events-html"));
        assertEquals(FsmStatePort.RunStatus.IN_PROGRESS, fsm.getFsmState("sniper-1").orElseThrow().status());

        // 2. ParsedData from events-html WITHOUT next_cursor -> missing placeholder renders as empty string
        String eventsTrace = tracesByNode.get("events-html").get(0);
        traversal.onParsedData(new ParsedDataEvent(
                eventsTrace, "sniper-1", "events-html", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("event_id", "evt-101")
        ));
        assertEquals(NodeColor.BLACK, fsm.getNodeColor("sniper-1", runId1, "events-html"));
        assertEquals(3, executedOrder.size());
        assertEquals("vip-check:http://mock/api/events/evt-101/vip-reserve-check", executedOrder.get(1));
        assertEquals("seats-api:http://mock/api/events/evt-101/seats?cursor=", executedOrder.get(2));

        // 3. Revisit allowed on seats-api when has_next_page == true
        String seatsTrace1 = tracesByNode.get("seats-api").get(0);
        traversal.onParsedData(new ParsedDataEvent(
                seatsTrace1, "sniper-1", "seats-api", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("has_next_page", true, "next_cursor", "page-2")
        ));
        assertEquals(4, executedOrder.size());
        assertEquals("seats-api:http://mock/api/events/evt-101/seats?cursor=page-2", executedOrder.get(3));

        // 4. Duplicate ParsedDataEvent with already-consumed traceId is idempotently ignored
        traversal.onParsedData(new ParsedDataEvent(
                eventsTrace, "sniper-1", "events-html", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("event_id", "evt-101")
        ));
        assertEquals(4, executedOrder.size());

        // 5. Leaf completion + seats-api page 2 omitting has_next_page (must NOT loop on sticky mergedContext!)
        String vipTrace = tracesByNode.get("vip-check").get(0);
        String seatsTrace2 = tracesByNode.get("seats-api").get(1);
        traversal.onParsedData(new ParsedDataEvent(
                vipTrace, "sniper-1", "vip-check", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        ));
        traversal.onParsedData(new ParsedDataEvent(
                seatsTrace2, "sniper-1", "seats-api", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        ));
        assertEquals(4, executedOrder.size());
        assertEquals(FsmStatePort.RunStatus.COMPLETED, fsm.getFsmState("sniper-1").orElseThrow().status());

        fsm.expireTimeout("sniper-1");
        traversal.tickRootTriggers();
        assertEquals(runId1, fsm.getFsmState("sniper-1").orElseThrow().runId());

        // 6. Once interval elapses for COMPLETED run, next run starts
        fsm.backdateLastTransition("sniper-1", 120_000L);
        traversal.tickRootTriggers();
        String runId2 = fsm.getFsmState("sniper-1").orElseThrow().runId();
        assertNotEquals(runId1, runId2);
        assertEquals(5, executedOrder.size());
    }

    @Test
    void doesNotClobberActiveRunRecoversOnTimeoutAndIgnoresStaleRunParsedData() {
        InMemoryFsmState fsm = new InMemoryFsmState();
        GraphCache graphCache = new GraphCache();
        List<String> executedOrder = new ArrayList<>();
        List<String> capturedTraces = new ArrayList<>();

        HttpClientPort httpClient = request -> {
            executedOrder.add(request.nodeId());
            capturedTraces.add(request.traceId());
            return new FetchResponse(200, "text/html", "<html>ok</html>".getBytes(StandardCharsets.UTF_8), 5, null);
        };
        ValkeyCachePort cachePort = mock(ValkeyCachePort.class);
        when(cachePort.writeOnce(any(), any(), any())).thenReturn(true);
        ResponseClassifierService classifier = new ResponseClassifierService(
                cachePort, mock(ValkeyDedupPort.class), mock(EventPublisherPort.class),
                new SimpleMeterRegistry(), 120, 86400
        );
        GraphTraversalService traversal = new GraphTraversalService(
                graphCache, fsm, httpClient, classifier, 3600, 10_000, DIRECT_EXECUTOR
        );

        traversal.onGraphUpdate(new GraphUpdateEvent(
                "fast-sniper",
                1,
                TargetStatus.ACTIVE,
                Map.of("interval_ms", 300, "run_timeout_ms", 10_000),
                Map.of("nodes", List.of(Map.of("id", "root", "url", "http://mock/events", "root", true))),
                Instant.now()
        ));

        traversal.tickRootTriggers();
        String runId1 = fsm.getFsmState("fast-sniper").orElseThrow().runId();
        String run1Trace = capturedTraces.get(0);
        assertEquals(FsmStatePort.RunStatus.IN_PROGRESS, fsm.getFsmState("fast-sniper").orElseThrow().status());

        // Interval elapsed (> 300ms), but run is IN_PROGRESS and timeoutAtMs has NOT expired -> must NOT clobber
        fsm.backdateLastTransition("fast-sniper", 500L);
        traversal.tickRootTriggers();
        assertEquals(runId1, fsm.getFsmState("fast-sniper").orElseThrow().runId());
        assertEquals(1, executedOrder.size());

        // Now timeout expires while IN_PROGRESS -> recovery starts a new runId
        fsm.expireTimeout("fast-sniper");
        traversal.tickRootTriggers();
        String runId2 = fsm.getFsmState("fast-sniper").orElseThrow().runId();
        assertFalse(runId1.equals(runId2));
        assertEquals(2, executedOrder.size());

        // Late ParsedDataEvent from Run 1 must NOT corrupt Run 2 (must keep root GRAY and Run 2 IN_PROGRESS)
        traversal.onParsedData(new ParsedDataEvent(
                run1Trace, "fast-sniper", "root", Instant.now(), 1, ParseSource.VM, 1.0, Map.of("stale", true)
        ));
        assertEquals(NodeColor.GRAY, fsm.getNodeColor("fast-sniper", runId2, "root"));
        assertEquals(FsmStatePort.RunStatus.IN_PROGRESS, fsm.getFsmState("fast-sniper").orElseThrow().status());
        assertTrue(fsm.getFsmState("fast-sniper").orElseThrow().context().isEmpty());
    }

    @Test
    void doesNotLeakGrayNodeOnUnknownTransitionTargetOrFetchException() {
        InMemoryFsmState fsm = new InMemoryFsmState();
        GraphCache graphCache = new GraphCache();
        List<String> rootTraces = new ArrayList<>();

        HttpClientPort failingHttp = request -> {
            if ("root".equals(request.nodeId())) {
                rootTraces.add(request.traceId());
            }
            if ("flaky".equals(request.nodeId())) {
                throw new RuntimeException("simulated network failure");
            }
            return new FetchResponse(200, "text/html", "<html>ok</html>".getBytes(StandardCharsets.UTF_8), 5, null);
        };
        ValkeyCachePort cachePort = mock(ValkeyCachePort.class);
        when(cachePort.writeOnce(any(), any(), any())).thenReturn(true);
        ResponseClassifierService classifier = new ResponseClassifierService(
                cachePort, mock(ValkeyDedupPort.class), mock(EventPublisherPort.class),
                new SimpleMeterRegistry(), 120, 86400
        );
        GraphTraversalService traversal = new GraphTraversalService(
                graphCache, fsm, failingHttp, classifier, 3600, 10_000, DIRECT_EXECUTOR
        );

        traversal.onGraphUpdate(new GraphUpdateEvent(
                "resilience-target",
                1,
                TargetStatus.ACTIVE,
                Map.of("interval_ms", 60_000, "run_timeout_ms", 10_000),
                Map.of(
                        "nodes", List.of(
                                Map.of("id", "root", "url", "http://mock/root", "root", true),
                                Map.of("id", "flaky", "url", "http://mock/flaky")
                        ),
                        "transitions", List.of(
                                Map.of("from", "root", "to", "missing-node", "priority", 100),
                                Map.of("from", "root", "to", "flaky", "priority", 10)
                        )
                ),
                Instant.now()
        ));

        traversal.tickRootTriggers();
        String runId = fsm.getFsmState("resilience-target").orElseThrow().runId();

        // root completes with empty transition_data -> claims missing-node (marked BLACK, not GRAY) and flaky (throws -> BLACK)
        traversal.onParsedData(new ParsedDataEvent(
                rootTraces.get(0), "resilience-target", "root", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        ));

        assertEquals(NodeColor.BLACK, fsm.getNodeColor("resilience-target", runId, "missing-node"));
        assertEquals(NodeColor.BLACK, fsm.getNodeColor("resilience-target", runId, "flaky"));
        assertEquals(FsmStatePort.RunStatus.COMPLETED, fsm.getFsmState("resilience-target").orElseThrow().status());
    }

    @Test
    void validatesParsedDataFailFastBindsTraceToNodeAndResumesOrphanedQueueOnTick() {
        FsmStatePort mockFsm = mock(FsmStatePort.class);
        GraphTraversalService failFastService = new GraphTraversalService(
                new GraphCache(), mockFsm, mock(HttpClientPort.class), mock(ResponseClassifierPort.class),
                3600, 10_000, DIRECT_EXECUTOR
        );

        assertThrows(IllegalArgumentException.class, () -> failFastService.onParsedData(null));
        assertThrows(IllegalArgumentException.class, () -> failFastService.onParsedData(new ParsedDataEvent(
                " ", "t1", "n1", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        )));
        assertThrows(IllegalArgumentException.class, () -> failFastService.onParsedData(new ParsedDataEvent(
                "tr-1", "t1:bad", "n1", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        )));
        assertThrows(IllegalArgumentException.class, () -> failFastService.onParsedData(new ParsedDataEvent(
                "tr-1", "t1", "n1:bad", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        )));
        verifyNoInteractions(mockFsm);

        // Resume orphaned IN_PROGRESS queue on tickRootTriggers() and bind trace to node_id
        InMemoryFsmState fsm = new InMemoryFsmState();
        GraphCache graphCache = new GraphCache();
        List<String> executed = new ArrayList<>();
        List<String> traces = new ArrayList<>();

        HttpClientPort httpClient = request -> {
            executed.add(request.nodeId());
            traces.add(request.traceId());
            return new FetchResponse(200, "text/html", "<html>ok</html>".getBytes(StandardCharsets.UTF_8), 5, null);
        };
        ValkeyCachePort cachePort = mock(ValkeyCachePort.class);
        when(cachePort.writeOnce(any(), any(), any())).thenReturn(true);
        ResponseClassifierService classifier = new ResponseClassifierService(
                cachePort, mock(ValkeyDedupPort.class), mock(EventPublisherPort.class),
                new SimpleMeterRegistry(), 120, 86400
        );
        GraphTraversalService traversal = new GraphTraversalService(
                graphCache, fsm, httpClient, classifier, 3600, 10_000, DIRECT_EXECUTOR
        );
        traversal.onGraphUpdate(new GraphUpdateEvent(
                "resume-target", 1, TargetStatus.ACTIVE,
                Map.of("interval_ms", 60_000, "run_timeout_ms", 10_000),
                Map.of("nodes", List.of(
                        Map.of("id", "root", "url", "http://mock/root", "root", true),
                        Map.of("id", "child", "url", "http://mock/child")
                )),
                Instant.now()
        ));

        long now = System.currentTimeMillis();
        assertTrue(fsm.tryStartRun("resume-target", "run-existing", Map.of(), now, 60_000, now + 10_000, Duration.ofSeconds(120)));
        fsm.enqueueNode("resume-target", "run-existing", "child", 10.0, Duration.ofSeconds(120));
        fsm.enqueueNode("resume-target", "run-existing", "unknown-queued", 1.0, Duration.ofSeconds(120));

        traversal.tickRootTriggers();
        assertEquals("run-existing", fsm.getFsmState("resume-target").orElseThrow().runId());
        assertEquals(List.of("child"), executed);
        assertEquals(NodeColor.BLACK, fsm.getNodeColor("resume-target", "run-existing", "unknown-queued"));
        assertEquals(NodeColor.GRAY, fsm.getNodeColor("resume-target", "run-existing", "child"));

        // Mismatched nodeId must NOT consume child's trace
        traversal.onParsedData(new ParsedDataEvent(
                traces.get(0), "resume-target", "root", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        ));
        assertEquals(NodeColor.GRAY, fsm.getNodeColor("resume-target", "run-existing", "child"));
        assertEquals(FsmStatePort.RunStatus.IN_PROGRESS, fsm.getFsmState("resume-target").orElseThrow().status());

        // Matching nodeId completes run
        traversal.onParsedData(new ParsedDataEvent(
                traces.get(0), "resume-target", "child", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        ));
        assertEquals(NodeColor.BLACK, fsm.getNodeColor("resume-target", "run-existing", "child"));
        assertEquals(FsmStatePort.RunStatus.COMPLETED, fsm.getFsmState("resume-target").orElseThrow().status());
    }

    private static final class InMemoryFsmState implements FsmStatePort {
        private final Map<String, FsmSnapshot> snapshots = new HashMap<>();
        private final Map<String, Map<String, NodeColor>> colors = new HashMap<>();
        private final Map<String, PriorityQueue<QueuedNode>> queues = new HashMap<>();
        private final Map<String, Map<String, String>> traces = new HashMap<>();

        @Override
        public synchronized boolean tryStartRun(
                String targetId,
                String runId,
                Map<String, Object> context,
                long nowMs,
                long intervalMs,
                long timeoutAtMs,
                Duration ttl
        ) {
            FsmSnapshot existing = snapshots.get(targetId);
            if (existing != null) {
                if (existing.status() == RunStatus.COMPLETED) {
                    if ((nowMs - existing.lastTransitionAtMs()) < intervalMs) {
                        return false;
                    }
                } else if (nowMs < existing.timeoutAtMs()) {
                    return false;
                }
            }
            snapshots.put(targetId, new FsmSnapshot(
                    runId, RunStatus.IN_PROGRESS, new HashMap<>(context), nowMs, timeoutAtMs
            ));
            return true;
        }

        @Override
        public synchronized Optional<FsmSnapshot> getFsmState(String targetId) {
            return Optional.ofNullable(snapshots.get(targetId));
        }

        @Override
        public synchronized boolean updateContext(String targetId, String runId, Map<String, Object> context, long timeoutAtMs, Duration ttl) {
            FsmSnapshot prev = snapshots.get(targetId);
            if (prev == null || !runId.equals(prev.runId()) || prev.status() != RunStatus.IN_PROGRESS) {
                return false;
            }
            snapshots.put(targetId, new FsmSnapshot(
                    prev.runId(), prev.status(), new HashMap<>(context), System.currentTimeMillis(), timeoutAtMs
            ));
            return true;
        }

        @Override
        public synchronized void markRunCompleted(String targetId, String runId, Duration ttl) {
            FsmSnapshot prev = snapshots.get(targetId);
            if (prev != null && runId.equals(prev.runId()) && prev.status() == RunStatus.IN_PROGRESS) {
                snapshots.put(targetId, new FsmSnapshot(
                        prev.runId(), RunStatus.COMPLETED, prev.context(), System.currentTimeMillis(), prev.timeoutAtMs()
                ));
            }
        }

        @Override
        public synchronized Optional<ClaimedNode> claimNextNode(
                String targetId,
                String runId,
                String traceId,
                Set<String> revisitAllowedNodeIds,
                Duration ttl
        ) {
            FsmSnapshot snapshot = snapshots.get(targetId);
            if (snapshot == null || !runId.equals(snapshot.runId()) || snapshot.status() != RunStatus.IN_PROGRESS) {
                return Optional.empty();
            }
            PriorityQueue<QueuedNode> q = queues.get(targetId + ":" + runId);
            while (q != null && !q.isEmpty()) {
                String nodeId = q.poll().nodeId();
                NodeColor color = getNodeColor(targetId, runId, nodeId);
                if (color == NodeColor.GRAY) {
                    continue;
                }
                if (color == NodeColor.BLACK && (revisitAllowedNodeIds == null || !revisitAllowedNodeIds.contains(nodeId))) {
                    continue;
                }
                setNodeColor(targetId, runId, nodeId, NodeColor.GRAY, ttl);
                registerTrace(targetId, runId, traceId, nodeId, ttl);
                return Optional.of(new ClaimedNode(nodeId, Map.copyOf(snapshot.context())));
            }
            return Optional.empty();
        }

        @Override
        public synchronized boolean completeIfIdle(String targetId, String runId, long nowMs, Duration ttl) {
            FsmSnapshot prev = snapshots.get(targetId);
            if (prev == null || !runId.equals(prev.runId()) || prev.status() != RunStatus.IN_PROGRESS) {
                return false;
            }
            if (!isQueueEmpty(targetId, runId) || hasActiveGrayNodes(targetId, runId)) {
                return false;
            }
            snapshots.put(targetId, new FsmSnapshot(
                    prev.runId(), RunStatus.COMPLETED, prev.context(), nowMs, prev.timeoutAtMs()
            ));
            return true;
        }

        @Override
        public synchronized void setNodeColor(String targetId, String runId, String nodeId, NodeColor color, Duration ttl) {
            colors.computeIfAbsent(targetId + ":" + runId, k -> new HashMap<>()).put(nodeId, color);
        }

        @Override
        public synchronized NodeColor getNodeColor(String targetId, String runId, String nodeId) {
            return colors.getOrDefault(targetId + ":" + runId, Map.of()).getOrDefault(nodeId, NodeColor.WHITE);
        }

        @Override
        public synchronized boolean hasActiveGrayNodes(String targetId, String runId) {
            return colors.getOrDefault(targetId + ":" + runId, Map.of()).containsValue(NodeColor.GRAY);
        }

        @Override
        public synchronized void enqueueNode(String targetId, String runId, String nodeId, double priority, Duration ttl) {
            PriorityQueue<QueuedNode> q = queues.computeIfAbsent(
                    targetId + ":" + runId,
                    k -> new PriorityQueue<>(Comparator.comparingDouble(QueuedNode::priority).reversed())
            );
            q.removeIf(item -> item.nodeId().equals(nodeId));
            q.add(new QueuedNode(nodeId, priority));
        }

        @Override
        public synchronized Optional<String> popHighestPriorityNode(String targetId, String runId) {
            PriorityQueue<QueuedNode> q = queues.get(targetId + ":" + runId);
            if (q == null || q.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(q.poll().nodeId());
        }

        @Override
        public synchronized boolean isQueueEmpty(String targetId, String runId) {
            PriorityQueue<QueuedNode> q = queues.get(targetId + ":" + runId);
            return q == null || q.isEmpty();
        }

        @Override
        public synchronized void registerTrace(String targetId, String runId, String traceId, String nodeId, Duration ttl) {
            traces.computeIfAbsent(targetId + ":" + runId, k -> new HashMap<>()).put(traceId, nodeId);
        }

        @Override
        public synchronized boolean consumeTrace(String targetId, String runId, String traceId, String nodeId) {
            Map<String, String> runTraces = traces.get(targetId + ":" + runId);
            if (runTraces == null || !nodeId.equals(runTraces.get(traceId))) {
                return false;
            }
            runTraces.remove(traceId);
            return true;
        }

        synchronized void expireTimeout(String targetId) {
            FsmSnapshot prev = snapshots.get(targetId);
            snapshots.put(targetId, new FsmSnapshot(
                    prev.runId(), prev.status(), prev.context(), prev.lastTransitionAtMs(), System.currentTimeMillis() - 1
            ));
        }

        synchronized void backdateLastTransition(String targetId, long deltaMs) {
            FsmSnapshot prev = snapshots.get(targetId);
            snapshots.put(targetId, new FsmSnapshot(
                    prev.runId(), prev.status(), prev.context(), System.currentTimeMillis() - deltaMs, prev.timeoutAtMs()
            ));
        }

        record QueuedNode(String nodeId, double priority) {
        }
    }
}
