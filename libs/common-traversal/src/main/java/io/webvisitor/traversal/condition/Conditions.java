package io.webvisitor.traversal.condition;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * Fluent static factory DSL for constructing Stage 1.5 {@link Condition} predicates.
 */
public final class Conditions {

    private Conditions() {
    }

    public static Condition eq(String path, Object value) {
        return new Condition.Comparison(path, ConditionOperator.EQ, value);
    }

    public static Condition ne(String path, Object value) {
        return new Condition.Comparison(path, ConditionOperator.NE, value);
    }

    public static Condition gt(String path, Object value) {
        return new Condition.Comparison(path, ConditionOperator.GT, value);
    }

    public static Condition gte(String path, Object value) {
        return new Condition.Comparison(path, ConditionOperator.GTE, value);
    }

    public static Condition lt(String path, Object value) {
        return new Condition.Comparison(path, ConditionOperator.LT, value);
    }

    public static Condition lte(String path, Object value) {
        return new Condition.Comparison(path, ConditionOperator.LTE, value);
    }

    public static Condition in(String path, Collection<?> values) {
        if (values == null) {
            throw new IllegalArgumentException("values for 'in' condition must not be null");
        }
        return new Condition.Comparison(path, ConditionOperator.IN, Collections.unmodifiableList(new ArrayList<>(values)));
    }

    public static Condition notIn(String path, Collection<?> values) {
        if (values == null) {
            throw new IllegalArgumentException("values for 'not_in' condition must not be null");
        }
        return new Condition.Comparison(path, ConditionOperator.NOT_IN, Collections.unmodifiableList(new ArrayList<>(values)));
    }

    public static Condition contains(String path, Object needle) {
        return new Condition.Comparison(path, ConditionOperator.CONTAINS, needle);
    }

    public static Condition startsWith(String path, String prefix) {
        return new Condition.Comparison(path, ConditionOperator.STARTS_WITH, prefix);
    }

    public static Condition endsWith(String path, String suffix) {
        return new Condition.Comparison(path, ConditionOperator.ENDS_WITH, suffix);
    }

    public static Condition regex(String path, String pattern) {
        return new Condition.Comparison(path, ConditionOperator.REGEX, pattern);
    }

    public static Condition exists(String path) {
        return new Condition.Comparison(path, ConditionOperator.EXISTS, null);
    }

    public static Condition notExists(String path) {
        return new Condition.Comparison(path, ConditionOperator.NOT_EXISTS, null);
    }

    public static Condition isEmpty(String path) {
        return new Condition.Comparison(path, ConditionOperator.IS_EMPTY, null);
    }

    public static Condition notEmpty(String path) {
        return new Condition.Comparison(path, ConditionOperator.NOT_EMPTY, null);
    }

    public static Condition all(Condition... conditions) {
        return new Condition.All(copyConditions(conditions, "all"));
    }

    public static Condition any(Condition... conditions) {
        return new Condition.Any(copyConditions(conditions, "any"));
    }

    public static Condition not(Condition condition) {
        return new Condition.Not(condition);
    }

    private static List<Condition> copyConditions(Condition[] conditions, String name) {
        if (conditions == null || conditions.length == 0) {
            throw new IllegalArgumentException("Condition '" + name + "' must contain at least one condition");
        }
        List<Condition> copy = new ArrayList<>(conditions.length);
        for (Condition c : conditions) {
            if (c == null) {
                throw new IllegalArgumentException("Condition '" + name + "' must not contain null elements");
            }
            copy.add(c);
        }
        return Collections.unmodifiableList(copy);
    }
}
