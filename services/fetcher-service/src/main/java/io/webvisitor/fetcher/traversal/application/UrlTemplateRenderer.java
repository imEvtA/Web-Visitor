package io.webvisitor.fetcher.traversal.application;

import io.webvisitor.traversal.model.UnresolvedPlaceholderPolicy;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders {@code {placeholder}} URL, header, and body templates safely for HTTP requests.
 * Supports URL-reference templates (leading placeholder such as {@code {href}}) resolved against {@code parentUri}
 * without percent-encoding {@code /} or {@code ?}, plus segment/query encoding and CRLF/traversal rejection.
 */
public final class UrlTemplateRenderer {

    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{([a-zA-Z0-9_.-]+)\\}");

    private UrlTemplateRenderer() {
    }

    public static String render(String urlTemplate, Map<String, Object> context) {
        return renderUrl(urlTemplate, context, null, UnresolvedPlaceholderPolicy.EMPTY_STRING)
                .orElse(null);
    }

    public static Optional<String> renderUrl(
            String urlTemplate,
            Map<String, Object> context,
            URI parentUri,
            UnresolvedPlaceholderPolicy policy
    ) {
        if (urlTemplate == null) {
            return Optional.empty();
        }
        UnresolvedPlaceholderPolicy effectivePolicy = policy != null ? policy : UnresolvedPlaceholderPolicy.EMPTY_STRING;
        Map<String, Object> safeContext = context != null ? context : Map.of();

        // URL-reference template: whole URL is a placeholder (e.g. "{href}") or starts with "{baseUrl}/..."
        Matcher fullMatch = PLACEHOLDER_PATTERN.matcher(urlTemplate);
        if (fullMatch.matches()) {
            String key = fullMatch.group(1);
            Object val = resolvePath(safeContext, key);
            if (val == null || String.valueOf(val).isBlank()) {
                return handleUnresolved(effectivePolicy, "URL reference placeholder '{" + key + "}' is missing");
            }
            String rawRef = String.valueOf(val).trim();
            rejectCrlf(rawRef, "URL");
            URI resolved = parentUri != null ? parentUri.resolve(rawRef).normalize() : URI.create(rawRef).normalize();
            String rendered = resolved.toString();
            validateNoPathTraversalSegments(rendered);
            return Optional.of(rendered);
        }

        int queryStart = urlTemplate.indexOf('?');
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(urlTemplate);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            Object val = resolvePath(safeContext, key);
            boolean isLeadingPrefix = matcher.start() == 0 && !urlTemplate.contains("://");
            if (val == null) {
                if (effectivePolicy == UnresolvedPlaceholderPolicy.SKIP_TASK) {
                    return Optional.empty();
                }
                if (effectivePolicy == UnresolvedPlaceholderPolicy.FAIL_TASK) {
                    throw new IllegalArgumentException("Missing required placeholder '{" + key + "}' in template: " + urlTemplate);
                }
            }
            if (isLeadingPrefix && val != null) {
                String rawPrefix = String.valueOf(val).trim();
                rejectCrlf(rawPrefix, "URL prefix");
                matcher.appendReplacement(sb, Matcher.quoteReplacement(rawPrefix));
                continue;
            }
            boolean inQuery = queryStart >= 0 && matcher.start() > queryStart;
            String replacement = encodeValue(val, inQuery);
            if (!inQuery && (".".equals(replacement) || "..".equals(replacement))) {
                throw new IllegalArgumentException("Path traversal segment not allowed in URL template");
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        String rendered = sb.toString();
        rejectCrlf(rendered, "URL");
        if (parentUri != null && !rendered.contains("://")) {
            rendered = parentUri.resolve(rendered).normalize().toString();
        }
        validateNoPathTraversalSegments(rendered);
        return Optional.of(rendered);
    }

    public static Optional<String> renderTemplate(
            String template,
            Map<String, Object> context,
            UnresolvedPlaceholderPolicy policy,
            boolean rejectCrlfChars
    ) {
        if (template == null) {
            return Optional.ofNullable(null);
        }
        UnresolvedPlaceholderPolicy effectivePolicy = policy != null ? policy : UnresolvedPlaceholderPolicy.EMPTY_STRING;
        Map<String, Object> safeContext = context != null ? context : Map.of();
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            Object val = resolvePath(safeContext, key);
            if (val == null) {
                if (effectivePolicy == UnresolvedPlaceholderPolicy.SKIP_TASK) {
                    return Optional.empty();
                }
                if (effectivePolicy == UnresolvedPlaceholderPolicy.FAIL_TASK) {
                    throw new IllegalArgumentException("Missing required placeholder '{" + key + "}' in template");
                }
            }
            String replacement = val == null ? "" : String.valueOf(val);
            if (rejectCrlfChars) {
                rejectCrlf(replacement, "Header value");
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        String rendered = sb.toString();
        if (rejectCrlfChars) {
            rejectCrlf(rendered, "Header value");
        }
        return Optional.of(rendered);
    }

    public static Optional<Map<String, String>> renderHeaders(
            Map<String, String> headerTemplates,
            Map<String, Object> context,
            UnresolvedPlaceholderPolicy policy
    ) {
        if (headerTemplates == null || headerTemplates.isEmpty()) {
            return Optional.of(Map.of());
        }
        Map<String, String> rendered = new LinkedHashMap<>(headerTemplates.size());
        for (Map.Entry<String, String> entry : headerTemplates.entrySet()) {
            rejectCrlf(entry.getKey(), "Header name");
            Optional<String> valOpt = renderTemplate(entry.getValue(), context, policy, true);
            if (valOpt.isEmpty()) {
                return Optional.empty();
            }
            rendered.put(entry.getKey(), valOpt.get());
        }
        return Optional.of(Map.copyOf(rendered));
    }

    public static void rejectCrlf(String value, String label) {
        if (value != null && (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0)) {
            throw new IllegalArgumentException(label + " must not contain CR/LF characters");
        }
    }

    private static Optional<String> handleUnresolved(UnresolvedPlaceholderPolicy policy, String message) {
        return switch (policy) {
            case SKIP_TASK -> Optional.empty();
            case FAIL_TASK -> throw new IllegalArgumentException(message);
            case EMPTY_STRING -> Optional.of("");
        };
    }

    @SuppressWarnings("unchecked")
    static Object resolvePath(Map<String, Object> context, String path) {
        if (context.containsKey(path)) {
            return context.get(path);
        }
        if (path.indexOf('.') < 0) {
            return null;
        }
        String[] segments = path.split("\\.");
        Object current = context;
        for (String segment : segments) {
            if (current instanceof Map<?, ?> map) {
                current = ((Map<String, Object>) map).get(segment);
            } else {
                return null;
            }
            if (current == null) {
                return null;
            }
        }
        return current;
    }

    private static void validateNoPathTraversalSegments(String url) {
        int queryStart = url.indexOf('?');
        int fragmentStart = url.indexOf('#');
        int endOfPath = url.length();
        if (queryStart >= 0) {
            endOfPath = Math.min(endOfPath, queryStart);
        }
        if (fragmentStart >= 0) {
            endOfPath = Math.min(endOfPath, fragmentStart);
        }
        int schemeIdx = url.indexOf("://");
        int pathStart;
        if (schemeIdx >= 0 && schemeIdx < endOfPath) {
            pathStart = url.indexOf('/', schemeIdx + 3);
            if (pathStart < 0 || pathStart >= endOfPath) {
                return;
            }
        } else {
            pathStart = 0;
        }
        String path = url.substring(pathStart, endOfPath);
        for (String segment : path.split("/")) {
            if (".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("Path traversal segment not allowed in URL template");
            }
        }
    }

    private static String encodeValue(Object val, boolean inQuery) {
        if (val == null) {
            return "";
        }
        String encoded = URLEncoder.encode(String.valueOf(val), StandardCharsets.UTF_8);
        return inQuery ? encoded : encoded.replace("+", "%20");
    }
}
