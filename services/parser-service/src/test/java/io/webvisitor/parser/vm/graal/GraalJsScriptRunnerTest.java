package io.webvisitor.parser.vm.graal;

import io.webvisitor.parser.vm.domain.ScriptExecutionRequest;
import io.webvisitor.parser.vm.domain.ScriptExecutionResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraalJsScriptRunnerTest {

    private final GraalJsScriptRunner runner = new GraalJsScriptRunner(20_000, 500);

    @AfterEach
    void tearDown() {
        runner.shutdown();
    }

    @Test
    void terminatesInfiniteLoopByStatementLimitOrTimeout() {
        String malicious = """
                function parse(ctx) {
                  while (true) {}
                  return { payload: {}, transition: {} };
                }
                """;
        ScriptExecutionResult result = runner.execute(new ScriptExecutionRequest(
                "t1", "evil", 1, malicious, "{}", "application/json", "http://mock", 200
        ));

        assertFalse(result.success());
        assertTrue("statement_limit".equals(result.errorReason()) || "timeout".equals(result.errorReason()),
                "Unexpected errorReason: " + result.errorReason());
    }

    @Test
    void terminatesInfiniteLoopByWallClockTimeoutWatchdog() {
        GraalJsScriptRunner timeoutRunner = new GraalJsScriptRunner(100_000_000L, 40L);
        try {
            String malicious = "function parse(ctx) { while (true) {} return { payload: {} }; }";
            ScriptExecutionResult result = timeoutRunner.execute(new ScriptExecutionRequest(
                    "t1", "slow-evil", 1, malicious, "{}", "application/json", "http://mock", 200
            ));
            assertFalse(result.success());
            assertEquals("timeout", result.errorReason());
        } finally {
            timeoutRunner.shutdown();
        }
    }

    @Test
    void blocksSandboxEscapeAttempts() {
        List<String> escapeScripts = List.of(
                "function parse(ctx) { Java.type('java.lang.System').exit(1); return { payload: {} }; }",
                "function parse(ctx) { var rt = Packages.java.lang.Runtime.getRuntime(); return { payload: {} }; }",
                "function parse(ctx) { var pb = new java.lang.ProcessBuilder('id'); return { payload: {} }; }"
        );

        for (String script : escapeScripts) {
            ScriptExecutionResult result = runner.execute(new ScriptExecutionRequest(
                    "t1", "escape", 1, script, "{}", "application/json", "http://mock", 200
            ));
            assertFalse(result.success());
            assertEquals("js_exception", result.errorReason());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void parsesHtmlWithJsoupHelperJsonAndRegExp() {
        String htmlScript = """
                function parse(ctx) {
                  var items = [];
                  var cards = ctx.html.select('li.event-card');
                  for (var i = 0; i < cards.length; i++) {
                    var card = cards[i];
                    items.push({
                      id: card.attr('data-event-id'),
                      title: card.selectFirst('.event-title').text()
                    });
                  }
                  return {
                    payload: items,
                    transition: { event_id: items[0].id }
                  };
                }
                """;
        String html = """
                <ul class="events-list">
                  <li class="event-card" data-event-id="evt-101"><span class="event-title">Neon Symphony</span></li>
                  <li class="event-card" data-event-id="evt-102"><span class="event-title">Jazz Night</span></li>
                </ul>
                """;

        ScriptExecutionResult htmlResult = runner.execute(new ScriptExecutionRequest(
                "t1", "events", 1, htmlScript, html, "text/html;charset=UTF-8", "http://mock/events", 200
        ));
        assertTrue(htmlResult.success(), htmlResult.errorMessage());
        List<Map<String, Object>> items = (List<Map<String, Object>>) htmlResult.payload();
        assertEquals(2, items.size());
        assertEquals("evt-101", items.get(0).get("id"));
        assertEquals("Neon Symphony", items.get(0).get("title"));
        assertEquals("evt-101", htmlResult.transition().get("event_id"));

        String regexJsonScript = """
                function parse(ctx) {
                  var data = JSON.parse(ctx.raw);
                  var match = /price:(\\d+)/.exec(data.note);
                  return {
                    payload: { price: match ? parseInt(match[1], 10) : 0 },
                    transition: { has_next_page: data.has_next_page }
                  };
                }
                """;
        ScriptExecutionResult jsonResult = runner.execute(new ScriptExecutionRequest(
                "t1", "seats", 1, regexJsonScript,
                "{\"note\":\"vip price:15000\",\"has_next_page\":true}",
                "application/json", "http://mock/seats", 200
        ));
        assertTrue(jsonResult.success(), jsonResult.errorMessage());
        Map<String, Object> payload = (Map<String, Object>) jsonResult.payload();
        assertEquals(15000, payload.get("price"));
        assertEquals(true, jsonResult.transition().get("has_next_page"));
    }

    @Test
    void handlesRepeatedRunsWithoutLeaks() {
        String script = "function parse(ctx) { return { payload: { ok: true, len: ctx.raw.length }, transition: {} }; }";
        for (int i = 0; i < 50; i++) {
            ScriptExecutionResult result = runner.execute(new ScriptExecutionRequest(
                    "t-stress", "node", 1, script, "sample-" + i, "text/plain", "http://mock", 200
            ));
            assertTrue(result.success());
        }
    }

    @Test
    void boundsSourceCacheUnderStrategyChurn() {
        for (int v = 1; v <= 550; v++) {
            String script = "function parse(ctx) { return { payload: { v: " + v + " }, transition: {} }; }";
            ScriptExecutionResult result = runner.execute(new ScriptExecutionRequest(
                    "t-churn", "node", v, script, "{}", "application/json", "http://mock", 200
            ));
            assertTrue(result.success());
        }
        assertTrue(runner.cachedSourceCount() <= 500, "Source cache exceeded bound: " + runner.cachedSourceCount());
    }
}
