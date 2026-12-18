package io.webvisitor.fetcher.traversal.application;

import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.fetcher.traversal.domain.GraphConfig;
import io.webvisitor.traversal.command.TraversalCommand;
import io.webvisitor.traversal.condition.Conditions;
import io.webvisitor.traversal.model.SortOrder;
import io.webvisitor.traversal.model.VisitedPolicy;
import io.webvisitor.traversal.sdk.TraversalGraph;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CombinatorEngineTest {

    private final CombinatorEngine engine = new CombinatorEngine();

    @Test
    void fanOutAppliesFilterDedupeSortLimitAndUnifiedFieldMap() {
        Map<String, Object> def = TraversalGraph.bfs()
                .visitedPolicy(VisitedPolicy.PER_REQUEST)
                .root("catalog", "https://shop.example/catalog?page={page}", r -> r.defaultVars(Map.of("page", 1)))
                .terminalNode("detail", "https://shop.example/items/{productId}")
                .fanOut("catalog", "detail", f -> f
                        .itemsKey("products")
                        .mapItemField("id", "productId")
                        .filter(Conditions.lte("item.price", 5000))
                        .dedupeBy("id")
                        .sortBy("price", SortOrder.DESC)
                        .limit(2))
                .buildDefinition();

        GraphConfig cfg = GraphConfig.fromEvent(
                new GraphUpdateEvent("t1", 1, TargetStatus.ACTIVE, Map.of(), def, Instant.now()), 15_000
        );
        List<Map<String, Object>> products = List.of(
                Map.of("id", "p1", "price", 1000),
                Map.of("id", "p2", "price", 4000),
                Map.of("id", "p2", "price", 4000),
                Map.of("id", "p3", "price", 9000),
                Map.of("id", "p4", "price", 3000)
        );
        List<TraversalCommand> cmds = engine.evaluateCombinators(
                cfg, "catalog", Map.of("page", 1), Map.of(), Map.of("products", products), Map.of()
        );
        assertEquals(2, cmds.size());
        TraversalCommand.EnqueueCommand first = (TraversalCommand.EnqueueCommand) cmds.get(0);
        TraversalCommand.EnqueueCommand second = (TraversalCommand.EnqueueCommand) cmds.get(1);
        assertEquals("p2", first.framePatch().get("productId"));
        assertEquals("p4", second.framePatch().get("productId"));
    }

    @Test
    void paginateStopsAtMaxPagesAndReducerOrdersPrecedence() {
        Map<String, Object> def = TraversalGraph.priority()
                .root("cat", "https://shop.example/cat?page={page}", r -> r.defaultVars(Map.of("page", 1)))
                .paginate("cat", p -> p.pageNumberMode("page", 1).hasMoreKey("hasMore").maxPages(2).allowRevisit(true))
                .buildDefinition();
        GraphConfig cfg = GraphConfig.fromEvent(
                new GraphUpdateEvent("t1", 1, TargetStatus.ACTIVE, Map.of(), def, Instant.now()), 15_000
        );

        List<TraversalCommand> page1 = engine.evaluateCombinators(
                cfg, "cat", Map.of("page", 1), Map.of(), Map.of("hasMore", true), Map.of()
        );
        assertEquals(1, page1.size());
        TraversalCommand.PaginateCommand pag = (TraversalCommand.PaginateCommand) page1.get(0);
        assertEquals(2, pag.framePatch().get("page"));
        assertEquals(2, pag.framePatch().get("_page_hop:cat"));

        List<TraversalCommand> page2 = engine.evaluateCombinators(
                cfg, "cat", Map.of("page", 2, "_page_hop:cat", 2), Map.of(), Map.of("hasMore", true), Map.of()
        );
        assertTrue(page2.isEmpty(), "maxPages=2 must stop after page 2");

        CombinatorEngine.ReducedCommands reduced = engine.reduce(List.of(
                new TraversalCommand.EnqueueCommand("cat", Map.of(), 1.0, true),
                new TraversalCommand.SetSharedCommand("found", true),
                new TraversalCommand.CompleteRunCommand("done")
        ));
        assertNotNull(reduced.completeRun());
        assertEquals(1, reduced.sharedUpdates().size());
        assertTrue(reduced.expansions().isEmpty());

        CombinatorEngine.ReducedCommands aborted = engine.reduce(List.of(
                new TraversalCommand.SetSharedCommand("k", "v"),
                new TraversalCommand.AbortRunCommand("SSRF")
        ));
        assertNotNull(aborted.abortRun());
        assertTrue(aborted.sharedUpdates().isEmpty());
    }
}
