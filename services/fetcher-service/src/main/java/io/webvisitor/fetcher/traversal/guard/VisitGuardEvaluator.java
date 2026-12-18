package io.webvisitor.fetcher.traversal.guard;

import io.webvisitor.fetcher.http.adapter.SafeAddressValidator;
import io.webvisitor.fetcher.traversal.domain.GraphConfig;
import io.webvisitor.traversal.condition.Condition;
import io.webvisitor.traversal.condition.ConditionContext;
import io.webvisitor.traversal.condition.ConditionEvaluator;
import io.webvisitor.traversal.guard.VertexCandidate;
import io.webvisitor.traversal.guard.VisitDecision;
import io.webvisitor.traversal.guard.VisitGuard;
import io.webvisitor.traversal.guard.VisitGuardSpec;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Stage-partitioned {@code VisitGuard} evaluator ({@code PRE_FETCH}, {@code ON_REDIRECT}, {@code RESPONSE_HEAD},
 * {@code POST_PARSE}). Rules referencing {@code transition.*} or {@code responseMeta} never evaluate on earlier stages.
 */
public class VisitGuardEvaluator {

    public enum Stage {
        PRE_FETCH,
        ON_REDIRECT,
        RESPONSE_HEAD,
        POST_PARSE
    }

    private final VisitGuardRegistry guardRegistry;
    private final SafeAddressValidator addressValidator;
    private final BiFunction<String, VertexCandidate, VisitDecision> customJsEvaluator;

    public VisitGuardEvaluator(
            VisitGuardRegistry guardRegistry,
            SafeAddressValidator addressValidator,
            BiFunction<String, VertexCandidate, VisitDecision> customJsEvaluator
    ) {
        this.guardRegistry = guardRegistry != null ? guardRegistry : new VisitGuardRegistry();
        this.addressValidator = addressValidator != null ? addressValidator : new SafeAddressValidator();
        this.customJsEvaluator = customJsEvaluator;
    }

    public VisitDecision evaluateAll(
            List<VisitGuardSpec> specs,
            Stage stage,
            VertexCandidate candidate,
            Set<GraphConfig.Origin> rootOrigins
    ) {
        if (specs == null || specs.isEmpty()) {
            return VisitDecision.visit();
        }
        for (VisitGuardSpec spec : specs) {
            VisitDecision decision = evaluate(spec, stage, candidate, rootOrigins, false);
            if (decision.action() != VisitDecision.Action.VISIT) {
                return decision;
            }
        }
        return VisitDecision.visit();
    }

    public Set<Integer> collectAllowedHttpStatuses(List<VisitGuardSpec> specs) {
        if (specs == null || specs.isEmpty()) {
            return Set.of();
        }
        java.util.LinkedHashSet<Integer> allowed = new java.util.LinkedHashSet<>();
        for (VisitGuardSpec spec : specs) {
            collectAllowedStatuses(spec, allowed);
        }
        return Set.copyOf(allowed);
    }

    private static void collectAllowedStatuses(VisitGuardSpec spec, Set<Integer> out) {
        switch (spec) {
            case VisitGuardSpec.PageCharacteristics pc -> out.addAll(pc.allowedHttpStatuses());
            case VisitGuardSpec.AllOf a -> a.guards().forEach(g -> collectAllowedStatuses(g, out));
            case VisitGuardSpec.AnyOf a -> a.guards().forEach(g -> collectAllowedStatuses(g, out));
            default -> {
            }
        }
    }

    private VisitDecision evaluate(
            VisitGuardSpec spec,
            Stage stage,
            VertexCandidate candidate,
            Set<GraphConfig.Origin> rootOrigins,
            boolean negated
    ) {
        if (spec == null) {
            return VisitDecision.visit();
        }
        return switch (spec) {
            case VisitGuardSpec.OriginScope origin -> {
                if (negated) {
                    yield VisitDecision.abortRun(VisitDecision.ReasonCode.GUARD_ERROR,
                            "OriginScope cannot be evaluated inside Not");
                }
                if (stage == Stage.PRE_FETCH || stage == Stage.ON_REDIRECT) {
                    yield evaluateOriginScope(origin, candidate.resolvedUri(), rootOrigins, stage);
                }
                yield VisitDecision.visit();
            }
            case VisitGuardSpec.EndpointAddress addr -> {
                if (stage == Stage.PRE_FETCH || stage == Stage.ON_REDIRECT) {
                    yield evaluateEndpointAddress(addr, candidate.resolvedUri());
                }
                yield VisitDecision.visit();
            }
            case VisitGuardSpec.PageCharacteristics pc -> evaluatePageCharacteristics(pc, stage, candidate);
            case VisitGuardSpec.CustomJs js -> {
                if (stage != Stage.PRE_FETCH) {
                    yield VisitDecision.visit();
                }
                if (customJsEvaluator == null) {
                    yield VisitDecision.abortRun(VisitDecision.ReasonCode.GUARD_ERROR, "No JS guard runner configured");
                }
                yield customJsEvaluator.apply(js.scriptBody(), candidate);
            }
            case VisitGuardSpec.NamedRef ref -> {
                if (stage != Stage.PRE_FETCH) {
                    yield VisitDecision.visit();
                }
                Optional<VisitGuard> guardOpt = guardRegistry.find(ref.name());
                if (guardOpt.isEmpty()) {
                    yield VisitDecision.skip(VisitDecision.ReasonCode.GUARD_ERROR, "Unknown named guard: " + ref.name());
                }
                yield guardOpt.get().evaluate(candidate);
            }
            case VisitGuardSpec.AllOf all -> {
                for (VisitGuardSpec child : all.guards()) {
                    VisitDecision d = evaluate(child, stage, candidate, rootOrigins, negated);
                    if (d.action() != VisitDecision.Action.VISIT) {
                        yield d;
                    }
                }
                yield VisitDecision.visit();
            }
            case VisitGuardSpec.AnyOf any -> {
                VisitDecision lastSkip = null;
                boolean anyDeferred = false;
                boolean anyVisit = false;
                boolean anyApplicable = false;
                for (VisitGuardSpec child : any.guards()) {
                    // OriginScope (including SSRF private-network checks) must NEVER be short-circuited by AnyOf
                    boolean isOrigin = containsOriginScope(child);
                    if (!isApplicableAtStage(child, stage)) {
                        anyDeferred = true;
                        continue;
                    }
                    anyApplicable = true;
                    VisitDecision d = evaluate(child, stage, candidate, rootOrigins, negated);
                    if (d.action() == VisitDecision.Action.ABORT_RUN) {
                        yield d;
                    }
                    if (isOrigin && d.action() == VisitDecision.Action.SKIP) {
                        yield d;
                    }
                    if (d.action() == VisitDecision.Action.VISIT) {
                        anyVisit = true;
                    } else {
                        lastSkip = d;
                    }
                }
                if (anyVisit || !anyApplicable || anyDeferred) {
                    yield VisitDecision.visit();
                }
                yield lastSkip != null ? lastSkip : VisitDecision.visit();
            }
            case VisitGuardSpec.Not not -> {
                if (!isFullyApplicableAtStage(not.guard(), stage)) {
                    yield VisitDecision.visit();
                }
                VisitDecision inner = evaluate(not.guard(), stage, candidate, rootOrigins, true);
                if (inner.action() == VisitDecision.Action.ABORT_RUN) {
                    yield inner;
                }
                yield inner.action() == VisitDecision.Action.VISIT
                        ? VisitDecision.skip(VisitDecision.ReasonCode.CONDITION_FALSE, "Guard 'not' condition rejected vertex")
                        : VisitDecision.visit();
            }
        };
    }

    private boolean isApplicableAtStage(VisitGuardSpec spec, Stage stage) {
        return switch (spec) {
            case VisitGuardSpec.OriginScope _, VisitGuardSpec.EndpointAddress _ ->
                    stage == Stage.PRE_FETCH || stage == Stage.ON_REDIRECT;
            case VisitGuardSpec.PageCharacteristics pc -> {
                boolean hasResp = !pc.allowedContentTypes().isEmpty()
                        || !pc.allowedHttpStatuses().isEmpty()
                        || pc.maxContentBytes() != null;
                boolean usesTransition = pc.when() != null && conditionReferencesPrefix(pc.when(), "transition.");
                boolean usesResponse = pc.when() != null && (
                        conditionReferencesPrefix(pc.when(), "meta.httpStatus")
                                || conditionReferencesPrefix(pc.when(), "responseMeta")
                );
                if (stage == Stage.RESPONSE_HEAD) yield hasResp || usesResponse;
                if (pc.when() == null) yield false;
                if (stage == Stage.POST_PARSE) yield usesTransition;
                if (stage == Stage.PRE_FETCH) yield !usesTransition && !usesResponse;
                yield false;
            }
            case VisitGuardSpec.CustomJs _, VisitGuardSpec.NamedRef _ -> stage == Stage.PRE_FETCH;
            case VisitGuardSpec.AllOf a -> a.guards().stream().anyMatch(g -> isApplicableAtStage(g, stage));
            case VisitGuardSpec.AnyOf a -> a.guards().stream().anyMatch(g -> isApplicableAtStage(g, stage));
            case VisitGuardSpec.Not n -> isFullyApplicableAtStage(n.guard(), stage);
        };
    }

    private boolean isFullyApplicableAtStage(VisitGuardSpec spec, Stage stage) {
        return switch (spec) {
            case VisitGuardSpec.OriginScope _, VisitGuardSpec.EndpointAddress _ ->
                    stage == Stage.PRE_FETCH || stage == Stage.ON_REDIRECT;
            case VisitGuardSpec.PageCharacteristics pc -> {
                boolean hasResp = !pc.allowedContentTypes().isEmpty()
                        || !pc.allowedHttpStatuses().isEmpty()
                        || pc.maxContentBytes() != null;
                boolean usesTransition = pc.when() != null && conditionReferencesPrefix(pc.when(), "transition.");
                boolean usesResponse = pc.when() != null && (
                        conditionReferencesPrefix(pc.when(), "meta.httpStatus")
                                || conditionReferencesPrefix(pc.when(), "responseMeta")
                );
                if (stage == Stage.PRE_FETCH) yield !hasResp && !usesTransition && !usesResponse && pc.when() != null;
                if (stage == Stage.RESPONSE_HEAD) yield (hasResp || usesResponse) && !usesTransition && (pc.when() == null || usesResponse);
                if (stage == Stage.POST_PARSE) yield !hasResp && usesTransition && !usesResponse;
                yield false;
            }
            case VisitGuardSpec.CustomJs _, VisitGuardSpec.NamedRef _ -> stage == Stage.PRE_FETCH;
            case VisitGuardSpec.AllOf a -> a.guards().stream().allMatch(g -> isFullyApplicableAtStage(g, stage));
            case VisitGuardSpec.AnyOf a -> a.guards().stream().allMatch(g -> isFullyApplicableAtStage(g, stage));
            case VisitGuardSpec.Not n -> isFullyApplicableAtStage(n.guard(), stage);
        };
    }

    private static boolean containsOriginScope(VisitGuardSpec spec) {
        return switch (spec) {
            case VisitGuardSpec.OriginScope _ -> true;
            case VisitGuardSpec.AllOf a -> a.guards().stream().anyMatch(VisitGuardEvaluator::containsOriginScope);
            case VisitGuardSpec.AnyOf a -> a.guards().stream().anyMatch(VisitGuardEvaluator::containsOriginScope);
            case VisitGuardSpec.Not n -> containsOriginScope(n.guard());
            default -> false;
        };
    }

    private VisitDecision evaluateOriginScope(
            VisitGuardSpec.OriginScope spec,
            URI uri,
            Set<GraphConfig.Origin> rootOrigins,
            Stage stage
    ) {
        if (uri == null) {
            return VisitDecision.skip(VisitDecision.ReasonCode.SCHEME_DENIED, "Candidate URI is null");
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!spec.allowedSchemes().contains(scheme)) {
            return VisitDecision.skip(VisitDecision.ReasonCode.SCHEME_DENIED, "Disallowed scheme: " + scheme);
        }
        if (spec.blockPrivateNetworks()) {
            try {
                addressValidator.resolveAndPinSafeAddress(uri);
            } catch (SecurityException ex) {
                return VisitDecision.abortRun(VisitDecision.ReasonCode.PRIVATE_NETWORK, ex.getMessage());
            } catch (IllegalArgumentException ex) {
                return VisitDecision.abortRun(VisitDecision.ReasonCode.PRIVATE_NETWORK, ex.getMessage());
            } catch (Exception ex) {
                return VisitDecision.skip(VisitDecision.ReasonCode.ORIGIN_MISMATCH, "DNS resolution failed: " + ex.getMessage());
            }
        }
        if (stage == Stage.ON_REDIRECT && !spec.validateRedirects()) {
            return VisitDecision.visit();
        }
        GraphConfig.Origin candidateOrigin = GraphConfig.Origin.fromUri(uri);
        boolean matched = false;
        if (spec.sameOriginAsRoot() && rootOrigins != null && rootOrigins.contains(candidateOrigin)) {
            matched = true;
        }
        if (!matched && !spec.allowedHosts().isEmpty()) {
            String host = candidateOrigin.host();
            for (String allowed : spec.allowedHosts()) {
                String normAllowed = allowed.toLowerCase(Locale.ROOT);
                if (host.equals(normAllowed) || (spec.allowSubdomains() && host.endsWith("." + normAllowed))) {
                    matched = true;
                    break;
                }
            }
        }
        if (!matched) {
            VisitDecision.ReasonCode code = stage == Stage.ON_REDIRECT
                    ? VisitDecision.ReasonCode.REDIRECT_DENIED
                    : VisitDecision.ReasonCode.ORIGIN_MISMATCH;
            return VisitDecision.skip(code, "Origin not allowed: " + candidateOrigin.host());
        }
        return VisitDecision.visit();
    }

    private VisitDecision evaluateEndpointAddress(VisitGuardSpec.EndpointAddress spec, URI uri) {
        if (uri == null) {
            return VisitDecision.skip(VisitDecision.ReasonCode.PATH_DENIED, "Candidate URI is null");
        }
        String raw = uri.toString();
        if (spec.maxUrlLength() != null && raw.length() > spec.maxUrlLength()) {
            return VisitDecision.skip(VisitDecision.ReasonCode.URL_TOO_LONG, "URL exceeds max length");
        }
        String path = uri.getRawPath() != null && !uri.getRawPath().isEmpty() ? uri.getRawPath() : "/";
        if (!spec.allowedPathPrefixes().isEmpty()
                && spec.allowedPathPrefixes().stream().noneMatch(path::startsWith)) {
            return VisitDecision.skip(VisitDecision.ReasonCode.PATH_DENIED, "Path not in allowed prefixes");
        }
        if (spec.deniedPathPrefixes().stream().anyMatch(path::startsWith)) {
            return VisitDecision.skip(VisitDecision.ReasonCode.PATH_DENIED, "Path matches denied prefix");
        }
        if (spec.allowPathPattern() != null && !spec.allowPathPattern().matcher(path).find()) {
            return VisitDecision.skip(VisitDecision.ReasonCode.PATH_DENIED, "Path does not match allow_path_regex");
        }
        if (spec.denyPathPattern() != null && spec.denyPathPattern().matcher(path).find()) {
            return VisitDecision.skip(VisitDecision.ReasonCode.PATH_DENIED, "Path matches deny_path_regex");
        }
        if (!spec.deniedExtensions().isEmpty()) {
            String lowerPath = path.toLowerCase(Locale.ROOT);
            for (String ext : spec.deniedExtensions()) {
                String normExt = ext.toLowerCase(Locale.ROOT);
                if (!normExt.startsWith(".")) normExt = "." + normExt;
                if (lowerPath.endsWith(normExt)) {
                    return VisitDecision.skip(VisitDecision.ReasonCode.STATIC_ASSET, "Denied extension: " + normExt);
                }
            }
        }
        String rawQuery = uri.getRawQuery();
        if (rawQuery != null && !rawQuery.isEmpty() && (!spec.deniedQueryParams().isEmpty() || spec.maxQueryParams() != null)) {
            String[] pairs = rawQuery.split("&");
            int count = 0;
            for (String pair : pairs) {
                if (pair.isEmpty()) continue;
                count++;
                int eq = pair.indexOf('=');
                String name = URLDecoder.decode(eq >= 0 ? pair.substring(0, eq) : pair, StandardCharsets.UTF_8);
                if (spec.deniedQueryParams().contains(name)) {
                    return VisitDecision.skip(VisitDecision.ReasonCode.QUERY_TRAP, "Denied query param: " + name);
                }
            }
            if (spec.maxQueryParams() != null && count > spec.maxQueryParams()) {
                return VisitDecision.skip(VisitDecision.ReasonCode.QUERY_TRAP, "Query param count exceeds limit");
            }
        }
        return VisitDecision.visit();
    }

    private VisitDecision evaluatePageCharacteristics(
            VisitGuardSpec.PageCharacteristics spec,
            Stage stage,
            VertexCandidate candidate
    ) {
        if (stage == Stage.RESPONSE_HEAD) {
            VertexCandidate.ResponseMeta meta = candidate.responseMeta();
            if (meta == null) {
                return VisitDecision.visit();
            }
            if (!spec.allowedHttpStatuses().isEmpty() && !spec.allowedHttpStatuses().contains(meta.httpStatus())) {
                return VisitDecision.skip(VisitDecision.ReasonCode.HTTP_STATUS_DENIED,
                        "HTTP status not allowed: " + meta.httpStatus());
            }
            if (!spec.allowedContentTypes().isEmpty()) {
                String normCt = normalizeMediaType(meta.contentType());
                boolean ok = spec.allowedContentTypes().stream()
                        .map(VisitGuardEvaluator::normalizeMediaType)
                        .anyMatch(normCt::equals);
                if (!ok) {
                    return VisitDecision.skip(VisitDecision.ReasonCode.CONTENT_TYPE_DENIED,
                            "Content-Type not allowed: " + normCt);
                }
            }
            if (spec.maxContentBytes() != null && meta.contentLength() > spec.maxContentBytes()) {
                return VisitDecision.skip(VisitDecision.ReasonCode.CONTENT_TOO_LARGE,
                        "Content-Length exceeds limit: " + meta.contentLength());
            }
            if (spec.when() != null
                    && !conditionReferencesPrefix(spec.when(), "transition.")
                    && (conditionReferencesPrefix(spec.when(), "meta.httpStatus")
                        || conditionReferencesPrefix(spec.when(), "responseMeta"))) {
                boolean ok = ConditionEvaluator.evaluate(spec.when(), toConditionContext(candidate));
                if (!ok) {
                    return VisitDecision.skip(VisitDecision.ReasonCode.CONDITION_FALSE,
                            "PageCharacteristics.when evaluated false at RESPONSE_HEAD");
                }
            }
            return VisitDecision.visit();
        }
        if (spec.when() == null) {
            return VisitDecision.visit();
        }
        boolean usesTransition = conditionReferencesPrefix(spec.when(), "transition.");
        boolean usesResponse = conditionReferencesPrefix(spec.when(), "meta.httpStatus");
        if (stage == Stage.PRE_FETCH && (usesTransition || usesResponse)) {
            return VisitDecision.visit();
        }
        if (stage == Stage.POST_PARSE && !usesTransition) {
            return VisitDecision.visit();
        }
        if (stage == Stage.ON_REDIRECT) {
            return VisitDecision.visit();
        }
        ConditionContext ctx = toConditionContext(candidate);
        boolean ok = ConditionEvaluator.evaluate(spec.when(), ctx);
        return ok
                ? VisitDecision.visit()
                : VisitDecision.skip(VisitDecision.ReasonCode.CONDITION_FALSE, "PageCharacteristics.when evaluated false");
    }

    public static String normalizeMediaType(String rawContentType) {
        if (rawContentType == null || rawContentType.isBlank()) {
            return "";
        }
        int semi = rawContentType.indexOf(';');
        String base = semi >= 0 ? rawContentType.substring(0, semi) : rawContentType;
        return base.trim().toLowerCase(Locale.ROOT);
    }

    private static ConditionContext toConditionContext(VertexCandidate c) {
        URI uri = c.resolvedUri();
        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put("depth", c.depth());
        meta.put("url", uri != null ? uri.toString() : "");
        meta.put("host", uri != null && uri.getHost() != null ? uri.getHost() : "");
        meta.put("path", uri != null && uri.getRawPath() != null ? uri.getRawPath() : "/");
        if (c.responseMeta() != null) {
            meta.put("httpStatus", c.responseMeta().httpStatus());
        }
        return new ConditionContext(
                c.parentTransitionData() != null ? c.parentTransitionData() : Map.of(),
                c.frameContext() != null ? c.frameContext() : Map.of(),
                c.sharedContext() != null ? c.sharedContext() : Map.of(),
                Map.of(),
                meta
        );
    }

    static boolean conditionReferencesPrefix(Condition condition, String prefix) {
        return switch (condition) {
            case Condition.Comparison cmp -> cmp.path() != null && cmp.path().startsWith(prefix);
            case Condition.All a -> a.conditions().stream().anyMatch(c -> conditionReferencesPrefix(c, prefix));
            case Condition.Any a -> a.conditions().stream().anyMatch(c -> conditionReferencesPrefix(c, prefix));
            case Condition.Not n -> conditionReferencesPrefix(n.condition(), prefix);
        };
    }
}
