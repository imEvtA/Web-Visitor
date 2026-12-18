package io.webvisitor.fetcher.traversal.application;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Canonicalizes HTTP/HTTPS URIs and computes collision-free request hashes for {@code PER_REQUEST} visited policy
 * and dedup keys per {@code docs/stage1_5-traversal.md} §3.4.
 */
public final class UrlCanonicalizer {

    private UrlCanonicalizer() {
    }

    public static URI canonicalize(URI raw, Set<String> ignoredQueryParams) {
        if (raw == null) {
            throw new IllegalArgumentException("URI must not be null");
        }
        String scheme = raw.getScheme() != null ? raw.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return raw;
        }
        String rawHost = raw.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw new IllegalArgumentException("URI must include a host: " + raw);
        }
        String host = rawHost.toLowerCase(Locale.ROOT);
        int port = raw.getPort();
        if (("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443)) {
            port = -1;
        }
        String path = normalizePath(raw.getRawPath());
        String query = canonicalizeQuery(raw.getRawQuery(), ignoredQueryParams);

        StringBuilder out = new StringBuilder();
        out.append(scheme).append("://").append(host);
        if (port > 0) {
            out.append(':').append(port);
        }
        out.append(path);
        if (query != null && !query.isEmpty()) {
            out.append('?').append(query);
        }
        return URI.create(out.toString());
    }

    public static String requestHash(String method, String canonicalUrl, String renderedBody) {
        String normMethod = method != null ? method.trim().toUpperCase(Locale.ROOT) : "GET";
        String normUrl = canonicalUrl != null ? canonicalUrl : "";
        String normBody = renderedBody != null ? renderedBody : "";
        String material = normMethod + "\0" + normUrl + "\0" + normBody;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public static boolean isIgnoredParam(String paramName, Set<String> ignoredQueryParams) {
        if (ignoredQueryParams == null || ignoredQueryParams.isEmpty() || paramName == null) {
            return false;
        }
        for (String pattern : ignoredQueryParams) {
            if (pattern == null || pattern.isEmpty()) {
                continue;
            }
            if (pattern.endsWith("*")) {
                String prefix = pattern.substring(0, pattern.length() - 1);
                if (paramName.startsWith(prefix)) {
                    return true;
                }
            } else if (paramName.equals(pattern)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        URI dummy = URI.create("http://example.invalid" + (rawPath.startsWith("/") ? rawPath : "/" + rawPath)).normalize();
        String norm = dummy.getRawPath();
        return (norm == null || norm.isEmpty()) ? "/" : norm;
    }

    private static String canonicalizeQuery(String rawQuery, Set<String> ignoredQueryParams) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        List<String[]> pairs = new ArrayList<>();
        for (String token : rawQuery.split("&")) {
            if (token.isEmpty()) {
                continue;
            }
            int eq = token.indexOf('=');
            String key;
            String val;
            if (eq < 0) {
                key = URLDecoder.decode(token, StandardCharsets.UTF_8);
                val = "";
            } else {
                key = URLDecoder.decode(token.substring(0, eq), StandardCharsets.UTF_8);
                val = URLDecoder.decode(token.substring(eq + 1), StandardCharsets.UTF_8);
            }
            if (isIgnoredParam(key, ignoredQueryParams)) {
                continue;
            }
            pairs.add(new String[]{key, val});
        }
        if (pairs.isEmpty()) {
            return null;
        }
        pairs.sort(Comparator.<String[], String>comparing(p -> p[0]).thenComparing(p -> p[1]));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.size(); i++) {
            if (i > 0) {
                sb.append('&');
            }
            String[] p = pairs.get(i);
            sb.append(URLEncoder.encode(p[0], StandardCharsets.UTF_8));
            sb.append('=');
            sb.append(URLEncoder.encode(p[1], StandardCharsets.UTF_8));
        }
        return sb.toString();
    }
}
