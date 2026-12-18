package io.webvisitor.traversal.model;

import java.util.Arrays;
import java.util.Locale;

/**
 * Three-color visited tracking granularity within a run.
 */
public enum VisitedPolicy {
    PER_NODE("PER_NODE"),
    PER_REQUEST("PER_REQUEST");

    private final String wireValue;

    VisitedPolicy(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public static VisitedPolicy fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("visited_policy must not be blank");
        }
        String upper = raw.toUpperCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(v -> v.wireValue.equals(upper))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported visited_policy: " + raw));
    }
}
