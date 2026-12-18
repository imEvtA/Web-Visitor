package io.webvisitor.fetcher.traversal.guard;

import io.webvisitor.traversal.condition.ConditionContext;
import io.webvisitor.traversal.condition.ConditionEvaluator;
import io.webvisitor.traversal.terminal.TerminalRuleSpec;

import java.net.URI;
import java.util.List;
import java.util.function.BiFunction;

/**
 * Evaluates {@code TerminalRuleSpec} AST using three-valued logic at pre-fetch (so {@code Not(CustomJs)} or
 * {@code Not(transition.*)} never falsely marks nodes terminal before download) and full evaluation at post-parse.
 */
public class TerminalRuleEvaluator {

    private enum TriBool {
        TRUE,
        FALSE,
        UNKNOWN
    }

    private final BiFunction<String, ConditionContext, Boolean> customJsTerminal;

    public TerminalRuleEvaluator(BiFunction<String, ConditionContext, Boolean> customJsTerminal) {
        this.customJsTerminal = customJsTerminal;
    }

    public boolean isPreFetchTerminal(List<TerminalRuleSpec> rules, URI resolvedUri, ConditionContext context) {
        if (rules == null || rules.isEmpty()) {
            return false;
        }
        for (TerminalRuleSpec rule : rules) {
            if (evalPreFetch(rule, resolvedUri, context) == TriBool.TRUE) {
                return true;
            }
        }
        return false;
    }

    public boolean isPostParseTerminal(List<TerminalRuleSpec> rules, URI resolvedUri, ConditionContext context) {
        if (rules == null || rules.isEmpty()) {
            return false;
        }
        for (TerminalRuleSpec rule : rules) {
            if (evalPostParse(rule, resolvedUri, context)) {
                return true;
            }
        }
        return false;
    }

    private TriBool evalPreFetch(TerminalRuleSpec rule, URI resolvedUri, ConditionContext context) {
        return switch (rule) {
            case TerminalRuleSpec.UrlPathRegex r -> {
                String path = normalizedPath(resolvedUri);
                yield r.compiled().matcher(path).find() ? TriBool.TRUE : TriBool.FALSE;
            }
            case TerminalRuleSpec.When w -> {
                if (VisitGuardEvaluator.conditionReferencesPrefix(w.condition(), "transition.")) {
                    yield TriBool.UNKNOWN;
                }
                yield ConditionEvaluator.evaluate(w.condition(), context) ? TriBool.TRUE : TriBool.FALSE;
            }
            case TerminalRuleSpec.CustomJs _ -> TriBool.UNKNOWN;
            case TerminalRuleSpec.AnyOf a -> {
                boolean hasUnknown = false;
                for (TerminalRuleSpec child : a.rules()) {
                    TriBool v = evalPreFetch(child, resolvedUri, context);
                    if (v == TriBool.TRUE) yield TriBool.TRUE;
                    if (v == TriBool.UNKNOWN) hasUnknown = true;
                }
                yield hasUnknown ? TriBool.UNKNOWN : TriBool.FALSE;
            }
            case TerminalRuleSpec.AllOf a -> {
                boolean hasUnknown = false;
                for (TerminalRuleSpec child : a.rules()) {
                    TriBool v = evalPreFetch(child, resolvedUri, context);
                    if (v == TriBool.FALSE) yield TriBool.FALSE;
                    if (v == TriBool.UNKNOWN) hasUnknown = true;
                }
                yield hasUnknown ? TriBool.UNKNOWN : TriBool.TRUE;
            }
            case TerminalRuleSpec.Not n -> switch (evalPreFetch(n.rule(), resolvedUri, context)) {
                case TRUE -> TriBool.FALSE;
                case FALSE -> TriBool.TRUE;
                case UNKNOWN -> TriBool.UNKNOWN;
            };
        };
    }

    private boolean evalPostParse(TerminalRuleSpec rule, URI resolvedUri, ConditionContext context) {
        return switch (rule) {
            case TerminalRuleSpec.UrlPathRegex r -> {
                String path = normalizedPath(resolvedUri);
                yield r.compiled().matcher(path).find();
            }
            case TerminalRuleSpec.When w -> ConditionEvaluator.evaluate(w.condition(), context);
            case TerminalRuleSpec.CustomJs js -> customJsTerminal != null
                    && Boolean.TRUE.equals(customJsTerminal.apply(js.scriptBody(), context));
            case TerminalRuleSpec.AnyOf a -> a.rules().stream().anyMatch(r -> evalPostParse(r, resolvedUri, context));
            case TerminalRuleSpec.AllOf a -> a.rules().stream().allMatch(r -> evalPostParse(r, resolvedUri, context));
            case TerminalRuleSpec.Not n -> !evalPostParse(n.rule(), resolvedUri, context);
        };
    }

    private static String normalizedPath(URI uri) {
        if (uri == null || uri.getRawPath() == null || uri.getRawPath().isEmpty()) {
            return "/";
        }
        return uri.getRawPath();
    }
}
