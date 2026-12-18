package io.webvisitor.traversal.model;

import java.util.Arrays;
import java.util.Locale;

/**
 * Queue scheduling discipline backed by {@code ZSET} {@code ZPOPMAX}.
 */
public enum FrontierMode {
    PRIORITY("PRIORITY"),
    BFS("BFS"),
    DFS("DFS");

    private final String wireValue;

    FrontierMode(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public static FrontierMode fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("frontier_mode must not be blank");
        }
        String upper = raw.toUpperCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(v -> v.wireValue.equals(upper))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported frontier_mode: " + raw));
    }
}
