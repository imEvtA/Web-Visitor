package io.webvisitor.traversal.terminal;

import com.google.re2j.Pattern;
import io.webvisitor.traversal.condition.Condition;
import io.webvisitor.traversal.model.SpecParsers;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Serializable {@code TerminalRule} specification marking leaf vertices whose subtree must not expand further.
 */
public sealed interface TerminalRuleSpec
        permits TerminalRuleSpec.UrlPathRegex,
        TerminalRuleSpec.When,
        TerminalRuleSpec.CustomJs,
        TerminalRuleSpec.AnyOf,
        TerminalRuleSpec.AllOf,
        TerminalRuleSpec.Not {

    Map<String, Object> toMap();

    record UrlPathRegex(String pattern, Pattern compiled) implements TerminalRuleSpec {
        public UrlPathRegex(String pattern) {
            this(pattern, SpecParsers.compilePattern(pattern, "terminal_rule.pattern"));
        }

        public UrlPathRegex {
            SpecParsers.requireNonBlankString(pattern, "terminal_rule.pattern");
            if (compiled == null) {
                compiled = SpecParsers.compilePattern(pattern, "terminal_rule.pattern");
            } else {
                if (pattern.length() > SpecParsers.MAX_REGEX_LENGTH) {
                    throw new IllegalArgumentException(
                            "terminal_rule.pattern exceeds max regex length ("
                                    + SpecParsers.MAX_REGEX_LENGTH + "): " + pattern.length()
                    );
                }
                if (!compiled.pattern().equals(pattern)) {
                    throw new IllegalArgumentException("compiled pattern does not match terminal_rule.pattern");
                }
            }
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("type", "url_path_regex", "pattern", pattern);
        }

        @Override
        public boolean equals(Object o) {
            return (this == o) || (o instanceof UrlPathRegex other && Objects.equals(pattern, other.pattern));
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(pattern);
        }
    }

    record When(Condition condition) implements TerminalRuleSpec {
        public When {
            Objects.requireNonNull(condition, "terminal_rule.condition must not be null");
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("type", "when", "condition", condition.toMap());
        }
    }

    record CustomJs(String scriptBody) implements TerminalRuleSpec {
        public CustomJs {
            SpecParsers.requireScriptBody(scriptBody, "terminal_rule.script_body");
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("type", "custom_js", "script_body", scriptBody);
        }
    }

    record AnyOf(List<TerminalRuleSpec> rules) implements TerminalRuleSpec {
        public AnyOf {
            if (rules == null || rules.isEmpty()) {
                throw new IllegalArgumentException("terminal_rule 'any_of' must contain at least one rule");
            }
            rules = List.copyOf(rules);
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("type", "any_of", "rules", rules.stream().map(TerminalRuleSpec::toMap).toList());
        }
    }

    record AllOf(List<TerminalRuleSpec> rules) implements TerminalRuleSpec {
        public AllOf {
            if (rules == null || rules.isEmpty()) {
                throw new IllegalArgumentException("terminal_rule 'all_of' must contain at least one rule");
            }
            rules = List.copyOf(rules);
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("type", "all_of", "rules", rules.stream().map(TerminalRuleSpec::toMap).toList());
        }
    }

    record Not(TerminalRuleSpec rule) implements TerminalRuleSpec {
        public Not {
            Objects.requireNonNull(rule, "terminal_rule 'not' must wrap a non-null rule");
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("type", "not", "rule", rule.toMap());
        }
    }

    static TerminalRuleSpec fromMap(Map<String, Object> map) {
        return fromMap(map, 0);
    }

    private static TerminalRuleSpec fromMap(Map<String, Object> map, int depth) {
        SpecParsers.checkAstDepth(depth, "terminal_rule");
        if (map == null || map.isEmpty()) {
            throw new IllegalArgumentException("terminal_rule must be a non-empty object");
        }
        String type = SpecParsers.requireNonBlankString(map.get("type"), "terminal_rule.type");
        return switch (type) {
            case "url_path_regex" -> {
                SpecParsers.rejectUnknownKeys(map, Set.of("type", "pattern"), "terminal_rule(url_path_regex)");
                yield new UrlPathRegex(SpecParsers.requireNonBlankString(map.get("pattern"), "terminal_rule.pattern"));
            }
            case "when" -> {
                SpecParsers.rejectUnknownKeys(map, Set.of("type", "condition"), "terminal_rule(when)");
                yield new When(Condition.fromMap(SpecParsers.requireObjectMap(map.get("condition"), "terminal_rule.condition")));
            }
            case "custom_js" -> {
                SpecParsers.rejectUnknownKeys(map, Set.of("type", "script_body"), "terminal_rule(custom_js)");
                yield new CustomJs(SpecParsers.requireScriptBody(map.get("script_body"), "terminal_rule.script_body"));
            }
            case "any_of" -> {
                SpecParsers.rejectUnknownKeys(map, Set.of("type", "rules"), "terminal_rule(any_of)");
                yield new AnyOf(parseRuleList(map.get("rules"), "terminal_rule.rules", depth + 1));
            }
            case "all_of" -> {
                SpecParsers.rejectUnknownKeys(map, Set.of("type", "rules"), "terminal_rule(all_of)");
                yield new AllOf(parseRuleList(map.get("rules"), "terminal_rule.rules", depth + 1));
            }
            case "not" -> {
                SpecParsers.rejectUnknownKeys(map, Set.of("type", "rule"), "terminal_rule(not)");
                yield new Not(fromMap(SpecParsers.requireObjectMap(map.get("rule"), "terminal_rule.rule"), depth + 1));
            }
            default -> throw new IllegalArgumentException("Unsupported terminal_rule type: " + type);
        };
    }

    private static List<TerminalRuleSpec> parseRuleList(Object raw, String fieldName, int nextDepth) {
        if (!(raw instanceof Collection<?> col) || col.isEmpty()) {
            throw new IllegalArgumentException(fieldName + " must be a non-empty array");
        }
        List<TerminalRuleSpec> out = new ArrayList<>(col.size());
        for (Object item : col) {
            out.add(fromMap(SpecParsers.requireObjectMap(item, fieldName + "[]"), nextDepth));
        }
        return out;
    }
}
