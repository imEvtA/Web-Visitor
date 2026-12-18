package io.webvisitor.traversal.terminal;

import io.webvisitor.traversal.condition.Condition;

import java.util.List;

/**
 * Fluent static factory DSL for constructing {@link TerminalRuleSpec} rules.
 */
public final class TerminalRules {

    private TerminalRules() {
    }

    public static TerminalRuleSpec urlPathRegex(String pattern) {
        return new TerminalRuleSpec.UrlPathRegex(pattern);
    }

    public static TerminalRuleSpec when(Condition condition) {
        return new TerminalRuleSpec.When(condition);
    }

    public static TerminalRuleSpec customJs(String scriptBody) {
        return new TerminalRuleSpec.CustomJs(scriptBody);
    }

    public static TerminalRuleSpec anyOf(TerminalRuleSpec... rules) {
        return new TerminalRuleSpec.AnyOf(List.of(rules));
    }

    public static TerminalRuleSpec allOf(TerminalRuleSpec... rules) {
        return new TerminalRuleSpec.AllOf(List.of(rules));
    }

    public static TerminalRuleSpec not(TerminalRuleSpec rule) {
        return new TerminalRuleSpec.Not(rule);
    }
}
