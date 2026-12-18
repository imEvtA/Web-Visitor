package io.webvisitor.fetcher.traversal.application;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders {@code {placeholder}} URL templates safely for HTTP requests,
 * replacing missing or null keys with an empty string so optional query parameters never break URI parsing.
 */
public final class UrlTemplateRenderer {

    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{([a-zA-Z0-9_.-]+)\\}");

    private UrlTemplateRenderer() {
    }

    public static String render(String urlTemplate, Map<String, Object> context) {
        if (urlTemplate == null) {
            return null;
        }
        Map<String, Object> safeContext = context != null ? context : Map.of();
        int queryStart = urlTemplate.indexOf('?');
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(urlTemplate);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            Object val = safeContext.get(key);
            boolean inQuery = queryStart >= 0 && matcher.start() > queryStart;
            String replacement = encodeValue(val, inQuery);
            if (!inQuery && (".".equals(replacement) || "..".equals(replacement))) {
                throw new IllegalArgumentException("Path traversal segment not allowed in URL template");
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        String rendered = sb.toString();
        validateNoPathTraversalSegments(rendered);
        return rendered;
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
