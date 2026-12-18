package io.webvisitor.traversal.model;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Shared fail-fast parsing and normalization helpers for Stage 1.5 traversal specifications.
 */
public final class SpecParsers {

    public static final Pattern SAFE_IDENTIFIER_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");
    public static final int MAX_REGEX_LENGTH = 512;
    public static final int MAX_AST_DEPTH = 16;
    public static final int MAX_SCRIPT_BODY_LENGTH = 65_536;
    public static final Set<String> ALLOWED_HTTP_METHODS = Set.of(
            "GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"
    );

    private SpecParsers() {
    }

    public static String requireIdentifier(Object raw, String fieldName) {
        String id = requireNonBlankString(raw, fieldName);
        if (!SAFE_IDENTIFIER_PATTERN.matcher(id).matches()) {
            throw new IllegalArgumentException(
                    fieldName + " must match " + SAFE_IDENTIFIER_PATTERN.pattern() + ", got: " + id
            );
        }
        return id;
    }

    public static String requireNonBlankString(Object raw, String fieldName) {
        if (!(raw instanceof String str) || str.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must be a non-blank string, got: " + raw);
        }
        return str;
    }

    public static String optionalNonBlankString(Map<?, ?> map, String key, String fieldName) {
        Object raw = map.get(key);
        if (raw == null) {
            return null;
        }
        return requireNonBlankString(raw, fieldName);
    }

    public static boolean optionalBoolean(Map<?, ?> map, String key, boolean defaultValue, String fieldName) {
        Object raw = map.get(key);
        if (raw == null) {
            return defaultValue;
        }
        if (!(raw instanceof Boolean b)) {
            throw new IllegalArgumentException(fieldName + " must be a boolean, got: " + raw);
        }
        return b;
    }

    public static Long optionalLong(Map<?, ?> map, String key, String fieldName) {
        Object raw = map.get(key);
        if (raw == null) {
            return null;
        }
        return requireLong(raw, fieldName);
    }

    public static long requireLong(Object raw, String fieldName) {
        return switch (raw) {
            case Byte b -> b.longValue();
            case Short s -> s.longValue();
            case Integer i -> i.longValue();
            case Long l -> l;
            case BigInteger bi -> {
                try {
                    yield bi.longValueExact();
                } catch (ArithmeticException ex) {
                    throw new IllegalArgumentException(fieldName + " is out of long range: " + raw, ex);
                }
            }
            default -> throw new IllegalArgumentException(fieldName + " must be an integer, got: " + raw);
        };
    }

    public static int requireIntInRange(Object raw, int min, int max, String fieldName) {
        long val = requireLong(raw, fieldName);
        if (val < min || val > max) {
            throw new IllegalArgumentException(
                    fieldName + " must be in [" + min + ", " + max + "], got: " + val
            );
        }
        return (int) val;
    }

    public static Integer optionalIntInRange(Map<?, ?> map, String key, int min, int max, String fieldName) {
        Object raw = map.get(key);
        if (raw == null) {
            return null;
        }
        return requireIntInRange(raw, min, max, fieldName);
    }

    public static double requireFiniteDouble(Object raw, String fieldName) {
        if (!(raw instanceof Number n) || !Double.isFinite(n.doubleValue())) {
            throw new IllegalArgumentException(fieldName + " must be a finite number, got: " + raw);
        }
        return n.doubleValue();
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> requireObjectMap(Object raw, String fieldName) {
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(fieldName + " must be an object, got: " + raw);
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key) || key.isBlank()) {
                throw new IllegalArgumentException(fieldName + " contains non-string or blank key: " + entry.getKey());
            }
            copy.put(key, entry.getValue());
        }
        return Collections.unmodifiableMap(copy);
    }

    public static Map<String, Object> copyStringMapAllowNullValues(Map<String, Object> source, String fieldName) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            String key = requireNonBlankString(entry.getKey(), fieldName + ".<key>");
            copy.put(key, entry.getValue());
        }
        return Collections.unmodifiableMap(copy);
    }

    public static Map<String, String> copyNonBlankStringMap(Map<String, String> source, String fieldName) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String key = requireNonBlankString(entry.getKey(), fieldName + ".<key>");
            String value = requireNonBlankString(entry.getValue(), fieldName + "." + key);
            copy.put(key, value);
        }
        return Collections.unmodifiableMap(copy);
    }

    public static Map<String, String> copyHeaderMap(Map<String, String> source, String fieldName) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String key = requireNonBlankString(entry.getKey(), fieldName + ".<key>");
            requireNoCrlf(key, fieldName + ".<key>");
            String value = requireNonBlankString(entry.getValue(), fieldName + "." + key);
            requireNoCrlf(value, fieldName + "." + key);
            copy.put(key, value);
        }
        return Collections.unmodifiableMap(copy);
    }

    public static Map<String, Object> optionalObjectMap(Map<?, ?> map, String key, String fieldName) {
        Object raw = map.get(key);
        if (raw == null) {
            return Map.of();
        }
        return requireObjectMap(raw, fieldName);
    }

    public static List<String> optionalStringList(Map<?, ?> map, String key, String fieldName) {
        Object raw = map.get(key);
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof Collection<?> col)) {
            throw new IllegalArgumentException(fieldName + " must be an array, got: " + raw);
        }
        List<String> out = new ArrayList<>(col.size());
        for (Object item : col) {
            out.add(requireNonBlankString(item, fieldName + "[]"));
        }
        return List.copyOf(out);
    }

    public static Set<String> optionalStringSet(Map<?, ?> map, String key, String fieldName) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(optionalStringList(map, key, fieldName)));
    }

    public static com.google.re2j.Pattern compilePattern(String regex, String fieldName) {
        requireNonBlankString(regex, fieldName);
        if (regex.length() > MAX_REGEX_LENGTH) {
            throw new IllegalArgumentException(
                    fieldName + " exceeds max regex length (" + MAX_REGEX_LENGTH + "): " + regex.length()
            );
        }
        try {
            return com.google.re2j.Pattern.compile(regex);
        } catch (com.google.re2j.PatternSyntaxException ex) {
            throw new IllegalArgumentException("Invalid regex for " + fieldName + ": " + ex.getMessage(), ex);
        } catch (StackOverflowError err) {
            throw new IllegalArgumentException("Regex nesting too deep for " + fieldName, err);
        }
    }

    public static String requireHttpMethod(Object raw, String fieldName) {
        String method = requireNonBlankString(raw, fieldName);
        requireNoCrlf(method, fieldName);
        String upper = method.toUpperCase(Locale.ROOT);
        if (!ALLOWED_HTTP_METHODS.contains(upper)) {
            throw new IllegalArgumentException(
                    fieldName + " must be one of " + ALLOWED_HTTP_METHODS + ", got: " + method
            );
        }
        return upper;
    }

    public static String requireNoCrlf(String value, String fieldName) {
        if (value == null) {
            throw new IllegalArgumentException(fieldName + " must not be null");
        }
        if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(fieldName + " must not contain CR, LF, or NUL characters");
        }
        return value;
    }

    public static String requireScriptBody(Object raw, String fieldName) {
        String script = requireNonBlankString(raw, fieldName);
        if (script.length() > MAX_SCRIPT_BODY_LENGTH) {
            throw new IllegalArgumentException(
                    fieldName + " exceeds max script length (" + MAX_SCRIPT_BODY_LENGTH + "): " + script.length()
            );
        }
        return script;
    }

    public static void checkAstDepth(int depth, String context) {
        if (depth > MAX_AST_DEPTH) {
            throw new IllegalArgumentException(
                    context + " exceeds max AST nesting depth (" + MAX_AST_DEPTH + "): " + depth
            );
        }
    }

    public static void rejectUnknownKeys(Map<?, ?> map, Set<String> allowedKeys, String context) {
        for (Object key : map.keySet()) {
            if (!(key instanceof String s) || !allowedKeys.contains(s)) {
                throw new IllegalArgumentException("Unknown field '" + key + "' in " + context);
            }
        }
    }
}
