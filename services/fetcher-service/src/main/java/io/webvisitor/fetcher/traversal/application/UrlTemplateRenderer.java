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
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(urlTemplate);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            Object val = safeContext.get(key);
            String replacement = val != null
                    ? URLEncoder.encode(String.valueOf(val), StandardCharsets.UTF_8)
                    : "";
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
}
