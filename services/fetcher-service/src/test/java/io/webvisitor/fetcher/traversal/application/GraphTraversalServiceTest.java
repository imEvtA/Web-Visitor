package io.webvisitor.fetcher.traversal.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.contracts.enums.ParseSource;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.contracts.events.ParsedDataEvent;
import io.webvisitor.fetcher.classifier.application.ResponseClassifierService;
import io.webvisitor.fetcher.classifier.domain.EventPublisherPort;
import io.webvisitor.fetcher.classifier.domain.ResponseClassification;
import io.webvisitor.fetcher.classifier.domain.ResponseClassifierPort;
import io.webvisitor.fetcher.classifier.domain.ValkeyCachePort;
import io.webvisitor.fetcher.classifier.domain.ValkeyDedupPort;
import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import io.webvisitor.fetcher.http.domain.HttpClientPort;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.fetcher.traversal.domain.TraversalTask;
import io.webvisitor.fetcher.traversal.guard.VisitGuardRegistry;
import io.webvisitor.fetcher.traversal.navigator.GraalJsNavigatorRunner;
import io.webvisitor.fetcher.traversal.support.InMemoryFsmState;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unified deterministic test suite for {@link GraphTraversalService} covering Stage 1 compatibility
 * (via desugared transitions), concurrency/priority, guards, terminals, pruning, and GraalJS navigator
 * using the shared {@link InMemoryFsmState} and synchronous {@code DIRECT_EXECUTOR} (zero {@code Thread.sleep}).
 */
class GraphTraversalServiceTest {

    private static final Executor DIRECT_EXECUTOR = Runnable::run;

    private static FetchResponse okResp(String contentType, String body) {
        return new FetchResponse(200, contentType, body.getBytes(StandardCharsets.UTF_8), 5, null, null, null, null);
    }

    private static ResponseClassifierService mockedClassifier() {
        ValkeyCachePort cachePort = mock(ValkeyCachePort.class);
        when(cachePort.writeOnce(any(), any(), any())).thenReturn(true);
        return new ResponseClassifierService(
                cachePort, mock(ValkeyDedupPort.class), mock(EventPublisherPort.class),
                new SimpleMeterRegistry(), 120, 86400
        );
    }

    @Test
    void traversesThreeNodesByPriorityMaintainsColorsPreventsCyclesAndStopsStickyRevisit() {
        InMemoryFsmState fsm = new InMemoryFsmState();
        List<String> executedOrder = new ArrayList<>();
        Map<String, List<String>> tracesByNode = new LinkedHashMap<>();

        HttpClientPort httpClient = request -> {
            executedOrder.add(request.nodeId() + ":" + request.url());
            tracesByNode.computeIfAbsent(request.nodeId(), k -> new ArrayList<>()).add(request.traceId());
            return okResp("application/json", "{}");
        };

        GraphTraversalService traversal = new GraphTraversalService(
                new GraphCache(), fsm, httpClient, mockedClassifier(), 3600, 100, DIRECT_EXECUTOR
        );

        traversal.onGraphUpdate(new GraphUpdateEvent(
                "sniper-1", 1, TargetStatus.ACTIVE,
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
        ));

        traversal.tickRootTriggers();
        assertEquals(List.of("events-html:http://mock/events"), executedOrder);
        String runId1 = fsm.getFsmState("sniper-1").orElseThrow().runId();
        assertEquals(NodeColor.GRAY, fsm.getNodeColor("sniper-1", runId1, "events-html"));
        assertEquals(FsmStatePort.RunStatus.IN_PROGRESS, fsm.getFsmState("sniper-1").orElseThrow().status());

        // With max_concurrency=1, highest-priority vip-check runs first; seats-api stays queued
        String eventsTrace = tracesByNode.get("events-html").get(0);
        traversal.onParsedData(new ParsedDataEvent(
                eventsTrace, "sniper-1", "events-html", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("event_id", "evt-101")
        ));
        assertEquals(NodeColor.BLACK, fsm.getNodeColor("sniper-1", runId1, "events-html"));
        assertEquals(2, executedOrder.size());
        assertEquals("vip-check:http://mock/api/events/evt-101/vip-reserve-check", executedOrder.get(1));

        // Completing vip-check releases slot so queued seats-api runs next
        traversal.onParsedData(new ParsedDataEvent(
                tracesByNode.get("vip-check").get(0), "sniper-1", "vip-check", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        ));
        assertEquals(3, executedOrder.size());
        assertEquals("seats-api:http://mock/api/events/evt-101/seats?cursor=", executedOrder.get(2));

        // Revisit allowed on seats-api when has_next_page == true
        traversal.onParsedData(new ParsedDataEvent(
                tracesByNode.get("seats-api").get(0), "sniper-1", "seats-api", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("has_next_page", true, "next_cursor", "page-2")
        ));
        assertEquals(4, executedOrder.size());
        assertEquals("seats-api:http://mock/api/events/evt-101/seats?cursor=page-2", executedOrder.get(3));

        // Duplicate traceId ignored
        traversal.onParsedData(new ParsedDataEvent(
                eventsTrace, "sniper-1", "events-html", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("event_id", "evt-101")
        ));
        assertEquals(4, executedOrder.size());

        // Page 2 omitting has_next_page completes run without looping
        traversal.onParsedData(new ParsedDataEvent(
                tracesByNode.get("seats-api").get(1), "sniper-1", "seats-api", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        ));
        assertEquals(FsmStatePort.RunStatus.COMPLETED, fsm.getFsmState("sniper-1").orElseThrow().status());

        fsm.expireTimeout("sniper-1");
        traversal.tickRootTriggers();
        assertEquals(runId1, fsm.getFsmState("sniper-1").orElseThrow().runId());

        fsm.backdateLastTransition("sniper-1", 120_000L);
        traversal.tickRootTriggers();
        assertNotEquals(runId1, fsm.getFsmState("sniper-1").orElseThrow().runId());
        assertEquals(5, executedOrder.size());
    }

    @Test
    void doesNotClobberActiveRunRecoversOnTimeoutAndIgnoresStaleRunParsedData() {
        InMemoryFsmState fsm = new InMemoryFsmState();
        List<String> executedOrder = new ArrayList<>();
        List<String> capturedTraces = new ArrayList<>();

        HttpClientPort httpClient = request -> {
            executedOrder.add(request.nodeId());
            capturedTraces.add(request.traceId());
            return okResp("text/html", "<html>ok</html>");
        };
        GraphTraversalService traversal = new GraphTraversalService(
                new GraphCache(), fsm, httpClient, mockedClassifier(), 3600, 10_000, DIRECT_EXECUTOR
        );

        traversal.onGraphUpdate(new GraphUpdateEvent(
                "fast-sniper", 1, TargetStatus.ACTIVE,
                Map.of("interval_ms", 300, "run_timeout_ms", 10_000),
                Map.of("nodes", List.of(Map.of("id", "root", "url", "http://mock/events", "root", true))),
                Instant.now()
        ));

        traversal.tickRootTriggers();
        String runId1 = fsm.getFsmState("fast-sniper").orElseThrow().runId();
        String run1Trace = capturedTraces.get(0);

        fsm.backdateLastTransition("fast-sniper", 500L);
        traversal.tickRootTriggers();
        assertEquals(runId1, fsm.getFsmState("fast-sniper").orElseThrow().runId());
        assertEquals(1, executedOrder.size());

        fsm.expireTimeout("fast-sniper");
        traversal.tickRootTriggers();
        String runId2 = fsm.getFsmState("fast-sniper").orElseThrow().runId();
        assertNotEquals(runId1, runId2);
        assertEquals(2, executedOrder.size());

        traversal.onParsedData(new ParsedDataEvent(
                run1Trace, "fast-sniper", "root", Instant.now(), 1, ParseSource.VM, 1.0, Map.of("stale", true)
        ));
        assertEquals(NodeColor.GRAY, fsm.getNodeColor("fast-sniper", runId2, "root"));
        assertEquals(FsmStatePort.RunStatus.IN_PROGRESS, fsm.getFsmState("fast-sniper").orElseThrow().status());
    }

    @Test
    void doesNotLeakGrayNodeOnUnknownTransitionTargetOrFetchException() {
        InMemoryFsmState fsm = new InMemoryFsmState();
        List<String> rootTraces = new ArrayList<>();

        HttpClientPort failingHttp = request -> {
            if ("root".equals(request.nodeId())) {
                rootTraces.add(request.traceId());
            }
            if ("flaky".equals(request.nodeId())) {
                throw new RuntimeException("simulated network failure");
            }
            return okResp("text/html", "<html>ok</html>");
        };
        GraphTraversalService traversal = new GraphTraversalService(
                new GraphCache(), fsm, failingHttp, mockedClassifier(), 3600, 10_000, DIRECT_EXECUTOR
        );

        traversal.onGraphUpdate(new GraphUpdateEvent(
                "resilience-target", 1, TargetStatus.ACTIVE,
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

        traversal.onParsedData(new ParsedDataEvent(
                rootTraces.get(0), "resilience-target", "root", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        ));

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

        InMemoryFsmState fsm = new InMemoryFsmState();
        List<String> executed = new ArrayList<>();
        List<String> traces = new ArrayList<>();

        HttpClientPort httpClient = request -> {
            executed.add(request.nodeId());
            traces.add(request.traceId());
            return okResp("text/html", "<html>ok</html>");
        };
        GraphTraversalService traversal = new GraphTraversalService(
                new GraphCache(), fsm, httpClient, mockedClassifier(), 3600, 10_000, DIRECT_EXECUTOR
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
        assertTrue(fsm.tryStartRun("resume-target", "run-existing", now, 60_000, now + 10_000, Duration.ofSeconds(120)).started());
        fsm.enqueueTask("resume-target", new TraversalTask(
                "task-child", "run-existing", "child", null, null, 1, 10.0, 0L, 1, false, false, "child", Map.of(), null
        ), FrontierMode.PRIORITY, 100, Duration.ofSeconds(120));

        traversal.tickRootTriggers();
        assertEquals("run-existing", fsm.getFsmState("resume-target").orElseThrow().runId());
        assertEquals(List.of("child"), executed);
        assertEquals(NodeColor.GRAY, fsm.getNodeColor("resume-target", "run-existing", "child"));

        traversal.onParsedData(new ParsedDataEvent(
                traces.get(0), "resume-target", "root", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        ));
        assertEquals(NodeColor.GRAY, fsm.getNodeColor("resume-target", "run-existing", "child"));
        assertEquals(FsmStatePort.RunStatus.IN_PROGRESS, fsm.getFsmState("resume-target").orElseThrow().status());

        traversal.onParsedData(new ParsedDataEvent(
                traces.get(0), "resume-target", "child", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        ));
        assertEquals(NodeColor.BLACK, fsm.getNodeColor("resume-target", "run-existing", "child"));
        assertEquals(FsmStatePort.RunStatus.COMPLETED, fsm.getFsmState("resume-target").orElseThrow().status());
    }

    @Test
    void doesNotCompleteRunPrematurelyDuringPostParseExpansion() {
        List<String> executed = new ArrayList<>();
        List<String> traces = new ArrayList<>();
        HttpClientPort httpClient = request -> {
            executed.add(request.nodeId());
            traces.add(request.traceId());
            return okResp("application/json", "{}");
        };
        GraphTraversalService[] holder = new GraphTraversalService[1];
        InMemoryFsmState racingFsm = new InMemoryFsmState() {
            private boolean tickedOnce;

            @Override
            public synchronized Map<String, Object> getSharedContext(String targetId, String runId) {
                if (!tickedOnce && holder[0] != null) {
                    tickedOnce = true;
                    holder[0].tickRootTriggers();
                }
                return super.getSharedContext(targetId, runId);
            }
        };
        GraphTraversalService traversal = new GraphTraversalService(
                new GraphCache(), racingFsm, httpClient, mockedClassifier(), 3600, 10_000, DIRECT_EXECUTOR
        );
        holder[0] = traversal;

        traversal.onGraphUpdate(new GraphUpdateEvent(
                "race-target", 1, TargetStatus.ACTIVE,
                Map.of("interval_ms", 60_000, "run_timeout_ms", 10_000),
                Map.of(
                        "nodes", List.of(
                                Map.of("id", "root", "url", "http://mock/root", "root", true),
                                Map.of("id", "child", "url", "http://mock/child")
                        ),
                        "transitions", List.of(Map.of("from", "root", "to", "child", "priority", 10))
                ),
                Instant.now()
        ));

        traversal.tickRootTriggers();
        assertEquals(List.of("root"), executed);

        traversal.onParsedData(new ParsedDataEvent(
                traces.get(0), "race-target", "root", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()
        ));

        assertEquals(List.of("root", "child"), executed);
        assertEquals(FsmStatePort.RunStatus.IN_PROGRESS, racingFsm.getFsmState("race-target").orElseThrow().status());
    }

    @Test
    void fanOutIsolatesFrameContextCanonicalizesPerRequestAndEnforcesTerminalRule() {
        InMemoryFsmState fsm = new InMemoryFsmState();
        List<FetchRequest> fetched = new ArrayList<>();
        List<String> dispatchedTraces = new ArrayList<>();

        HttpClientPort http = req -> {
            fetched.add(req);
            return okResp("application/json", "{}");
        };
        ResponseClassifierPort classifier = (req, resp, dedup, comp, reqHash, allowed) -> {
            dispatchedTraces.add(req.traceId());
            return new ResponseClassifierPort.ClassificationOutcome(ResponseClassification.VALID, true);
        };
        GraalJsNavigatorRunner navRunner = new GraalJsNavigatorRunner();
        GraphTraversalService service = new GraphTraversalService(
                new GraphCache(), fsm, http, classifier, new VisitGuardRegistry(), navRunner,
                new SimpleMeterRegistry(), 3600, 15_000, DIRECT_EXECUTOR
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
        assertEquals(1, dispatchedTraces.size());
        String rootTrace = dispatchedTraces.get(0);

        service.onParsedData(new ParsedDataEvent(
                rootTrace, "t-fo", "catalog", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("items", List.of(Map.of("id", "1"), Map.of("id", "2"), Map.of("id", "1")))
        ));

        long detailFetches = fetched.stream().filter(r -> r.nodeId().equals("detail")).count();
        assertEquals(2, detailFetches, "Duplicate item id=1 must be deduplicated under PER_REQUEST");
        assertTrue(fetched.stream().anyMatch(r -> r.url().equals("https://shop.example/items/1")));
        assertTrue(fetched.stream().anyMatch(r -> r.url().equals("https://shop.example/items/2")));

        String itemTrace = dispatchedTraces.stream().filter(t -> !t.equals(rootTrace)).findFirst().orElseThrow();
        service.onParsedData(new ParsedDataEvent(
                itemTrace, "t-fo", "detail", Instant.now(), 1, ParseSource.VM, 1.0,
                Map.of("items", List.of(Map.of("id", "99")))
        ));
        assertFalse(fetched.stream().anyMatch(r -> r.url().contains("/99")));
        navRunner.shutdown();
    }

    @Test
    void preFetchGuardSkipReleasesSlotWithoutBlackAndEagerSlotReleaseCompletesRun() {
        InMemoryFsmState fsm = new InMemoryFsmState();
        AtomicInteger classifierCalls = new AtomicInteger();
        HttpClientPort http = req -> okResp("application/json", "{}");
        ResponseClassifierPort classifier = (req, resp, dedup, comp, reqHash, allowed) -> {
            classifierCalls.incrementAndGet();
            return new ResponseClassifierPort.ClassificationOutcome(ResponseClassification.VALID, true);
        };
        GraphTraversalService service = new GraphTraversalService(
                new GraphCache(), fsm, http, classifier, 3600, 15_000, DIRECT_EXECUTOR
        );

        Map<String, Object> def = TraversalGraph.priority()
                .maxConcurrency(2)
                .visitedPolicy(VisitedPolicy.PER_NODE)
                .guards(g -> g.originScope(o -> o.sameOriginAsRoot(true).blockPrivateNetworks(false)).excludeStaticAssets())
                .terminalNode("leaf", "https://shop.example/static/banner.png", n -> n.eagerSlotRelease(true))
                .root("root", "https://shop.example/static/banner.png")
                .buildDefinition();

        service.onGraphUpdate(new GraphUpdateEvent("t-skip", 1, TargetStatus.ACTIVE, Map.of(), def, Instant.now()));
        service.tickRootTriggers();
        assertEquals(0, classifierCalls.get());
        String runId = fsm.getFsmState("t-skip").orElseThrow().runId();
        assertEquals(NodeColor.WHITE, fsm.getNodeColor("t-skip", runId, "root"));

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
    }

    @Test
    void navigatorAppendAndAbortRunWorkWithDefaultTimeoutAndDeterministicExecutor() {
        InMemoryFsmState fsm = new InMemoryFsmState();
        List<String> traces = new ArrayList<>();
        HttpClientPort http = req -> okResp("application/json", "{}");
        ResponseClassifierPort classifier = (req, resp, dedup, comp, reqHash, allowed) -> {
            traces.add(req.traceId());
            return new ResponseClassifierPort.ClassificationOutcome(ResponseClassification.VALID, true);
        };
        GraalJsNavigatorRunner navRunner = new GraalJsNavigatorRunner();
        GraphTraversalService service = new GraphTraversalService(
                new GraphCache(), fsm, http, classifier, new VisitGuardRegistry(), navRunner,
                new SimpleMeterRegistry(), 3600, 15_000, DIRECT_EXECUTOR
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
        assertEquals(1, traces.size());
        String runId = fsm.getFsmState("t-nav").orElseThrow().runId();

        service.onParsedData(new ParsedDataEvent(traces.get(0), "t-nav", "r", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()));
        assertEquals(2, traces.size());
        assertEquals(true, fsm.getSharedContext("t-nav", runId).get("seen"));

        Map<String, Object> abortDef = TraversalGraph.priority()
                .maxConcurrency(2)
                .root("r", "https://shop.example/r")
                .navigator("function navigate(ctx, tools) { tools.abortRun('STOP_NOW'); }", NavigatorMode.REPLACE)
                .buildDefinition();
        service.onGraphUpdate(new GraphUpdateEvent("t-abort", 1, TargetStatus.ACTIVE, Map.of(), abortDef, Instant.now()));
        service.tickRootTriggers();
        assertEquals(3, traces.size());

        service.onParsedData(new ParsedDataEvent(traces.get(2), "t-abort", "r", Instant.now(), 1, ParseSource.VM, 1.0, Map.of()));
        assertEquals(FsmStatePort.RunStatus.ABORTED, fsm.getFsmState("t-abort").orElseThrow().status());
        navRunner.shutdown();
    }
}
