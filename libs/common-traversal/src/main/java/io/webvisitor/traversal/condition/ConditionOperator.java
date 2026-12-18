package io.webvisitor.traversal.condition;

import java.util.Arrays;
import java.util.Locale;

/**
 * Supported comparison operators in Stage 1.5 {@link Condition} expressions.
 */
public enum ConditionOperator {
    EQ("eq", true),
    NE("ne", true),
    GT("gt", true),
    GTE("gte", true),
    LT("lt", true),
    LTE("lte", true),
    IN("in", true),
    NOT_IN("not_in", true),
    CONTAINS("contains", true),
    STARTS_WITH("starts_with", true),
    ENDS_WITH("ends_with", true),
    REGEX("regex", true),
    EXISTS("exists", false),
    NOT_EXISTS("not_exists", false),
    IS_EMPTY("is_empty", false),
    NOT_EMPTY("not_empty", false);

    private final String wireValue;
    private final boolean requiresValue;

    ConditionOperator(String wireValue, boolean requiresValue) {
        this.wireValue = wireValue;
        this.requiresValue = requiresValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public boolean requiresValue() {
        return requiresValue;
    }

    public static ConditionOperator fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("condition operator must not be blank");
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(op -> op.wireValue.equals(lower))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported condition operator: " + raw));
    }
}
