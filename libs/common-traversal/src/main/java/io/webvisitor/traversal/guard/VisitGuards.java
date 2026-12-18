package io.webvisitor.traversal.guard;

import io.webvisitor.traversal.condition.Condition;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Built-in presets and fluent DSL builders for Stage 1.5 {@link VisitGuardSpec} rules.
 */
public final class VisitGuards {

    public static final Set<String> STATIC_ASSET_EXTENSIONS = Set.of(
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico",
            ".css", ".js", ".woff", ".woff2", ".ttf", ".pdf", ".zip", ".mp4", ".mp3"
    );

    private VisitGuards() {
    }

    public static VisitGuardSpec sameOriginAsRoot() {
        return new VisitGuardSpec.OriginScope(true, Set.of(), false, VisitGuardSpec.DEFAULT_SCHEMES, true, true);
    }

    public static VisitGuardSpec allowedHosts(Set<String> hosts, boolean allowSubdomains) {
        return new VisitGuardSpec.OriginScope(false, hosts, allowSubdomains, VisitGuardSpec.DEFAULT_SCHEMES, true, true);
    }

    public static VisitGuardSpec excludeStaticAssets() {
        return new VisitGuardSpec.EndpointAddress(List.of(), List.of(), null, null, STATIC_ASSET_EXTENSIONS, Set.of(), null, null);
    }

    public static VisitGuardSpec allowedPathPrefixes(String... prefixes) {
        return new VisitGuardSpec.EndpointAddress(List.of(prefixes), List.of(), null, null, Set.of(), Set.of(), null, null);
    }

    public static VisitGuardSpec deniedPathPrefixes(String... prefixes) {
        return new VisitGuardSpec.EndpointAddress(List.of(), List.of(prefixes), null, null, Set.of(), Set.of(), null, null);
    }

    public static VisitGuardSpec pathRegex(String allowRegex, String denyRegex) {
        return new VisitGuardSpec.EndpointAddress(List.of(), List.of(), allowRegex, denyRegex, Set.of(), Set.of(), null, null);
    }

    public static VisitGuardSpec deniedQueryParams(String... params) {
        return new VisitGuardSpec.EndpointAddress(
                List.of(), List.of(), null, null, Set.of(),
                toOrderedSet(params, "guard.denied_query_params"), null, null
        );
    }

    public static VisitGuardSpec originScope(Consumer<OriginScopeBuilder> customizer) {
        OriginScopeBuilder b = new OriginScopeBuilder();
        customizer.accept(b);
        return b.build();
    }

    public static VisitGuardSpec pageCharacteristics(Consumer<PageCharacteristicsBuilder> customizer) {
        PageCharacteristicsBuilder b = new PageCharacteristicsBuilder();
        customizer.accept(b);
        return b.build();
    }

    public static VisitGuardSpec customJs(String scriptBody) {
        return new VisitGuardSpec.CustomJs(scriptBody);
    }

    public static VisitGuardSpec named(String name) {
        return new VisitGuardSpec.NamedRef(name);
    }

    public static VisitGuardSpec allOf(VisitGuardSpec... guards) {
        return new VisitGuardSpec.AllOf(List.of(guards));
    }

    public static VisitGuardSpec anyOf(VisitGuardSpec... guards) {
        return new VisitGuardSpec.AnyOf(List.of(guards));
    }

    public static VisitGuardSpec not(VisitGuardSpec guard) {
        return new VisitGuardSpec.Not(guard);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final List<VisitGuardSpec> specs = new ArrayList<>();

        public Builder sameOriginAsRoot() {
            specs.add(VisitGuards.sameOriginAsRoot());
            return this;
        }

        public Builder allowedHosts(Set<String> hosts, boolean allowSubdomains) {
            specs.add(VisitGuards.allowedHosts(hosts, allowSubdomains));
            return this;
        }

        public Builder originScope(Consumer<OriginScopeBuilder> customizer) {
            specs.add(VisitGuards.originScope(customizer));
            return this;
        }

        public Builder deniedQueryParams(String... params) {
            specs.add(VisitGuards.deniedQueryParams(params));
            return this;
        }

        public Builder maxQueryParams(int maxQueryParams) {
            specs.add(new VisitGuardSpec.EndpointAddress(List.of(), List.of(), null, null, Set.of(), Set.of(), maxQueryParams, null));
            return this;
        }

        public Builder maxUrlLength(int maxUrlLength) {
            specs.add(new VisitGuardSpec.EndpointAddress(List.of(), List.of(), null, null, Set.of(), Set.of(), null, maxUrlLength));
            return this;
        }

        public Builder excludeStaticAssets() {
            specs.add(VisitGuards.excludeStaticAssets());
            return this;
        }

        public Builder allowedPathPrefixes(String... prefixes) {
            specs.add(VisitGuards.allowedPathPrefixes(prefixes));
            return this;
        }

        public Builder deniedPathPrefixes(String... prefixes) {
            specs.add(VisitGuards.deniedPathPrefixes(prefixes));
            return this;
        }

        public Builder pathRegex(String allowRegex, String denyRegex) {
            specs.add(VisitGuards.pathRegex(allowRegex, denyRegex));
            return this;
        }

        public Builder pageCharacteristics(Consumer<PageCharacteristicsBuilder> customizer) {
            specs.add(VisitGuards.pageCharacteristics(customizer));
            return this;
        }

        public Builder customJs(String scriptBody) {
            specs.add(VisitGuards.customJs(scriptBody));
            return this;
        }

        public Builder named(String name) {
            specs.add(VisitGuards.named(name));
            return this;
        }

        public Builder add(VisitGuardSpec spec) {
            specs.add(Objects.requireNonNull(spec, "guard spec must not be null"));
            return this;
        }

        public List<VisitGuardSpec> build() {
            return List.copyOf(specs);
        }
    }

    public static final class PageCharacteristicsBuilder {
        private Condition when;
        private final Set<String> allowedContentTypes = new LinkedHashSet<>();
        private final Set<Integer> allowedHttpStatuses = new LinkedHashSet<>();
        private Long maxContentBytes;

        public PageCharacteristicsBuilder when(Condition when) {
            this.when = when;
            return this;
        }

        public PageCharacteristicsBuilder allowedContentTypes(String... contentTypes) {
            allowedContentTypes.addAll(List.of(contentTypes));
            return this;
        }

        public PageCharacteristicsBuilder allowedHttpStatuses(Integer... statuses) {
            allowedHttpStatuses.addAll(List.of(statuses));
            return this;
        }

        public PageCharacteristicsBuilder maxContentBytes(long maxContentBytes) {
            this.maxContentBytes = maxContentBytes;
            return this;
        }

        public VisitGuardSpec build() {
            return new VisitGuardSpec.PageCharacteristics(when, allowedContentTypes, allowedHttpStatuses, maxContentBytes);
        }
    }

    public static final class OriginScopeBuilder {
        private boolean sameOriginAsRoot;
        private Set<String> allowedHosts = Set.of();
        private boolean allowSubdomains;
        private Set<String> allowedSchemes = VisitGuardSpec.DEFAULT_SCHEMES;
        private boolean blockPrivateNetworks = true;
        private boolean validateRedirects = true;

        public OriginScopeBuilder sameOriginAsRoot(boolean sameOriginAsRoot) {
            this.sameOriginAsRoot = sameOriginAsRoot;
            return this;
        }

        public OriginScopeBuilder allowedHosts(Set<String> allowedHosts, boolean allowSubdomains) {
            this.allowedHosts = Set.copyOf(allowedHosts);
            this.allowSubdomains = allowSubdomains;
            return this;
        }

        public OriginScopeBuilder allowedSchemes(String... schemes) {
            this.allowedSchemes = toOrderedSet(schemes, "guard.allowed_schemes");
            return this;
        }

        public OriginScopeBuilder blockPrivateNetworks(boolean blockPrivateNetworks) {
            this.blockPrivateNetworks = blockPrivateNetworks;
            return this;
        }

        public OriginScopeBuilder validateRedirects(boolean validateRedirects) {
            this.validateRedirects = validateRedirects;
            return this;
        }

        public VisitGuardSpec build() {
            return new VisitGuardSpec.OriginScope(
                    sameOriginAsRoot, allowedHosts, allowSubdomains, allowedSchemes, blockPrivateNetworks, validateRedirects
            );
        }
    }

    private static Set<String> toOrderedSet(String[] values, String fieldName) {
        if (values == null) {
            throw new IllegalArgumentException(fieldName + " must not be null");
        }
        Set<String> out = new LinkedHashSet<>(values.length);
        for (String value : values) {
            if (value == null) {
                throw new IllegalArgumentException(fieldName + " must not contain null elements");
            }
            out.add(value);
        }
        return Collections.unmodifiableSet(out);
    }
}
