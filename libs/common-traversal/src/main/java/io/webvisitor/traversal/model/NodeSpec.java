package io.webvisitor.traversal.model;

import io.webvisitor.traversal.condition.Condition;
import io.webvisitor.traversal.guard.VisitGuardSpec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Node specification combining Stage 1 HTTP properties and Stage 1.5 traversal metadata.
 */
public record NodeSpec(
        String id,
        String url,
        String method,
        Map<String, String> headers,
        Long timeoutMs,
        boolean root,
        Long intervalMs,
        Double priority,
        String bodyTemplate,
        Map<String, Object> defaultVars,
        UnresolvedPlaceholderPolicy unresolvedPlaceholderPolicy,
        boolean terminal,
        boolean eagerSlotRelease,
        Integer maxConcurrency,
        Integer maxVisits,
        List<VisitGuardSpec> guards,
        Condition pruneWhen,
        NavigatorSpec navigator
) {

    public NodeSpec {
        SpecParsers.requireIdentifier(id, "node.id");
        SpecParsers.requireNonBlankString(url, "node.url");
        if (method != null) {
            method = SpecParsers.requireHttpMethod(method, "node.method");
        }
        if (timeoutMs != null && timeoutMs <= 0) {
            throw new IllegalArgumentException("node.timeout_ms must be > 0, got: " + timeoutMs);
        }
        if (intervalMs != null && intervalMs <= 0) {
            throw new IllegalArgumentException("node.interval_ms must be > 0, got: " + intervalMs);
        }
        if (priority != null && !Double.isFinite(priority)) {
            throw new IllegalArgumentException("node.priority must be finite");
        }
        if (maxConcurrency != null && (maxConcurrency < 1 || maxConcurrency > 64)) {
            throw new IllegalArgumentException("node.max_concurrency must be in [1, 64], got: " + maxConcurrency);
        }
        if (maxVisits != null && maxVisits < 1) {
            throw new IllegalArgumentException("node.max_visits must be >= 1, got: " + maxVisits);
        }
        if (eagerSlotRelease && !terminal) {
            throw new IllegalArgumentException(
                    "node '" + id + "' enables eager_slot_release=true without terminal=true"
            );
        }
        if (terminal && navigator != null) {
            throw new IllegalArgumentException(
                    "Terminal node '" + id + "' must not attach node.navigator"
            );
        }
        headers = SpecParsers.copyHeaderMap(headers, "node.headers");
        defaultVars = SpecParsers.copyStringMapAllowNullValues(defaultVars, "node.default_vars");
        guards = guards != null ? List.copyOf(guards) : List.of();
    }

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("url", url);
        if (method != null) {
            out.put("method", method);
        }
        if (!headers.isEmpty()) {
            out.put("headers", headers);
        }
        if (timeoutMs != null) {
            out.put("timeout_ms", timeoutMs);
        }
        if (root) {
            out.put("root", true);
        }
        if (intervalMs != null) {
            out.put("interval_ms", intervalMs);
        }
        if (priority != null) {
            out.put("priority", priority);
        }
        if (bodyTemplate != null) {
            out.put("body_template", bodyTemplate);
        }
        if (!defaultVars.isEmpty()) {
            out.put("default_vars", defaultVars);
        }
        if (unresolvedPlaceholderPolicy != null) {
            out.put("unresolved_placeholder_policy", unresolvedPlaceholderPolicy.wireValue());
        }
        if (terminal) {
            out.put("terminal", true);
        }
        if (eagerSlotRelease) {
            out.put("eager_slot_release", true);
        }
        if (maxConcurrency != null) {
            out.put("max_concurrency", maxConcurrency);
        }
        if (maxVisits != null) {
            out.put("max_visits", maxVisits);
        }
        if (!guards.isEmpty()) {
            out.put("guards", guards.stream().map(VisitGuardSpec::toMap).toList());
        }
        if (pruneWhen != null) {
            out.put("prune_when", pruneWhen.toMap());
        }
        if (navigator != null) {
            out.put("navigator", navigator.toMap());
        }
        return Map.copyOf(out);
    }
}
