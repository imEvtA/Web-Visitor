package io.webvisitor.fetcher.traversal.guard;

import io.webvisitor.fetcher.http.adapter.SafeAddressValidator;
import io.webvisitor.fetcher.traversal.domain.GraphConfig;
import io.webvisitor.traversal.guard.VertexCandidate;
import io.webvisitor.traversal.guard.VisitDecision;
import io.webvisitor.traversal.guard.VisitGuardSpec;
import io.webvisitor.traversal.guard.VisitGuards;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VisitGuardEvaluatorTest {

    @Test
    void enforcesOriginScopeStaticAssetsContentTypeNormalizationAndStatusPrecedence() throws Exception {
        SafeAddressValidator validator = new SafeAddressValidator(
                host -> new InetAddress[]{InetAddress.getByName("93.184.216.34")}
        );
        VisitGuardEvaluator evaluator = new VisitGuardEvaluator(new VisitGuardRegistry(), validator, null);
        Set<GraphConfig.Origin> roots = Set.of(new GraphConfig.Origin("https", "shop.example", 443));
        List<VisitGuardSpec> guards = List.of(
                VisitGuards.sameOriginAsRoot(),
                VisitGuards.excludeStaticAssets(),
                new VisitGuardSpec.PageCharacteristics(null, Set.of("text/html", "application/json"), Set.of(200, 404), 10_000L)
        );

        VertexCandidate ext = new VertexCandidate("t1", "r1", "n1", null, 0, "GET",
                URI.create("https://evil.example/x"), Map.of(), Map.of(), Map.of(), Map.of(), null);
        VisitDecision extDec = evaluator.evaluateAll(guards, VisitGuardEvaluator.Stage.PRE_FETCH, ext, roots);
        assertEquals(VisitDecision.Action.SKIP, extDec.action());
        assertEquals(VisitDecision.ReasonCode.ORIGIN_MISMATCH, extDec.reasonCode());

        VertexCandidate png = new VertexCandidate("t1", "r1", "n1", null, 0, "GET",
                URI.create("https://shop.example/static/banner.png"), Map.of(), Map.of(), Map.of(), Map.of(), null);
        VisitDecision pngDec = evaluator.evaluateAll(guards, VisitGuardEvaluator.Stage.PRE_FETCH, png, roots);
        assertEquals(VisitDecision.ReasonCode.STATIC_ASSET, pngDec.reasonCode());

        VertexCandidate okHtml = new VertexCandidate("t1", "r1", "n1", null, 0, "GET",
                URI.create("https://shop.example/catalog"), Map.of(), Map.of(), Map.of(), Map.of(),
                new VertexCandidate.ResponseMeta(404, "TEXT/HTML; charset=UTF-8", 512, null));
        assertEquals(VisitDecision.Action.VISIT,
                evaluator.evaluateAll(guards, VisitGuardEvaluator.Stage.RESPONSE_HEAD, okHtml, roots).action());

        VertexCandidate big = new VertexCandidate("t1", "r1", "n1", null, 0, "GET",
                URI.create("https://shop.example/catalog"), Map.of(), Map.of(), Map.of(), Map.of(),
                new VertexCandidate.ResponseMeta(200, "application/json", 50_000, null));
        assertEquals(VisitDecision.ReasonCode.CONTENT_TOO_LARGE,
                evaluator.evaluateAll(guards, VisitGuardEvaluator.Stage.RESPONSE_HEAD, big, roots).reasonCode());

        VertexCandidate redirect = new VertexCandidate("t1", "r1", "n1", null, 0, "GET",
                URI.create("https://other.example/login"), Map.of(), Map.of(), Map.of(), Map.of(),
                new VertexCandidate.ResponseMeta(302, null, -1, URI.create("https://shop.example/go")));
        assertEquals(VisitDecision.ReasonCode.REDIRECT_DENIED,
                evaluator.evaluateAll(guards, VisitGuardEvaluator.Stage.ON_REDIRECT, redirect, roots).reasonCode());

        // AnyOf MUST NOT short-circuit past OriginScope
        List<VisitGuardSpec> anyWithOrigin = List.of(new VisitGuardSpec.AnyOf(List.of(
                VisitGuards.allowedPathPrefixes("/public"),
                VisitGuards.sameOriginAsRoot()
        )));
        VertexCandidate bypassAttempt = new VertexCandidate("t1", "r1", "n1", null, 0, "GET",
                URI.create("https://evil.example/public/data"), Map.of(), Map.of(), Map.of(), Map.of(), null);
        assertEquals(VisitDecision.Action.SKIP,
                evaluator.evaluateAll(anyWithOrigin, VisitGuardEvaluator.Stage.PRE_FETCH, bypassAttempt, roots).action());
    }
}
