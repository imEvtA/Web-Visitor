package io.webvisitor.traversal.model;

import io.webvisitor.traversal.condition.Condition;
import io.webvisitor.traversal.guard.VisitGuardSpec;
import io.webvisitor.traversal.terminal.TerminalRuleSpec;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable parsed representation of a {@code graph_definition} produced by the single shared
 * {@link io.webvisitor.traversal.validation.GraphDefinitionParser} for both control-plane validation
 * and fetcher runtime configuration.
 */
public record ParsedGraphDefinition(
        FrontierMode frontierMode,
        VisitedPolicy visitedPolicy,
        boolean canonicalizeUrl,
        Set<String> ignoredQueryParams,
        int maxConcurrency,
        Long taskTimeoutMs,
        TraversalBounds bounds,
        List<VisitGuardSpec> guards,
        List<TerminalRuleSpec> terminalRules,
        NavigatorSpec navigator,
        Map<String, ParsedNode> nodes,
        List<CombinatorSpec> combinators
) {

    public record ParsedNode(
            String id,
            String url,
            String method,
            Map<String, String> headers,
            long timeoutMs,
            boolean root,
            Long intervalMs,
            double priority,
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
    }
}
