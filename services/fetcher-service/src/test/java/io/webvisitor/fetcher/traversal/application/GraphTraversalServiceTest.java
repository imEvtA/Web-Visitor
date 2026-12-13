package io.webvisitor.fetcher.traversal.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.contracts.enums.ParseSource;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.contracts.events.ParsedDataEvent;
import io.webvisitor.fetcher.classifier.application.ResponseClassifierService;
import io.webvisitor.fetcher.classifier.domain.EventPublisherPort;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GraphTraversalServiceTest {

    @Test
    void traversesThreeNodesByPriorityMaintainsColorsPreventsCyclesAndHandlesOptionalPlaceholders() {
        InMemoryFsmState fsm = new InMemoryFsmState();
        GraphCache graphCache = new GraphCache();
        List<String> executedOrder = new ArrayList<>();

        HttpClientPort httpClient = request -> {
            executedOrder.add(request.nodeId() + ":" + request.url());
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
                graphCache, fsm, httpClient, classifier, 3600, 100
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
        traversal.onParsedData(new ParsedDataEvent(
                "trace-1", "sniper-1", "events-html", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("event_id", "evt-101")
        ));
        assertEquals(NodeColor.BLACK, fsm.getNodeColor("sniper-1", runId1, "events-html"));
        assertEquals(3, executedOrder.size());
        assertEquals("vip-check:http://mock/api/events/evt-101/vip-reserve-check", executedOrder.get(1));
        assertEquals("seats-api:http://mock/api/events/evt-101/seats?cursor=", executedOrder.get(2));

        // 3. Revisit allowed on seats-api when has_next_page == true
        traversal.onParsedData(new ParsedDataEvent(
                "trace-2", "sniper-1", "seats-api", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("has_next_page", true, "next_cursor", "page-2")
        ));
        assertEquals(4, executedOrder.size());
        assertEquals("seats-api:http://mock/api/events/evt-101/seats?cursor=page-2", executedOrder.get(3));

        // 4. Cycle prevention: duplicate events-html ParsedData will NOT revisit non-allowRevisit nodes
        traversal.onParsedData(new ParsedDataEvent(
                "trace-3", "sniper-1", "events-html", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("event_id", "evt-101")
        ));
        assertEquals(4, executedOrder.size());

        // 5. Leaf completions mark run COMPLETED; timeout expiry does not prematurely restart COMPLETED run
        traversal.onParsedData(new ParsedDataEvent(
                "trace-4", "sniper-1", "vip-check", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        ));
        traversal.onParsedData(new ParsedDataEvent(
                "trace-5", "sniper-1", "seats-api", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("has_next_page", false)
        ));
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
    void doesNotClobberActiveRunWhenIntervalShorterThanTimeoutAndRecoversOnTimeout() {
        InMemoryFsmState fsm = new InMemoryFsmState();
        GraphCache graphCache = new GraphCache();
        List<String> executedOrder = new ArrayList<>();

        HttpClientPort httpClient = request -> {
            executedOrder.add(request.nodeId());
            return new FetchResponse(200, "text/html", "<html>ok</html>".getBytes(StandardCharsets.UTF_8), 5, null);
        };
        ValkeyCachePort cachePort = mock(ValkeyCachePort.class);
        when(cachePort.writeOnce(any(), any(), any())).thenReturn(true);
        ResponseClassifierService classifier = new ResponseClassifierService(
                cachePort, mock(ValkeyDedupPort.class), mock(EventPublisherPort.class),
                new SimpleMeterRegistry(), 120, 86400
        );
        GraphTraversalService traversal = new GraphTraversalService(
                graphCache, fsm, httpClient, classifier, 3600, 10_000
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
    }

    private static final class InMemoryFsmState implements FsmStatePort {
        private final Map<String, FsmSnapshot> snapshots = new HashMap<>();
        private final Map<String, Map<String, NodeColor>> colors = new HashMap<>();
        private final Map<String, PriorityQueue<QueuedNode>> queues = new HashMap<>();

        @Override
        public void initRun(String targetId, String runId, Map<String, Object> context, long timeoutAtMs, Duration ttl) {
            snapshots.put(targetId, new FsmSnapshot(
                    runId, RunStatus.IN_PROGRESS, new HashMap<>(context), System.currentTimeMillis(), timeoutAtMs
            ));
        }

        @Override
        public Optional<FsmSnapshot> getFsmState(String targetId) {
            return Optional.ofNullable(snapshots.get(targetId));
        }

        @Override
        public void updateContext(String targetId, Map<String, Object> context, long timeoutAtMs, Duration ttl) {
            FsmSnapshot prev = snapshots.get(targetId);
            snapshots.put(targetId, new FsmSnapshot(
                    prev.runId(), prev.status(), new HashMap<>(context), System.currentTimeMillis(), timeoutAtMs
            ));
        }

        @Override
        public void markRunCompleted(String targetId, String runId, Duration ttl) {
            FsmSnapshot prev = snapshots.get(targetId);
            if (prev != null && runId.equals(prev.runId())) {
                snapshots.put(targetId, new FsmSnapshot(
                        prev.runId(), RunStatus.COMPLETED, prev.context(), System.currentTimeMillis(), prev.timeoutAtMs()
                ));
            }
        }

        @Override
        public void setNodeColor(String targetId, String runId, String nodeId, NodeColor color, Duration ttl) {
            colors.computeIfAbsent(targetId + ":" + runId, k -> new HashMap<>()).put(nodeId, color);
        }

        @Override
        public NodeColor getNodeColor(String targetId, String runId, String nodeId) {
            return colors.getOrDefault(targetId + ":" + runId, Map.of()).getOrDefault(nodeId, NodeColor.WHITE);
        }

        @Override
        public boolean hasActiveGrayNodes(String targetId, String runId) {
            return colors.getOrDefault(targetId + ":" + runId, Map.of()).containsValue(NodeColor.GRAY);
        }

        @Override
        public void enqueueNode(String targetId, String runId, String nodeId, double priority, Duration ttl) {
            queues.computeIfAbsent(
                    targetId + ":" + runId,
                    k -> new PriorityQueue<>(Comparator.comparingDouble(QueuedNode::priority).reversed())
            ).add(new QueuedNode(nodeId, priority));
        }

        @Override
        public Optional<String> popHighestPriorityNode(String targetId, String runId) {
            PriorityQueue<QueuedNode> q = queues.get(targetId + ":" + runId);
            if (q == null || q.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(q.poll().nodeId());
        }

        @Override
        public boolean isQueueEmpty(String targetId, String runId) {
            PriorityQueue<QueuedNode> q = queues.get(targetId + ":" + runId);
            return q == null || q.isEmpty();
        }

        void expireTimeout(String targetId) {
            FsmSnapshot prev = snapshots.get(targetId);
            snapshots.put(targetId, new FsmSnapshot(
                    prev.runId(), prev.status(), prev.context(), prev.lastTransitionAtMs(), System.currentTimeMillis() - 1
            ));
        }

        void backdateLastTransition(String targetId, long deltaMs) {
            FsmSnapshot prev = snapshots.get(targetId);
            snapshots.put(targetId, new FsmSnapshot(
                    prev.runId(), prev.status(), prev.context(), System.currentTimeMillis() - deltaMs, prev.timeoutAtMs()
            ));
        }

        record QueuedNode(String nodeId, double priority) {
        }
    }
}
