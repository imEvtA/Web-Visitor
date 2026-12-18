package io.webvisitor.traversal.model;

import java.util.Arrays;
import java.util.Locale;

/**
 * Composition mode when a GraalJS {@code navigate(ctx, tools)} script is attached alongside combinators.
 */
public enum NavigatorMode {
    REPLACE("REPLACE"),
    APPEND("APPEND");

    private final String wireValue;

    NavigatorMode(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public static NavigatorMode fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("navigator.mode must not be blank");
        }
        String upper = raw.toUpperCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(v -> v.wireValue.equals(upper))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported navigator.mode: " + raw));
    }
}
