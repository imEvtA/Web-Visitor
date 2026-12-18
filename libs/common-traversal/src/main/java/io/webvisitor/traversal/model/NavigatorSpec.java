package io.webvisitor.traversal.model;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Custom GraalJS traversal navigator attachment ({@code script_body} + {@code REPLACE | APPEND} mode).
 */
public record NavigatorSpec(
        String scriptBody,
        NavigatorMode mode
) {

    private static final Set<String> ALLOWED_KEYS = Set.of("script_body", "mode");

    public NavigatorSpec {
        SpecParsers.requireScriptBody(scriptBody, "navigator.script_body");
        Objects.requireNonNull(mode, "navigator.mode must not be null");
    }

    public static NavigatorSpec replace(String scriptBody) {
        return new NavigatorSpec(scriptBody, NavigatorMode.REPLACE);
    }

    public static NavigatorSpec append(String scriptBody) {
        return new NavigatorSpec(scriptBody, NavigatorMode.APPEND);
    }

    public static NavigatorSpec fromMap(Map<String, Object> map) {
        if (map == null) {
            throw new IllegalArgumentException("navigator must be an object");
        }
        SpecParsers.rejectUnknownKeys(map, ALLOWED_KEYS, "navigator");
        String scriptBody = SpecParsers.requireScriptBody(map.get("script_body"), "navigator.script_body");
        String rawMode = SpecParsers.optionalNonBlankString(map, "mode", "navigator.mode");
        NavigatorMode mode = rawMode != null ? NavigatorMode.fromWire(rawMode) : NavigatorMode.REPLACE;
        return new NavigatorSpec(scriptBody, mode);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("script_body", scriptBody);
        out.put("mode", mode.wireValue());
        return Map.copyOf(out);
    }
}
