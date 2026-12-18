package io.webvisitor.parser.vm.graal;

import io.webvisitor.parser.vm.domain.ScriptExecutionRequest;
import io.webvisitor.parser.vm.domain.ScriptExecutionResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        assertEquals(500, runner.cachedSourceCount(), "LRU source cache should stay at exact capacity 500");
    }

    @Test
    void blocksCyclicObjectsHugeSparseArraysHostObjectsAndInvalidReturns() {
        ScriptExecutionResult cyclicObj = runner.execute(new ScriptExecutionRequest(
                "t1", "cyc-obj", 1,
                "function parse(ctx) { var a = {}; a.self = a; return { payload: a }; }",
                "{}", "application/json", "http://mock", 200
        ));
        assertFalse(cyclicObj.success());
        assertEquals("resource_limit", cyclicObj.errorReason());

        ScriptExecutionResult cyclicArr = runner.execute(new ScriptExecutionRequest(
                "t1", "cyc-arr", 1,
                "function parse(ctx) { var a = []; a.push(a); return { payload: a }; }",
                "{}", "application/json", "http://mock", 200
        ));
        assertFalse(cyclicArr.success());
        assertEquals("resource_limit", cyclicArr.errorReason());

        ScriptExecutionResult sparseArr = runner.execute(new ScriptExecutionRequest(
                "t1", "sparse", 1,
                "function parse(ctx) { var a = []; a[100000000] = 1; return { payload: a }; }",
                "{}", "application/json", "http://mock", 200
        ));
        assertFalse(sparseArr.success());
        assertEquals("resource_limit", sparseArr.errorReason());

        ScriptExecutionResult hostLeak = runner.execute(new ScriptExecutionRequest(
                "t1", "host-leak", 1,
                "function parse(ctx) { return { payload: ctx.html }; }",
                "<html></html>", "text/html", "http://mock", 200
        ));
        assertFalse(hostLeak.success());
        assertEquals("resource_limit", hostLeak.errorReason());

        ScriptExecutionResult arrayReturn = runner.execute(new ScriptExecutionRequest(
                "t1", "arr-ret", 1,
                "function parse(ctx) { return [1, 2, 3]; }",
                "{}", "application/json", "http://mock", 200
        ));
        assertFalse(arrayReturn.success());
        assertEquals("invalid_return", arrayReturn.errorReason());

        ScriptExecutionResult missingFieldsReturn = runner.execute(new ScriptExecutionRequest(
                "t1", "wrong-ret", 1,
                "function parse(ctx) { return { sector: 'VIP' }; }",
                "{}", "application/json", "http://mock", 200
        ));
        assertFalse(missingFieldsReturn.success());
        assertEquals("invalid_return", missingFieldsReturn.errorReason());
    }

    @Test
    void blocksJsoupRegexPseudoSelectorsAndHidesHtmlOnNonHtmlContent() {
        ScriptExecutionResult redosRoot = runner.execute(new ScriptExecutionRequest(
                "t1", "redos-1", 1,
                "function parse(ctx) { ctx.html.select('*:matches((a+)+$)'); return { payload: {} }; }",
                "<div>aaaaaaaaaaaaaaaaaaaaaaaaaaaa!</div>", "text/html", "http://mock", 200
        ));
        assertFalse(redosRoot.success());
        assertEquals("js_exception", redosRoot.errorReason());
        assertTrue(redosRoot.errorMessage().contains("forbidden in sandbox"));

        ScriptExecutionResult redosChild = runner.execute(new ScriptExecutionRequest(
                "t1", "redos-2", 1,
                "function parse(ctx) { var el = ctx.html.selectFirst('div'); el.selectFirst('span:matchesOwn(x)'); return { payload: {} }; }",
                "<div><span>x</span></div>", "text/html", "http://mock", 200
        ));
        assertFalse(redosChild.success());
        assertEquals("js_exception", redosChild.errorReason());
        assertTrue(redosChild.errorMessage().contains("forbidden in sandbox"));

        ScriptExecutionResult nonHtmlCtx = runner.execute(new ScriptExecutionRequest(
                "t1", "json-ctx", 1,
                "function parse(ctx) { return { payload: { hasHtml: ctx.html !== null } }; }",
                "{}", "application/json", "http://mock", 200
        ));
        assertTrue(nonHtmlCtx.success(), nonHtmlCtx.errorMessage());
        assertEquals(Map.of("hasHtml", false), nonHtmlCtx.payload());
        assertTrue(nonHtmlCtx.durationNanos() > 0);
    }

    @Test
    void rejectsNonPositiveVmLimits() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new GraalJsScriptRunner(0, 100)
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> new GraalJsScriptRunner(1000, 0)
        );
    }

    @Test
    void blocksJsoupAttrRegexMatchTextAndEscapeBypasses() {
        List<String> forbiddenSelectors = List.of(
                "[data-val~=(a+)+$]",
                "div:has([data-val~=(a+)+$])",
                "div:MATCHES(foo)",
                "div:has(span:matchesWholeText(foo))",
                "div:matchText",
                "div:has(:matchtext)",
                "div\\\\:matches(foo)"
        );
        for (String selector : forbiddenSelectors) {
            String script = "function parse(ctx) { ctx.html.select('" + selector.replace("\\", "\\\\")
                    + "'); return { payload: {} }; }";
            ScriptExecutionResult rootRes = runner.execute(new ScriptExecutionRequest(
                    "t1", "jsoup-bypass", 1, script, "<div data-val='aaa'><span>foo</span></div>",
                    "text/html", "http://mock", 200
            ));
            assertFalse(rootRes.success(), "Expected rejection for selector: " + selector);
            assertEquals("js_exception", rootRes.errorReason(), "Selector: " + selector);
            assertTrue(rootRes.errorMessage().contains("forbidden in sandbox"),
                    "Unexpected message for " + selector + ": " + rootRes.errorMessage());
        }

        ScriptExecutionResult elBypass = runner.execute(new ScriptExecutionRequest(
                "t1", "jsoup-el", 1,
                "function parse(ctx) { var d = ctx.html.selectFirst('div'); d.select('span:matchText'); return { payload: {} }; }",
                "<div><span>x</span></div>", "text/html", "http://mock", 200
        ));
        assertFalse(elBypass.success());
        assertEquals("js_exception", elBypass.errorReason());
        assertTrue(elBypass.errorMessage().contains("forbidden in sandbox"));
    }

    @Test
    void enforcesOutputBudgetsAndRejectsNonFiniteBigIntOverflowAndSymbols() {
        // Null-array node-count OOM bypass (55 * 1000 = 55,000 nodes > 50,000 limit)
        ScriptExecutionResult nullArrayOom = runner.execute(new ScriptExecutionRequest(
                "t1", "null-oom", 1,
                "function parse(ctx) { var row = new Array(1000); var m = []; for (var i = 0; i < 55; i++) m.push(row); return { payload: m }; }",
                "{}", "application/json", "http://mock", 200
        ));
        assertFalse(nullArrayOom.success());
        assertEquals("resource_limit", nullArrayOom.errorReason());

        // Cumulative string char amplification OOM (10 * 600k = 6M chars > 4 MiB limit)
        ScriptExecutionResult stringAmpOom = runner.execute(new ScriptExecutionRequest(
                "t1", "str-oom", 1,
                "function parse(ctx) { var s = 'a'.repeat(600000); var a = []; for (var i = 0; i < 10; i++) a.push(s); return { payload: a }; }",
                "{}", "application/json", "http://mock", 200
        ));
        assertFalse(stringAmpOom.success());
        assertEquals("resource_limit", stringAmpOom.errorReason());

        // Non-finite doubles -> invalid_return
        for (String expr : List.of("NaN", "Infinity", "-Infinity")) {
            ScriptExecutionResult nonFinite = runner.execute(new ScriptExecutionRequest(
                    "t1", "nonfinite", 1,
                    "function parse(ctx) { return { payload: { v: " + expr + " } }; }",
                    "{}", "application/json", "http://mock", 200
            ));
            assertFalse(nonFinite.success());
            assertEquals("invalid_return", nonFinite.errorReason());
        }

        // Symbol -> invalid_return
        ScriptExecutionResult symbolRet = runner.execute(new ScriptExecutionRequest(
                "t1", "symbol", 1,
                "function parse(ctx) { return { payload: Symbol('secret') }; }",
                "{}", "application/json", "http://mock", 200
        ));
        assertFalse(symbolRet.success());
        assertEquals("invalid_return", symbolRet.errorReason());

        // Huge BigInt (> 256 bits) -> resource_limit
        ScriptExecutionResult hugeBigInt = runner.execute(new ScriptExecutionRequest(
                "t1", "bigint-huge", 1,
                "function parse(ctx) { return { payload: (2n ** 300n) }; }",
                "{}", "application/json", "http://mock", 200
        ));
        assertFalse(hugeBigInt.success());
        assertEquals("resource_limit", hugeBigInt.errorReason());

        // Bounded BigInt (<= 256 bits) -> allowed
        ScriptExecutionResult smallBigInt = runner.execute(new ScriptExecutionRequest(
                "t1", "bigint-ok", 1,
                "function parse(ctx) { return { payload: (2n ** 100n) }; }",
                "{}", "application/json", "http://mock", 200
        ));
        assertTrue(smallBigInt.success(), smallBigInt.errorMessage());
        assertEquals(BigInteger.TWO.pow(100), smallBigInt.payload());
    }
}
