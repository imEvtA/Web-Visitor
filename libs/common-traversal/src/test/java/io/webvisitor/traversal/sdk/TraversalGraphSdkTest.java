package io.webvisitor.traversal.sdk;

import io.webvisitor.traversal.command.TraversalCommand;
import io.webvisitor.traversal.condition.Conditions;
import io.webvisitor.traversal.guard.VertexCandidate;
import io.webvisitor.traversal.guard.VisitDecision;
import io.webvisitor.traversal.guard.VisitGuard;
import io.webvisitor.traversal.guard.VisitGuardSpec;
import io.webvisitor.traversal.guard.VisitGuards;
import io.webvisitor.traversal.model.NavigatorMode;
import io.webvisitor.traversal.model.NavigatorSpec;
import io.webvisitor.traversal.model.SortOrder;
import io.webvisitor.traversal.model.TraversalBounds;
import io.webvisitor.traversal.model.VisitedPolicy;
import io.webvisitor.traversal.terminal.TerminalRuleSpec;
import io.webvisitor.traversal.terminal.TerminalRules;
import io.webvisitor.traversal.validation.GraphDefinitionValidator;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TraversalGraphSdkTest {

    @Test
    void buildsCatalogFanOutAndPaginateGraphMatchingSpecExample() {
        Map<String, Object> graphDef = TraversalGraph.bfs()
                .maxConcurrency(8)
                .visitedPolicy(VisitedPolicy.PER_REQUEST)
                .canonicalizeUrl(true)
                .ignoredQueryParams("utm_source", "_ts")
                .taskTimeoutMs(4_000L)
                .bounds(b -> b.maxDepth(4).maxTasksPerRun(200).maxFanOutPerTask(50))
                .guards(g -> g
                        .sameOriginAsRoot()
                        .excludeStaticAssets()
                        .allowedPathPrefixes("/catalog", "/items", "/api/catalog")
                        .deniedPathPrefixes("/catalog/archive")
                        .pageCharacteristics(p -> p
                                .allowedContentTypes("text/html", "application/json")
                                .allowedHttpStatuses(200)
                                .maxContentBytes(5_000_000L))
                        .customJs("function shouldVisit(c) { return !c.resolvedUri.query.includes('print=1'); }")
                )
                .terminalRule(TerminalRules.anyOf(
                        TerminalRules.urlPathRegex(".*/items/\\d+$"),
                        TerminalRules.when(Conditions.eq("transition.pageType", "product_detail"))
                ))
                .root("catalog", "https://shop.example/catalog?page={page}", r -> r
                        .defaultVars(Map.of("page", 1))
                        .pruneWhen(Conditions.eq("transition.allItemsOutdated", true)))
                .terminalNode("product_card", "https://shop.example/items/{productId}", n -> n
                        .maxConcurrency(4)
                        .eagerSlotRelease(true))
                .paginate("catalog", p -> p
                        .pageNumberMode("page", 1)
                        .hasMoreKey("hasMore")
                        .stopWhen(Conditions.lte("transition.itemsCount", 0))
                        .maxPages(10))
                .fanOut("catalog", "product_card", f -> f
                        .itemsKey("products")
                        .itemVar("product")
                        .mapItemField("id", "productId")
                        .filter(Conditions.lte("item.price", 10_000))
                        .sortBy("item.priorityScore", SortOrder.DESC)
                        .limit(20))
                .buildDefinition();

        assertEquals("BFS", graphDef.get("frontier_mode"));
        assertEquals("PER_REQUEST", graphDef.get("visited_policy"));
        assertEquals(8, graphDef.get("max_concurrency"));
        assertTrue(graphDef.containsKey("guards"));
        assertTrue(graphDef.containsKey("terminal_rules"));
        assertEquals(2, ((List<?>) graphDef.get("nodes")).size());
        assertEquals(2, ((List<?>) graphDef.get("combinators")).size());

        assertDoesNotThrow(() -> new GraphDefinitionValidator().validate(graphDef, Map.of("run_timeout_ms", 10_000)));
    }

    @Test
    void buildsSequenceSwitchAndNavigatorGraph() {
        Map<String, Object> graphDef = TraversalGraph.dfs()
                .maxConcurrency(2)
                .visitedPolicy(VisitedPolicy.PER_NODE)
                .root("entry", "https://example.org/entry")
                .node("details", "https://example.org/details/{id}")
                .terminalNode("leaf", "https://example.org/leaf/{id}")
                .sequence(s -> s
                        .step("entry")
                        .step("details", Conditions.exists("transition.id"))
                        .step("leaf"))
                .switchBranch("entry", sw -> sw
                        .completeRunWhen(Conditions.eq("transition.found", true))
                        .pruneWhen(Conditions.eq("transition.stale", true))
                        .otherwiseRoute("details"))
                .navigator("function navigate(ctx, tools) { return []; }", NavigatorMode.APPEND)
                .buildDefinition();

        assertEquals("DFS", graphDef.get("frontier_mode"));
        assertTrue(graphDef.containsKey("navigator"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void roundTripsThroughJackson3AndMatchesUnifiedMappingOrientation() {
        JsonMapper mapper = JsonMapper.builder().build();
        Map<String, Object> graphDef = TraversalGraph.priority()
                .visitedPolicy(VisitedPolicy.PER_REQUEST)
                .bounds(b -> b.maxDepth(5))
                .bounds(b -> b.maxTasksPerRun(120))
                .guards(g -> g
                        .originScope(o -> o
                                .allowedHosts(Set.of("shop.example", "[::1]", "127.0.0.1"), true)
                                .allowedSchemes("https", "https"))
                        .deniedQueryParams("utm_source", "utm_source", "fbclid")
                        .pathRegex("^/items/.*", "/admin/.*"))
                .terminalRule(TerminalRules.urlPathRegex(".*/leaf$"))
                .root("entry", "https://shop.example/entry", r -> r.header("X-Test", "1"))
                .node("mid", "https://shop.example/mid/{id}")
                .terminalNode("leaf", "https://shop.example/leaf/{itemId}")
                .next("entry", "mid", n -> n.mapContext("transition.nextId", "id"))
                .fanOut("mid", "leaf", f -> f
                        .itemsKey("items")
                        .mapItemField("id", "itemId"))
                .paginate("mid", p -> p
                        .cursorMode("nextCursor", "cursor")
                        .pageNumberMode("page", 1)
                        .hasMoreKey("hasMore")
                        .maxPages(4))
                .switchBranch("entry", sw -> sw
                        .routeWhen(Conditions.eq("transition.ok", true), "mid")
                        .otherwiseCompleteRun())
                .buildDefinition();

        // Unset max_concurrency must be omitted so target policy can supply default
        assertFalse(graphDef.containsKey("max_concurrency"));

        // Chained .bounds() calls overlay rather than resetting prior fields
        Map<String, Object> boundsMap = (Map<String, Object>) graphDef.get("bounds");
        assertEquals(5, boundsMap.get("max_depth"));
        assertEquals(120, boundsMap.get("max_tasks_per_run"));

        // Both context_map and item_field_map use {targetVar -> sourcePath/sourceField}
        List<Map<String, Object>> combinators = (List<Map<String, Object>>) graphDef.get("combinators");
        assertEquals(Map.of("id", "transition.nextId"), combinators.get(0).get("context_map"));
        assertEquals(Map.of("itemId", "id"), combinators.get(1).get("item_field_map"));

        // Jackson 3 JSON round-trip passes validator
        String json = mapper.writeValueAsString(graphDef);
        Map<String, Object> decoded = mapper.readValue(json, new TypeReference<>() {
        });
        assertDoesNotThrow(() -> new GraphDefinitionValidator().validate(decoded));

        // fromMap() round-trips for specs
        TraversalBounds bounds = TraversalBounds.fromMap(boundsMap);
        assertEquals(bounds, TraversalBounds.fromMap(bounds.toMap()));

        NavigatorSpec nav = NavigatorSpec.append("function navigate(ctx, tools) { return []; }");
        assertEquals(nav, NavigatorSpec.fromMap(nav.toMap()));

        VisitGuardSpec.EndpointAddress ep = new VisitGuardSpec.EndpointAddress(
                List.of("/a"), List.of(), "^/a/\\d+$", "/a/secret", Set.of(".png"), Set.of("utm"), 5, 1024
        );
        assertNotNull(ep.allowPathPattern());
        assertNotNull(ep.denyPathPattern());
        assertEquals(ep, VisitGuardSpec.fromMap(ep.toMap()));
        assertEquals(ep.hashCode(), VisitGuardSpec.fromMap(ep.toMap()).hashCode());

        TerminalRuleSpec tr = TerminalRules.allOf(
                TerminalRules.urlPathRegex("^/done$"),
                TerminalRules.when(Conditions.eq("meta.httpStatus", 200))
        );
        assertEquals(tr, TerminalRuleSpec.fromMap(tr.toMap()));

        // Single-node rootTerminal & SwitchBuilder otherwisePrune / routeWhen(null, ...)
        Map<String, Object> singleNode = TraversalGraph.bfs()
                .rootTerminal("only", "https://example.org/only")
                .buildDefinition();
        assertEquals(1, ((List<?>) singleNode.get("nodes")).size());
        assertThrows(IllegalArgumentException.class, () -> TraversalGraph.bfs()
                .root("r", "https://example.org")
                .node("n", "https://example.org/n")
                .switchBranch("r", sw -> sw.routeWhen(null, "n")));
        assertDoesNotThrow(() -> TraversalGraph.bfs()
                .root("r", "https://example.org")
                .switchBranch("r", sw -> sw.otherwisePrune())
                .buildDefinition());
    }

    @Test
    void exercisesAllTraversalCommandsGuardsAndVertexCandidate() {
        List<Object> fanOutItems = new ArrayList<>();
        fanOutItems.add("a");
        fanOutItems.add(null);
        TraversalCommand.FanOutCommand fanOut = new TraversalCommand.FanOutCommand("leaf", fanOutItems, "it", 2, 1.0, true);
        fanOutItems.clear();
        assertEquals(2, fanOut.items().size());
        assertThrows(IllegalArgumentException.class, () -> new TraversalCommand.FanOutCommand("leaf", List.of("a"), "it", 0, null, false));
        assertThrows(IllegalArgumentException.class, () -> new TraversalCommand.PruneFrontierCommand(false, null, null, "oops"));
        assertThrows(IllegalArgumentException.class, () -> new TraversalCommand.AbortRunCommand("  "));

        List<TraversalCommand> all9 = List.of(
                new TraversalCommand.EnqueueCommand("n1", Map.of("k", "v"), 1.0, false),
                fanOut,
                new TraversalCommand.PaginateCommand("n1", Map.of("page", 2), 5, null, true),
                new TraversalCommand.SetSharedCommand("best", 100),
                new TraversalCommand.MarkTerminalCommand("leaf"),
                new TraversalCommand.PruneSubtreeCommand("stale"),
                new TraversalCommand.PruneFrontierCommand(true, null, null, "winner"),
                new TraversalCommand.CompleteRunCommand("done"),
                new TraversalCommand.AbortRunCommand("fatal")
        );
        assertEquals(9, all9.size());

        Map<String, Object> frameCtx = new HashMap<>();
        frameCtx.put("nullable", null);
        VertexCandidate candidate = new VertexCandidate(
                "t1", "r1", "n1", null, 0, "GET", URI.create("https://example.org/a"),
                Map.of("Accept", "application/json"), frameCtx, Map.of(), Map.of(),
                new VertexCandidate.ResponseMeta(200, "application/json", 42L, null)
        );
        frameCtx.put("mutated", true);
        assertFalse(candidate.frameContext().containsKey("mutated"));
        assertTrue(candidate.frameContext().containsKey("nullable"));
        assertNull(candidate.frameContext().get("nullable"));
        assertThrows(IllegalArgumentException.class, () -> new VertexCandidate(
                "t1", "r1", "n1", null, -1, "GET", URI.create("https://example.org/a"),
                Map.of(), Map.of(), Map.of(), Map.of(), null
        ));

        VisitDecision visit = VisitDecision.visit();
        assertNull(visit.reasonCode());
        assertThrows(IllegalArgumentException.class, () -> new VisitDecision(VisitDecision.Action.VISIT, VisitDecision.ReasonCode.NAMED_GUARD, "bad"));
        assertEquals(VisitDecision.ReasonCode.CONDITION_FALSE, VisitDecision.skip("cond").reasonCode());
        assertEquals(VisitDecision.ReasonCode.GUARD_ERROR, VisitDecision.abortRun("err").reasonCode());

        VisitGuard pred = VisitGuard.ofPredicate("allow-n1", c -> "n2".equals(c.nodeId()));
        VisitDecision skipPred = pred.evaluate(candidate);
        assertEquals(VisitDecision.ReasonCode.NAMED_GUARD, skipPred.reasonCode());

        VisitGuard neg = VisitGuard.not("is-n1", VisitGuard.ofPredicate("is-n1", c -> "n1".equals(c.nodeId())));
        assertEquals(VisitDecision.ReasonCode.CONDITION_FALSE, neg.evaluate(candidate).reasonCode());

        VisitGuard abortGuard = _ -> VisitDecision.abortRun(VisitDecision.ReasonCode.PRIVATE_NETWORK, "ssrf");
        VisitGuard[] guardArr = new VisitGuard[]{pred, abortGuard};
        VisitGuard any = VisitGuard.anyOf(guardArr);
        guardArr[1] = _ -> VisitDecision.visit();
        assertEquals(VisitDecision.Action.ABORT_RUN, any.evaluate(candidate).action());
        assertEquals(VisitDecision.ReasonCode.PRIVATE_NETWORK, any.evaluate(candidate).reasonCode());
        assertEquals(VisitDecision.Action.SKIP, VisitGuard.allOf(pred).evaluate(candidate).action());

        assertThrows(IllegalArgumentException.class, VisitGuard::allOf);
        assertThrows(IllegalArgumentException.class, () -> VisitGuard.allOf((VisitGuard) null));
        assertThrows(IllegalArgumentException.class, VisitGuard::anyOf);
        assertThrows(IllegalArgumentException.class, () -> VisitGuard.anyOf((VisitGuard) null));
        assertThrows(IllegalArgumentException.class, () -> VisitGuards.deniedQueryParams("a", null));
        assertThrows(IllegalArgumentException.class, () -> VisitGuards.originScope(o -> o.allowedSchemes("http", null)));
    }
}
