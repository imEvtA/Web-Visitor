package io.webvisitor.traversal.model;

import java.util.Arrays;
import java.util.Locale;

/**
 * Sort direction for {@code FAN_OUT} child ordering before slicing.
 */
public enum SortOrder {
    ASC("ASC"),
    DESC("DESC");

    private final String wireValue;

    SortOrder(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public static SortOrder fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("sort_order must not be blank");
        }
        String upper = raw.toUpperCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(v -> v.wireValue.equals(upper))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported sort_order: " + raw));
    }
}
