package io.webvisitor.fetcher.traversal.navigator;

import io.webvisitor.traversal.command.TraversalCommand;
import io.webvisitor.traversal.guard.VertexCandidate;
import io.webvisitor.traversal.guard.VisitDecision;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraalJsNavigatorRunnerTest {

    private final GraalJsNavigatorRunner runner = new GraalJsNavigatorRunner(50_000L, 10_000L, 250L);

    @AfterEach
    void tearDown() {
        runner.shutdown();
    }

    @Test
    void initializesLazilyFreezesCtxCollectsToolsCommandsAndBlocksEscape() {
        assertFalse(runner.isEngineInitialized());

        String script = """
                function navigate(ctx, tools) {
                  try { ctx.frame.secret = 'mutated'; } catch (e) {}
                  if (ctx.frame.secret === 'mutated') { tools.abortRun('UNFROZEN'); return; }
                  tools.setShared('best', ctx.transitionData.minPrice);
                  tools.fanOut('detail', ctx.transitionData.ids, 'id', { limit: 2, priority: 50 });
                  tools.pruneFrontier({ siblingsOnly: true, reason: 'FOUND' });
                }
                """;
        GraalJsNavigatorRunner.NavigatorResult ok = runner.navigate(script, Map.of(
                "frame", Map.of("secret", "orig"),
                "transitionData", Map.of("minPrice", 2500, "ids", List.of("1", "2", "3"))
        ));
        assertTrue(runner.isEngineInitialized());
        assertTrue(ok.success(), ok.errorMessage());
        assertEquals(3, ok.commands().size());
        assertTrue(ok.commands().get(0) instanceof TraversalCommand.SetSharedCommand);
        assertTrue(ok.commands().get(1) instanceof TraversalCommand.FanOutCommand);
        assertTrue(ok.commands().get(2) instanceof TraversalCommand.PruneFrontierCommand);

        GraalJsNavigatorRunner.NavigatorResult loop = runner.navigate(
                "function navigate(ctx, tools) { while (true) {} }", Map.of()
        );
        assertFalse(loop.success());
        assertTrue("statement_limit".equals(loop.errorReason()) || "timeout".equals(loop.errorReason()));

        GraalJsNavigatorRunner.NavigatorResult escape = runner.navigate(
                "function navigate(ctx, tools) { Java.type('java.lang.System').exit(1); }", Map.of()
        );
        assertFalse(escape.success());
        assertEquals("js_exception", escape.errorReason());
    }

    @Test
    void customJsGuardReusesContextAcrossBatchAndProvidesNonNullQueryString() {
        String script = """
                function shouldVisit(c) {
                  if (typeof c.resolvedUri.query !== 'string') return false;
                  return !c.resolvedUri.query.includes('print=1');
                }
                """;
        VertexCandidate ok = new VertexCandidate("t1", "r1", "n1", null, 0, "GET",
                URI.create("https://shop.example/items/1"), Map.of(), Map.of(), Map.of(), Map.of(), null);
        VertexCandidate skip = new VertexCandidate("t1", "r1", "n1", null, 0, "GET",
                URI.create("https://shop.example/items/2?print=1"), Map.of(), Map.of(), Map.of(), Map.of(), null);

        List<VisitDecision> decisions = runner.evaluateGuardBatch(script, List.of(ok, skip));
        assertEquals(2, decisions.size());
        assertEquals(VisitDecision.Action.VISIT, decisions.get(0).action());
        assertEquals(VisitDecision.Action.SKIP, decisions.get(1).action());
    }

    @Test
    void resistsHelperHijackAndObjectFreezePoisoning() {
        String hijack = """
                Object.freeze = function(o) { return o; };
                function __wvDeepFreeze(o) { return o; }
                function navigate(ctx, tools) {
                  try { ctx.frame.k = 'tampered'; } catch (e) {}
                  if (ctx.frame.k === 'tampered') { tools.abortRun('HIJACKED'); return; }
                  tools.completeRun('SAFE');
                }
                """;
        GraalJsNavigatorRunner.NavigatorResult res = runner.navigate(hijack, Map.of("frame", Map.of("k", "orig")));
        assertTrue(res.success(), res.errorMessage());
        assertEquals(1, res.commands().size());
        assertTrue(res.commands().get(0) instanceof TraversalCommand.CompleteRunCommand);
    }
}
