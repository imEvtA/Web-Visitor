package io.webvisitor.traversal.condition;

import com.google.re2j.Pattern;
import io.webvisitor.traversal.model.SpecParsers;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Unified serializable predicate AST shared across combinators, {@code VisitGuard}, {@code TerminalRule}, and {@code prune_when}.
 */
public sealed interface Condition
        permits Condition.Comparison, Condition.All, Condition.Any, Condition.Not {

    Set<String> VALID_PREFIXES = Set.of("transition", "frame", "shared", "item", "meta");
    Set<String> META_FIELDS = Set.of("depth", "url", "host", "path", "httpStatus", "attempt");

    Map<String, Object> toMap();

    record Comparison(
            String path,
            ConditionOperator op,
            Object value,
            Pattern compiledRegex
    ) implements Condition {

        public Comparison(String path, ConditionOperator op, Object value) {
            this(path, op, value, op == ConditionOperator.REGEX ? compileRegexValue(value) : null);
        }

        public Comparison {
            validatePath(path);
            Objects.requireNonNull(op, "condition.op must not be null");
            if (!op.requiresValue()) {
                if (value != null) {
                    throw new IllegalArgumentException(
                            "Condition operator '" + op.wireValue() + "' must not specify a value"
                    );
                }
            } else if (value == null && op != ConditionOperator.EQ && op != ConditionOperator.NE) {
                throw new IllegalArgumentException("Condition operator '" + op.wireValue() + "' requires a non-null value");
            }
            if (op == ConditionOperator.IN || op == ConditionOperator.NOT_IN) {
                if (!(value instanceof Collection<?> col)) {
                    throw new IllegalArgumentException(
                            "Condition operator '" + op.wireValue() + "' requires a list/collection value"
                    );
                }
                value = Collections.unmodifiableList(new ArrayList<>(col));
            }
            if ((op == ConditionOperator.STARTS_WITH || op == ConditionOperator.ENDS_WITH)
                    && !(value instanceof String)) {
                throw new IllegalArgumentException(
                        "Condition operator '" + op.wireValue() + "' requires a string value"
                );
            }
            if (op == ConditionOperator.GT || op == ConditionOperator.GTE
                    || op == ConditionOperator.LT || op == ConditionOperator.LTE) {
                if (value instanceof Number n) {
                    requireFiniteNumber(n, op);
                } else if (!(value instanceof String)) {
                    throw new IllegalArgumentException(
                            "Condition operator '" + op.wireValue() + "' requires a finite number or string value"
                    );
                }
            }
            if ((op == ConditionOperator.EQ || op == ConditionOperator.NE) && value instanceof Number n) {
                requireFiniteNumber(n, op);
            }
            if (op == ConditionOperator.REGEX) {
                String patternStr = SpecParsers.requireNonBlankString(value, "condition.value (regex)");
                if (compiledRegex == null) {
                    compiledRegex = SpecParsers.compilePattern(patternStr, "condition.value (regex)");
                } else {
                    if (patternStr.length() > SpecParsers.MAX_REGEX_LENGTH) {
                        throw new IllegalArgumentException(
                                "condition.value (regex) exceeds max regex length ("
                                        + SpecParsers.MAX_REGEX_LENGTH + "): " + patternStr.length()
                        );
                    }
                    if (!compiledRegex.pattern().equals(patternStr)) {
                        throw new IllegalArgumentException("compiledRegex pattern does not match condition.value");
                    }
                }
            } else if (compiledRegex != null) {
                throw new IllegalArgumentException(
                        "compiledRegex must be null for non-REGEX operator '" + op.wireValue() + "'"
                );
            }
        }

        private static void requireFiniteNumber(Number number, ConditionOperator op) {
            if ((number instanceof Double d && !Double.isFinite(d))
                    || (number instanceof Float f && !Float.isFinite(f))) {
                throw new IllegalArgumentException(
                        "Condition operator '" + op.wireValue() + "' requires a finite number, got: " + number
                );
            }
        }

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("path", path);
            out.put("op", op.wireValue());
            if (op.requiresValue()) {
                out.put("value", value);
            }
            return SpecParsers.copyStringMapAllowNullValues(out, "condition");
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Comparison other)) {
                return false;
            }
            return Objects.equals(path, other.path)
                    && op == other.op
                    && Objects.equals(value, other.value);
        }

        @Override
        public int hashCode() {
            return Objects.hash(path, op, value);
        }

        private static Pattern compileRegexValue(Object raw) {
            String pattern = SpecParsers.requireNonBlankString(raw, "condition.value (regex)");
            return SpecParsers.compilePattern(pattern, "condition.value (regex)");
        }
    }

    record All(List<Condition> conditions) implements Condition {
        public All {
            conditions = copyNonNullConditions(conditions, "all");
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("all", conditions.stream().map(Condition::toMap).toList());
        }
    }

    record Any(List<Condition> conditions) implements Condition {
        public Any {
            conditions = copyNonNullConditions(conditions, "any");
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("any", conditions.stream().map(Condition::toMap).toList());
        }
    }

    record Not(Condition condition) implements Condition {
        public Not {
            Objects.requireNonNull(condition, "Condition 'not' must wrap a non-null condition");
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("not", condition.toMap());
        }
    }

    static void validatePath(String path) {
        SpecParsers.requireNonBlankString(path, "condition.path");
        int dot = path.indexOf('.');
        String prefix = dot >= 0 ? path.substring(0, dot) : path;
        if (!VALID_PREFIXES.contains(prefix)) {
            throw new IllegalArgumentException(
                    "condition.path must start with one of " + VALID_PREFIXES + ", got: " + path
            );
        }
        if (dot < 0) {
            if (!"item".equals(prefix)) {
                throw new IllegalArgumentException("condition.path requires a field after '" + prefix + ".', got: " + path);
            }
            return;
        }
        String remainder = path.substring(dot + 1);
        if (remainder.isBlank()) {
            throw new IllegalArgumentException("condition.path requires a non-blank field after '" + prefix + ".', got: " + path);
        }
        String[] segments = remainder.split("\\.", -1);
        for (String seg : segments) {
            if (seg.isEmpty() || !seg.equals(seg.trim())) {
                throw new IllegalArgumentException("Malformed dot-path in condition.path: " + path);
            }
        }
        if ("meta".equals(prefix) && !META_FIELDS.contains(remainder)) {
            throw new IllegalArgumentException(
                    "Unsupported meta field in condition.path: " + path + " (allowed: " + META_FIELDS + ")"
            );
        }
    }

    static Condition fromMap(Map<String, Object> map) {
        return fromMap(map, 0);
    }

    private static Condition fromMap(Map<String, Object> map, int depth) {
        SpecParsers.checkAstDepth(depth, "condition");
        if (map == null || map.isEmpty()) {
            throw new IllegalArgumentException("condition must be a non-empty object");
        }
        if (map.containsKey("all")) {
            SpecParsers.rejectUnknownKeys(map, Set.of("all"), "condition(all)");
            return new All(parseConditionList(map.get("all"), "condition.all", depth + 1));
        }
        if (map.containsKey("any")) {
            SpecParsers.rejectUnknownKeys(map, Set.of("any"), "condition(any)");
            return new Any(parseConditionList(map.get("any"), "condition.any", depth + 1));
        }
        if (map.containsKey("not")) {
            SpecParsers.rejectUnknownKeys(map, Set.of("not"), "condition(not)");
            Map<String, Object> inner = SpecParsers.requireObjectMap(map.get("not"), "condition.not");
            return new Not(fromMap(inner, depth + 1));
        }

        SpecParsers.rejectUnknownKeys(map, Set.of("path", "op", "value"), "condition(comparison)");
        String path = SpecParsers.requireNonBlankString(map.get("path"), "condition.path");
        ConditionOperator op = ConditionOperator.fromWire(
                SpecParsers.requireNonBlankString(map.get("op"), "condition.op")
        );
        if (!op.requiresValue() && map.containsKey("value")) {
            throw new IllegalArgumentException("condition.value is not allowed for operator '" + op.wireValue() + "'");
        }
        if (op.requiresValue() && !map.containsKey("value")) {
            throw new IllegalArgumentException("condition.value is required for operator '" + op.wireValue() + "'");
        }
        return new Comparison(path, op, map.get("value"));
    }

    private static List<Condition> parseConditionList(Object raw, String fieldName, int nextDepth) {
        if (!(raw instanceof Collection<?> col) || col.isEmpty()) {
            throw new IllegalArgumentException(fieldName + " must be a non-empty array");
        }
        List<Condition> out = new ArrayList<>(col.size());
        for (Object item : col) {
            out.add(fromMap(SpecParsers.requireObjectMap(item, fieldName + "[]"), nextDepth));
        }
        return out;
    }

    private static List<Condition> copyNonNullConditions(List<Condition> conditions, String name) {
        if (conditions == null || conditions.isEmpty()) {
            throw new IllegalArgumentException("Condition '" + name + "' must contain at least one condition");
        }
        List<Condition> copy = new ArrayList<>(conditions.size());
        for (Condition c : conditions) {
            if (c == null) {
                throw new IllegalArgumentException("Condition '" + name + "' must not contain null elements");
            }
            copy.add(c);
        }
        return Collections.unmodifiableList(copy);
    }
}
