package io.webvisitor.traversal.model;

import java.util.Arrays;
import java.util.Locale;

/**
 * Behavior when rendering URL/body/header templates encounters an unresolved {@code {var}} placeholder.
 */
public enum UnresolvedPlaceholderPolicy {
    EMPTY_STRING("EMPTY_STRING"),
    SKIP_TASK("SKIP_TASK"),
    FAIL_TASK("FAIL_TASK");

    private final String wireValue;

    UnresolvedPlaceholderPolicy(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public static UnresolvedPlaceholderPolicy fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("unresolved_placeholder_policy must not be blank");
        }
        String upper = raw.toUpperCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(v -> v.wireValue.equals(upper))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Unsupported unresolved_placeholder_policy: " + raw
                ));
    }
}
