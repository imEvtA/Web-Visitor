package io.webvisitor.traversal.guard;

import com.google.re2j.Pattern;
import io.webvisitor.traversal.condition.Condition;
import io.webvisitor.traversal.model.SpecParsers;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Serializable {@code VisitGuard} AST covering scope/SSRF, address/spider-trap, response, and JS/named comparators.
 */
public sealed interface VisitGuardSpec
        permits VisitGuardSpec.OriginScope,
        VisitGuardSpec.EndpointAddress,
        VisitGuardSpec.PageCharacteristics,
        VisitGuardSpec.CustomJs,
        VisitGuardSpec.NamedRef,
        VisitGuardSpec.AllOf,
        VisitGuardSpec.AnyOf,
        VisitGuardSpec.Not {

    Set<String> DEFAULT_SCHEMES = Set.of("http", "https");

    Map<String, Object> toMap();

    record OriginScope(
            boolean sameOriginAsRoot,
            Set<String> allowedHosts,
            boolean allowSubdomains,
            Set<String> allowedSchemes,
            boolean blockPrivateNetworks,
            boolean validateRedirects
    ) implements VisitGuardSpec {

        private static final Set<String> ALLOWED_KEYS = Set.of(
                "type", "same_origin_as_root", "allowed_hosts", "allow_subdomains",
                "allowed_schemes", "block_private_networks", "validate_redirects"
        );
        private static final java.util.regex.Pattern RFC_HOSTNAME_PATTERN = java.util.regex.Pattern.compile(
                "^(?=.{1,253}$)(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)(?:\\.(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?))*$"
        );
        private static final java.util.regex.Pattern IPV4_PATTERN = java.util.regex.Pattern.compile(
                "^\\d{1,3}(?:\\.\\d{1,3}){3}$"
        );

        public OriginScope {
            allowedHosts = copyValidatedHosts(allowedHosts);
            if (allowedSchemes == null) {
                allowedSchemes = DEFAULT_SCHEMES;
            } else if (allowedSchemes.isEmpty()) {
                throw new IllegalArgumentException("guard.allowed_schemes must not be empty");
            } else {
                allowedSchemes = copyValidatedSchemes(allowedSchemes);
            }
            if (!sameOriginAsRoot && allowedHosts.isEmpty()) {
                throw new IllegalArgumentException(
                        "origin_scope guard requires same_origin_as_root=true or non-empty allowed_hosts"
                );
            }
        }

        private static Set<String> copyValidatedHosts(Set<String> hosts) {
            if (hosts == null || hosts.isEmpty()) {
                return Set.of();
            }
            Set<String> out = new LinkedHashSet<>(hosts.size());
            for (String host : hosts) {
                out.add(validateHost(host));
            }
            return Collections.unmodifiableSet(out);
        }

        private static Set<String> copyValidatedSchemes(Set<String> schemes) {
            Set<String> out = new LinkedHashSet<>(schemes.size());
            for (String scheme : schemes) {
                String nonBlank = SpecParsers.requireNonBlankString(scheme, "guard.allowed_schemes[]");
                if (!DEFAULT_SCHEMES.contains(nonBlank)) {
                    throw new IllegalArgumentException(
                            "guard.allowed_schemes only allows lowercase " + DEFAULT_SCHEMES + ", got: " + nonBlank
                    );
                }
                out.add(nonBlank);
            }
            return Collections.unmodifiableSet(out);
        }

        private static String validateHost(String raw) {
            String host = SpecParsers.requireNonBlankString(raw, "guard.allowed_hosts[]");
            if (!host.equals(host.trim())
                    || host.contains("://")
                    || host.contains("/")
                    || host.contains("?")
                    || host.contains("#")
                    || host.contains("@")
                    || host.contains("*")) {
                throw new IllegalArgumentException("Invalid host in guard.allowed_hosts: " + host);
            }
            if (host.startsWith("[") && host.endsWith("]")) {
                String inner = host.substring(1, host.length() - 1);
                if (inner.isEmpty() || inner.indexOf(':') < 0 || !isValidIpv6Literal(inner)) {
                    throw new IllegalArgumentException("Invalid IPv6 host in guard.allowed_hosts: " + host);
                }
                return host;
            }
            if (host.contains(":") || host.contains("[") || host.contains("]")) {
                throw new IllegalArgumentException(
                        "guard.allowed_hosts must not contain ports or unbracketed IPv6: " + host
                );
            }
            if (IPV4_PATTERN.matcher(host).matches()) {
                for (String octet : host.split("\\.")) {
                    int val = Integer.parseInt(octet);
                    if (val < 0 || val > 255) {
                        throw new IllegalArgumentException("Invalid IPv4 host in guard.allowed_hosts: " + host);
                    }
                }
                return host;
            }
            if (!RFC_HOSTNAME_PATTERN.matcher(host).matches()) {
                throw new IllegalArgumentException("Invalid RFC hostname in guard.allowed_hosts: " + host);
            }
            return host;
        }

        private static boolean isValidIpv6Literal(String inner) {
            try {
                URI uri = URI.create("http://[" + inner + "]/");
                return uri.getHost() != null && uri.getHost().equals("[" + inner + "]");
            } catch (IllegalArgumentException ex) {
                return false;
            }
        }

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", "origin_scope");
            out.put("same_origin_as_root", sameOriginAsRoot);
            if (!allowedHosts.isEmpty()) {
                out.put("allowed_hosts", List.copyOf(allowedHosts));
            }
            out.put("allow_subdomains", allowSubdomains);
            out.put("allowed_schemes", List.copyOf(allowedSchemes));
            out.put("block_private_networks", blockPrivateNetworks);
            out.put("validate_redirects", validateRedirects);
            return Map.copyOf(out);
        }
    }

    record EndpointAddress(
            List<String> allowedPathPrefixes,
            List<String> deniedPathPrefixes,
            String allowPathRegex,
            String denyPathRegex,
            Set<String> deniedExtensions,
            Set<String> deniedQueryParams,
            Integer maxQueryParams,
            Integer maxUrlLength,
            Pattern allowPathPattern,
            Pattern denyPathPattern
    ) implements VisitGuardSpec {

        private static final Set<String> ALLOWED_KEYS = Set.of(
                "type", "allowed_path_prefixes", "denied_path_prefixes", "allow_path_regex",
                "deny_path_regex", "denied_extensions", "denied_query_params",
                "max_query_params", "max_url_length"
        );

        public EndpointAddress(
                List<String> allowedPathPrefixes,
                List<String> deniedPathPrefixes,
                String allowPathRegex,
                String denyPathRegex,
                Set<String> deniedExtensions,
                Set<String> deniedQueryParams,
                Integer maxQueryParams,
                Integer maxUrlLength
        ) {
            this(
                    allowedPathPrefixes,
                    deniedPathPrefixes,
                    allowPathRegex,
                    denyPathRegex,
                    deniedExtensions,
                    deniedQueryParams,
                    maxQueryParams,
                    maxUrlLength,
                    allowPathRegex != null ? SpecParsers.compilePattern(allowPathRegex, "guard.allow_path_regex") : null,
                    denyPathRegex != null ? SpecParsers.compilePattern(denyPathRegex, "guard.deny_path_regex") : null
            );
        }

        public EndpointAddress {
            allowedPathPrefixes = copyNonBlankList(allowedPathPrefixes, "guard.allowed_path_prefixes");
            deniedPathPrefixes = copyNonBlankList(deniedPathPrefixes, "guard.denied_path_prefixes");
            deniedExtensions = copyNonBlankOrderedSet(deniedExtensions, "guard.denied_extensions");
            deniedQueryParams = copyNonBlankOrderedSet(deniedQueryParams, "guard.denied_query_params");
            allowPathPattern = validateOrCompilePattern(allowPathRegex, allowPathPattern, "guard.allow_path_regex");
            denyPathPattern = validateOrCompilePattern(denyPathRegex, denyPathPattern, "guard.deny_path_regex");
            if (maxQueryParams != null && maxQueryParams < 0) {
                throw new IllegalArgumentException("guard.max_query_params must be >= 0, got: " + maxQueryParams);
            }
            if (maxUrlLength != null && maxUrlLength < 1) {
                throw new IllegalArgumentException("guard.max_url_length must be >= 1, got: " + maxUrlLength);
            }
            if (allowedPathPrefixes.isEmpty()
                    && deniedPathPrefixes.isEmpty()
                    && allowPathRegex == null
                    && denyPathRegex == null
                    && deniedExtensions.isEmpty()
                    && deniedQueryParams.isEmpty()
                    && maxQueryParams == null
                    && maxUrlLength == null) {
                throw new IllegalArgumentException("endpoint_address guard must specify at least one constraint");
            }
        }

        private static Pattern validateOrCompilePattern(String regex, Pattern compiled, String fieldName) {
            if (regex == null) {
                if (compiled != null) {
                    throw new IllegalArgumentException("Compiled pattern must be null when " + fieldName + " is null");
                }
                return null;
            }
            SpecParsers.requireNonBlankString(regex, fieldName);
            if (compiled == null) {
                return SpecParsers.compilePattern(regex, fieldName);
            }
            if (regex.length() > SpecParsers.MAX_REGEX_LENGTH) {
                throw new IllegalArgumentException(
                        fieldName + " exceeds max regex length (" + SpecParsers.MAX_REGEX_LENGTH + "): " + regex.length()
                );
            }
            if (!compiled.pattern().equals(regex)) {
                throw new IllegalArgumentException("Compiled pattern does not match " + fieldName);
            }
            return compiled;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof EndpointAddress other)) {
                return false;
            }
            return Objects.equals(allowedPathPrefixes, other.allowedPathPrefixes)
                    && Objects.equals(deniedPathPrefixes, other.deniedPathPrefixes)
                    && Objects.equals(allowPathRegex, other.allowPathRegex)
                    && Objects.equals(denyPathRegex, other.denyPathRegex)
                    && Objects.equals(deniedExtensions, other.deniedExtensions)
                    && Objects.equals(deniedQueryParams, other.deniedQueryParams)
                    && Objects.equals(maxQueryParams, other.maxQueryParams)
                    && Objects.equals(maxUrlLength, other.maxUrlLength);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    allowedPathPrefixes, deniedPathPrefixes, allowPathRegex, denyPathRegex,
                    deniedExtensions, deniedQueryParams, maxQueryParams, maxUrlLength
            );
        }

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", "endpoint_address");
            if (!allowedPathPrefixes.isEmpty()) {
                out.put("allowed_path_prefixes", allowedPathPrefixes);
            }
            if (!deniedPathPrefixes.isEmpty()) {
                out.put("denied_path_prefixes", deniedPathPrefixes);
            }
            if (allowPathRegex != null) {
                out.put("allow_path_regex", allowPathRegex);
            }
            if (denyPathRegex != null) {
                out.put("deny_path_regex", denyPathRegex);
            }
            if (!deniedExtensions.isEmpty()) {
                out.put("denied_extensions", List.copyOf(deniedExtensions));
            }
            if (!deniedQueryParams.isEmpty()) {
                out.put("denied_query_params", List.copyOf(deniedQueryParams));
            }
            if (maxQueryParams != null) {
                out.put("max_query_params", maxQueryParams);
            }
            if (maxUrlLength != null) {
                out.put("max_url_length", maxUrlLength);
            }
            return Map.copyOf(out);
        }
    }

    record PageCharacteristics(
            Condition when,
            Set<String> allowedContentTypes,
            Set<Integer> allowedHttpStatuses,
            Long maxContentBytes
    ) implements VisitGuardSpec {

        private static final Set<String> ALLOWED_KEYS = Set.of(
                "type", "when", "allowed_content_types", "allowed_http_statuses", "max_content_bytes"
        );

        public PageCharacteristics {
            allowedContentTypes = copyNonBlankOrderedSet(allowedContentTypes, "guard.allowed_content_types");
            allowedHttpStatuses = copyNonNullOrderedSet(allowedHttpStatuses, "guard.allowed_http_statuses");
            for (Integer status : allowedHttpStatuses) {
                if (status < 100 || status > 599) {
                    throw new IllegalArgumentException("Invalid HTTP status in guard.allowed_http_statuses: " + status);
                }
            }
            if (maxContentBytes != null && maxContentBytes < 1) {
                throw new IllegalArgumentException("guard.max_content_bytes must be >= 1, got: " + maxContentBytes);
            }
            if (when == null && allowedContentTypes.isEmpty() && allowedHttpStatuses.isEmpty() && maxContentBytes == null) {
                throw new IllegalArgumentException("page_characteristics guard must specify at least one constraint");
            }
        }

        @Override
        public Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", "page_characteristics");
            if (when != null) {
                out.put("when", when.toMap());
            }
            if (!allowedContentTypes.isEmpty()) {
                out.put("allowed_content_types", List.copyOf(allowedContentTypes));
            }
            if (!allowedHttpStatuses.isEmpty()) {
                out.put("allowed_http_statuses", List.copyOf(allowedHttpStatuses));
            }
            if (maxContentBytes != null) {
                out.put("max_content_bytes", maxContentBytes);
            }
            return Map.copyOf(out);
        }
    }

    record CustomJs(String scriptBody) implements VisitGuardSpec {
        public CustomJs {
            SpecParsers.requireScriptBody(scriptBody, "guard.script_body");
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("type", "custom_js", "script_body", scriptBody);
        }
    }

    record NamedRef(String name) implements VisitGuardSpec {
        public NamedRef {
            SpecParsers.requireIdentifier(name, "guard.name");
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("type", "named", "name", name);
        }
    }

    record AllOf(List<VisitGuardSpec> guards) implements VisitGuardSpec {
        public AllOf {
            if (guards == null || guards.isEmpty()) {
                throw new IllegalArgumentException("guard 'all_of' must contain at least one guard");
            }
            guards = List.copyOf(guards);
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("type", "all_of", "guards", guards.stream().map(VisitGuardSpec::toMap).toList());
        }
    }

    record AnyOf(List<VisitGuardSpec> guards) implements VisitGuardSpec {
        public AnyOf {
            if (guards == null || guards.isEmpty()) {
                throw new IllegalArgumentException("guard 'any_of' must contain at least one guard");
            }
            guards = List.copyOf(guards);
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("type", "any_of", "guards", guards.stream().map(VisitGuardSpec::toMap).toList());
        }
    }

    record Not(VisitGuardSpec guard) implements VisitGuardSpec {
        public Not {
            Objects.requireNonNull(guard, "guard 'not' must wrap a non-null guard");
            if (containsOriginScope(guard)) {
                throw new IllegalArgumentException(
                        "origin_scope guard cannot be nested inside 'not' (prevents SSRF scope bypass)"
                );
            }
        }

        private static boolean containsOriginScope(VisitGuardSpec spec) {
            return switch (spec) {
                case OriginScope _ -> true;
                case AllOf all -> all.guards().stream().anyMatch(Not::containsOriginScope);
                case AnyOf any -> any.guards().stream().anyMatch(Not::containsOriginScope);
                case Not nested -> containsOriginScope(nested.guard());
                default -> false;
            };
        }

        @Override
        public Map<String, Object> toMap() {
            return Map.of("type", "not", "guard", guard.toMap());
        }
    }

    static VisitGuardSpec fromMap(Map<String, Object> map) {
        return fromMap(map, 0);
    }

    private static VisitGuardSpec fromMap(Map<String, Object> map, int depth) {
        SpecParsers.checkAstDepth(depth, "guard");
        if (map == null || map.isEmpty()) {
            throw new IllegalArgumentException("guard must be a non-empty object");
        }
        String type = SpecParsers.requireNonBlankString(map.get("type"), "guard.type");
        return switch (type) {
            case "origin_scope" -> parseOriginScope(map);
            case "endpoint_address" -> parseEndpointAddress(map);
            case "page_characteristics" -> parsePageCharacteristics(map);
            case "custom_js" -> {
                SpecParsers.rejectUnknownKeys(map, Set.of("type", "script_body"), "guard(custom_js)");
                yield new CustomJs(SpecParsers.requireScriptBody(map.get("script_body"), "guard.script_body"));
            }
            case "named" -> {
                SpecParsers.rejectUnknownKeys(map, Set.of("type", "name"), "guard(named)");
                yield new NamedRef(SpecParsers.requireIdentifier(map.get("name"), "guard.name"));
            }
            case "all_of" -> {
                SpecParsers.rejectUnknownKeys(map, Set.of("type", "guards"), "guard(all_of)");
                yield new AllOf(parseGuardList(map.get("guards"), "guard.guards", depth + 1));
            }
            case "any_of" -> {
                SpecParsers.rejectUnknownKeys(map, Set.of("type", "guards"), "guard(any_of)");
                yield new AnyOf(parseGuardList(map.get("guards"), "guard.guards", depth + 1));
            }
            case "not" -> {
                SpecParsers.rejectUnknownKeys(map, Set.of("type", "guard"), "guard(not)");
                yield new Not(fromMap(SpecParsers.requireObjectMap(map.get("guard"), "guard.guard"), depth + 1));
            }
            default -> throw new IllegalArgumentException("Unsupported guard type: " + type);
        };
    }

    private static OriginScope parseOriginScope(Map<String, Object> map) {
        SpecParsers.rejectUnknownKeys(map, OriginScope.ALLOWED_KEYS, "guard(origin_scope)");
        boolean sameOriginAsRoot = SpecParsers.optionalBoolean(map, "same_origin_as_root", false, "guard.same_origin_as_root");
        Set<String> allowedHosts = SpecParsers.optionalStringSet(map, "allowed_hosts", "guard.allowed_hosts");
        boolean allowSubdomains = SpecParsers.optionalBoolean(map, "allow_subdomains", false, "guard.allow_subdomains");
        Set<String> allowedSchemes = map.get("allowed_schemes") != null
                ? SpecParsers.optionalStringSet(map, "allowed_schemes", "guard.allowed_schemes")
                : null;
        boolean blockPrivateNetworks = SpecParsers.optionalBoolean(map, "block_private_networks", true, "guard.block_private_networks");
        boolean validateRedirects = SpecParsers.optionalBoolean(map, "validate_redirects", true, "guard.validate_redirects");
        return new OriginScope(sameOriginAsRoot, allowedHosts, allowSubdomains, allowedSchemes, blockPrivateNetworks, validateRedirects);
    }

    private static EndpointAddress parseEndpointAddress(Map<String, Object> map) {
        SpecParsers.rejectUnknownKeys(map, EndpointAddress.ALLOWED_KEYS, "guard(endpoint_address)");
        List<String> allowedPrefixes = SpecParsers.optionalStringList(map, "allowed_path_prefixes", "guard.allowed_path_prefixes");
        List<String> deniedPrefixes = SpecParsers.optionalStringList(map, "denied_path_prefixes", "guard.denied_path_prefixes");
        String allowRegex = SpecParsers.optionalNonBlankString(map, "allow_path_regex", "guard.allow_path_regex");
        String denyRegex = SpecParsers.optionalNonBlankString(map, "deny_path_regex", "guard.deny_path_regex");
        Set<String> deniedExt = SpecParsers.optionalStringSet(map, "denied_extensions", "guard.denied_extensions");
        Set<String> deniedParams = SpecParsers.optionalStringSet(map, "denied_query_params", "guard.denied_query_params");
        Integer maxQueryParams = SpecParsers.optionalIntInRange(map, "max_query_params", 0, Integer.MAX_VALUE, "guard.max_query_params");
        Integer maxUrlLength = SpecParsers.optionalIntInRange(map, "max_url_length", 1, Integer.MAX_VALUE, "guard.max_url_length");
        return new EndpointAddress(allowedPrefixes, deniedPrefixes, allowRegex, denyRegex, deniedExt, deniedParams, maxQueryParams, maxUrlLength);
    }

    private static PageCharacteristics parsePageCharacteristics(Map<String, Object> map) {
        SpecParsers.rejectUnknownKeys(map, PageCharacteristics.ALLOWED_KEYS, "guard(page_characteristics)");
        Condition when = map.get("when") != null
                ? Condition.fromMap(SpecParsers.requireObjectMap(map.get("when"), "guard.when"))
                : null;
        Set<String> contentTypes = SpecParsers.optionalStringSet(map, "allowed_content_types", "guard.allowed_content_types");
        Set<Integer> statuses = parseStatusSet(map.get("allowed_http_statuses"));
        Long maxBytes = SpecParsers.optionalLong(map, "max_content_bytes", "guard.max_content_bytes");
        return new PageCharacteristics(when, contentTypes, statuses, maxBytes);
    }

    private static Set<Integer> parseStatusSet(Object raw) {
        if (raw == null) {
            return Set.of();
        }
        if (!(raw instanceof Collection<?> col)) {
            throw new IllegalArgumentException("guard.allowed_http_statuses must be an array");
        }
        Set<Integer> out = new LinkedHashSet<>();
        for (Object item : col) {
            out.add(SpecParsers.requireIntInRange(item, 100, 599, "guard.allowed_http_statuses[]"));
        }
        return Collections.unmodifiableSet(out);
    }

    private static List<VisitGuardSpec> parseGuardList(Object raw, String fieldName, int nextDepth) {
        if (!(raw instanceof Collection<?> col) || col.isEmpty()) {
            throw new IllegalArgumentException(fieldName + " must be a non-empty array");
        }
        List<VisitGuardSpec> out = new ArrayList<>(col.size());
        for (Object item : col) {
            out.add(fromMap(SpecParsers.requireObjectMap(item, fieldName + "[]"), nextDepth));
        }
        return out;
    }

    private static List<String> copyNonBlankList(List<String> source, String fieldName) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(source.size());
        for (String item : source) {
            out.add(SpecParsers.requireNonBlankString(item, fieldName + "[]"));
        }
        return Collections.unmodifiableList(out);
    }

    private static Set<String> copyNonBlankOrderedSet(Set<String> source, String fieldName) {
        if (source == null || source.isEmpty()) {
            return Set.of();
        }
        Set<String> out = new LinkedHashSet<>(source.size());
        for (String item : source) {
            out.add(SpecParsers.requireNonBlankString(item, fieldName + "[]"));
        }
        return Collections.unmodifiableSet(out);
    }

    private static <T> Set<T> copyNonNullOrderedSet(Set<T> source, String fieldName) {
        if (source == null || source.isEmpty()) {
            return Set.of();
        }
        Set<T> out = new LinkedHashSet<>(source.size());
        for (T item : source) {
            if (item == null) {
                throw new IllegalArgumentException(fieldName + " must not contain null elements");
            }
            out.add(item);
        }
        return Collections.unmodifiableSet(out);
    }
}
