package io.webvisitor.fetcher.traversal.domain;

import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.traversal.condition.Condition;
import io.webvisitor.traversal.guard.VisitGuardSpec;
import io.webvisitor.traversal.model.CombinatorSpec;
import io.webvisitor.traversal.model.FrontierMode;
import io.webvisitor.traversal.model.NavigatorSpec;
import io.webvisitor.traversal.model.ParsedGraphDefinition;
import io.webvisitor.traversal.model.TraversalBounds;
import io.webvisitor.traversal.model.UnresolvedPlaceholderPolicy;
import io.webvisitor.traversal.model.VisitedPolicy;
import io.webvisitor.traversal.terminal.TerminalRuleSpec;
import io.webvisitor.traversal.validation.GraphDefinitionParser;
import io.webvisitor.traversal.validation.GraphValidationException;

import java.math.BigInteger;
import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable parsed graph configuration cached in memory per {@code target_id}.
 * Delegates all {@code graph_definition} parsing to {@link GraphDefinitionParser#parseRuntime}.
 */
public record GraphConfig(
        String targetId,
        int graphVersion,
        Instant updatedAt,
        TargetStatus targetStatus,
        boolean dedupEnabled,
        CompressionType compressionType,
        long defaultIntervalMs,
        long runTimeoutMs,
        FrontierMode frontierMode,
        VisitedPolicy visitedPolicy,
        boolean canonicalizeUrl,
        Set<String> ignoredQueryParams,
        int maxConcurrency,
        long taskTimeoutMs,
        TraversalBounds bounds,
        List<VisitGuardSpec> guards,
        List<TerminalRuleSpec> terminalRules,
        NavigatorSpec navigator,
        Map<String, NodeSpec> nodes,
        List<CombinatorSpec> combinators,
        Set<Origin> rootOrigins
) {

    public List<NodeSpec> rootNodes() {
        return nodes.values().stream().filter(NodeSpec::root).toList();
    }

    public List<CombinatorSpec> combinatorsFrom(String nodeId) {
        return combinators.stream().filter(c -> switch (c) {
            case CombinatorSpec.Next n -> n.from().equals(nodeId);
            case CombinatorSpec.FanOut f -> f.from().equals(nodeId);
            case CombinatorSpec.Paginate p -> p.from().equals(nodeId);
            case CombinatorSpec.Switch s -> s.from().equals(nodeId);
            case CombinatorSpec.Sequence _ -> false;
        }).toList();
    }

    public boolean allowsRevisit(String nodeId) {
        return revisitAllowedNodeIds().contains(nodeId);
    }

    public Set<String> revisitAllowedNodeIds() {
        Set<String> ids = new LinkedHashSet<>();
        for (CombinatorSpec c : combinators) {
            switch (c) {
                case CombinatorSpec.Next n -> {
                    if (n.allowRevisit()) ids.add(n.to());
                }
                case CombinatorSpec.FanOut f -> {
                    if (f.allowRevisit()) ids.add(f.to());
                }
                case CombinatorSpec.Paginate p -> {
                    if (p.allowRevisit()) ids.add(p.to());
                }
                case CombinatorSpec.Switch s -> {
                    for (CombinatorSpec.SwitchBranch b : s.branches()) {
                        if (b.allowRevisit() && b.to() != null) ids.add(b.to());
                    }
                }
                case CombinatorSpec.Sequence _ -> {
                }
            }
        }
        return Set.copyOf(ids);
    }

    public int effectiveNodeMaxConcurrency(String nodeId) {
        NodeSpec node = nodes.get(nodeId);
        if (node != null && node.maxConcurrency() != null) {
            return Math.min(node.maxConcurrency(), maxConcurrency);
        }
        return maxConcurrency;
    }

    public boolean isStructurallyTerminal(String nodeId) {
        NodeSpec node = nodes.get(nodeId);
        if (node == null || node.terminal()) {
            return true;
        }
        if (effectiveNavigator(nodeId) != null) {
            return false;
        }
        return combinatorsFrom(nodeId).isEmpty();
    }

    public NavigatorSpec effectiveNavigator(String nodeId) {
        NodeSpec node = nodes.get(nodeId);
        if (node != null && node.navigator() != null) {
            return node.navigator();
        }
        return navigator;
    }

    public boolean usesJs() {
        if (navigator != null) {
            return true;
        }
        if (guards.stream().anyMatch(GraphConfig::guardUsesJs)) {
            return true;
        }
        if (terminalRules.stream().anyMatch(GraphConfig::terminalUsesJs)) {
            return true;
        }
        for (NodeSpec node : nodes.values()) {
            if (node.navigator() != null || node.guards().stream().anyMatch(GraphConfig::guardUsesJs)) {
                return true;
            }
        }
        return false;
    }

    public boolean blocksPrivateNetworks() {
        if (guards.stream().anyMatch(GraphConfig::guardBlocksPrivateNetworks)) {
            return true;
        }
        for (NodeSpec node : nodes.values()) {
            if (node.guards().stream().anyMatch(GraphConfig::guardBlocksPrivateNetworks)) {
                return true;
            }
        }
        return false;
    }

    private static boolean guardUsesJs(VisitGuardSpec spec) {
        return switch (spec) {
            case VisitGuardSpec.CustomJs _ -> true;
            case VisitGuardSpec.AllOf a -> a.guards().stream().anyMatch(GraphConfig::guardUsesJs);
            case VisitGuardSpec.AnyOf a -> a.guards().stream().anyMatch(GraphConfig::guardUsesJs);
            case VisitGuardSpec.Not n -> guardUsesJs(n.guard());
            default -> false;
        };
    }

    private static boolean guardBlocksPrivateNetworks(VisitGuardSpec spec) {
        return switch (spec) {
            case VisitGuardSpec.OriginScope o -> o.blockPrivateNetworks();
            case VisitGuardSpec.AllOf a -> a.guards().stream().anyMatch(GraphConfig::guardBlocksPrivateNetworks);
            case VisitGuardSpec.AnyOf a -> a.guards().stream().anyMatch(GraphConfig::guardBlocksPrivateNetworks);
            case VisitGuardSpec.Not n -> guardBlocksPrivateNetworks(n.guard());
            default -> false;
        };
    }

    private static boolean terminalUsesJs(TerminalRuleSpec spec) {
        return switch (spec) {
            case TerminalRuleSpec.CustomJs _ -> true;
            case TerminalRuleSpec.AllOf a -> a.rules().stream().anyMatch(GraphConfig::terminalUsesJs);
            case TerminalRuleSpec.AnyOf a -> a.rules().stream().anyMatch(GraphConfig::terminalUsesJs);
            case TerminalRuleSpec.Not n -> terminalUsesJs(n.rule());
            default -> false;
        };
    }

    private static long computeDefaultTaskTimeoutMs(long runTimeoutMs, Map<String, NodeSpec> nodes) {
        long maxHttp = 5_000L;
        if (nodes != null) {
            for (NodeSpec n : nodes.values()) {
                if (n.timeoutMs() > maxHttp) {
                    maxHttp = n.timeoutMs();
                }
            }
        }
        return Math.min(runTimeoutMs, Math.max(maxHttp + 2_000L, 5_000L));
    }

    private static Set<Origin> extractRootOrigins(Map<String, NodeSpec> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return Set.of();
        }
        Set<Origin> origins = new LinkedHashSet<>();
        for (NodeSpec node : nodes.values()) {
            if (!node.root()) {
                continue;
            }
            Origin.tryFromUrl(node.url()).ifPresent(origins::add);
        }
        return Set.copyOf(origins);
    }

    public static GraphConfig fromEvent(GraphUpdateEvent event, long fallbackRunTimeoutMs) {
        if (event == null || event.targetId() == null || event.targetId().isBlank()) {
            throw new IllegalArgumentException("GraphUpdateEvent must have a non-blank target_id");
        }
        if (event.targetId().indexOf(':') >= 0) {
            throw new IllegalArgumentException("GraphUpdateEvent target_id must not contain ':'");
        }
        if (event.targetStatus() == null) {
            throw new IllegalArgumentException("GraphUpdateEvent must specify target_status");
        }
        Map<String, Object> policy = event.policy() != null ? event.policy() : Map.of();
        boolean dedup = parseBoolean(policy, "dedup", "policy.dedup");
        CompressionType compression = parseCompression(policy.get("compression"));
        long intervalMs = parsePositiveLong(policy.get("interval_ms"), 5_000L, "policy.interval_ms");
        long runTimeoutMs = parsePositiveLong(policy.get("run_timeout_ms"), fallbackRunTimeoutMs, "policy.run_timeout_ms");

        ParsedGraphDefinition parsed;
        try {
            parsed = GraphDefinitionParser.parseRuntime(event.graphDefinition(), policy, runTimeoutMs);
        } catch (GraphValidationException ex) {
            throw new IllegalArgumentException(ex.getMessage(), ex);
        }

        Map<String, NodeSpec> nodeMap = new LinkedHashMap<>(parsed.nodes().size());
        for (ParsedGraphDefinition.ParsedNode pn : parsed.nodes().values()) {
            nodeMap.put(pn.id(), new NodeSpec(
                    pn.id(),
                    pn.url(),
                    pn.method(),
                    pn.headers(),
                    pn.timeoutMs(),
                    pn.root(),
                    pn.intervalMs() != null ? pn.intervalMs() : intervalMs,
                    pn.priority(),
                    pn.bodyTemplate(),
                    pn.defaultVars(),
                    pn.unresolvedPlaceholderPolicy(),
                    pn.terminal(),
                    pn.eagerSlotRelease(),
                    pn.maxConcurrency(),
                    pn.maxVisits(),
                    pn.guards(),
                    pn.pruneWhen(),
                    pn.navigator()
            ));
        }

        long taskTimeoutMs = parsed.taskTimeoutMs() != null
                ? parsed.taskTimeoutMs()
                : computeDefaultTaskTimeoutMs(runTimeoutMs, nodeMap);

        long effectiveInterval = nodeMap.values().stream()
                .filter(NodeSpec::root)
                .mapToLong(NodeSpec::intervalMs)
                .filter(v -> v > 0)
                .min()
                .orElse(intervalMs);

        Instant updatedAt = event.updatedAt() != null ? event.updatedAt() : Instant.EPOCH;

        return new GraphConfig(
                event.targetId(),
                event.graphVersion(),
                updatedAt,
                event.targetStatus(),
                dedup,
                compression,
                effectiveInterval,
                runTimeoutMs,
                parsed.frontierMode(),
                parsed.visitedPolicy(),
                parsed.canonicalizeUrl(),
                parsed.ignoredQueryParams(),
                parsed.maxConcurrency(),
                taskTimeoutMs,
                parsed.bounds(),
                parsed.guards(),
                parsed.terminalRules(),
                parsed.navigator(),
                Map.copyOf(nodeMap),
                parsed.combinators(),
                extractRootOrigins(nodeMap)
        );
    }

    private static CompressionType parseCompression(Object raw) {
        if (raw == null) {
            return CompressionType.NONE;
        }
        if (!(raw instanceof String s)) {
            throw new IllegalArgumentException("policy.compression must be a string, got: " + raw);
        }
        return switch (s.toLowerCase(Locale.ROOT)) {
            case "none" -> CompressionType.NONE;
            case "lz4" -> CompressionType.LZ4;
            case "zstd" -> CompressionType.ZSTD;
            default -> throw new IllegalArgumentException("Unsupported policy.compression: " + s);
        };
    }

    private static boolean parseBoolean(Map<String, Object> map, String key, String fieldName) {
        Object val = map.get(key);
        if (val == null) {
            return false;
        }
        if (!(val instanceof Boolean b)) {
            throw new IllegalArgumentException(fieldName + " must be a boolean, got: " + val);
        }
        return b;
    }

    private static long parsePositiveLong(Object val, long fallback, String fieldName) {
        if (val == null) {
            return fallback;
        }
        long parsed = switch (val) {
            case Byte b -> b.longValue();
            case Short s -> s.longValue();
            case Integer i -> i.longValue();
            case Long l -> l;
            case BigInteger bi -> {
                try {
                    yield bi.longValueExact();
                } catch (ArithmeticException ex) {
                    throw new IllegalArgumentException(fieldName + " is out of long range: " + val, ex);
                }
            }
            default -> throw new IllegalArgumentException(fieldName + " must be a positive integer, got: " + val);
        };
        if (parsed <= 0) {
            throw new IllegalArgumentException(fieldName + " must be > 0, got: " + parsed);
        }
        return parsed;
    }

    public record Origin(String scheme, String host, int effectivePort) {

        public static Origin fromUri(URI uri) {
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            int effective = port > 0 ? port : ("https".equals(scheme) ? 443 : 80);
            return new Origin(scheme, host, effective);
        }

        public static Optional<Origin> tryFromUrl(String rawUrl) {
            if (rawUrl == null || rawUrl.isBlank()) {
                return Optional.empty();
            }
            int schemeSep = rawUrl.indexOf("://");
            if (schemeSep <= 0) {
                return Optional.empty();
            }
            String scheme = rawUrl.substring(0, schemeSep).toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return Optional.empty();
            }
            int authorityStart = schemeSep + 3;
            int pathStart = rawUrl.length();
            for (char stop : new char[]{'/', '?', '#'}) {
                int idx = rawUrl.indexOf(stop, authorityStart);
                if (idx >= 0 && idx < pathStart) {
                    pathStart = idx;
                }
            }
            String authority = rawUrl.substring(authorityStart, pathStart);
            if (authority.isBlank() || authority.contains("{") || authority.contains("}") || authority.contains("@")) {
                return Optional.empty();
            }
            try {
                URI uri = URI.create(scheme + "://" + authority + "/");
                if (uri.getHost() == null || uri.getHost().isBlank()) {
                    return Optional.empty();
                }
                return Optional.of(fromUri(uri));
            } catch (IllegalArgumentException ex) {
                return Optional.empty();
            }
        }
    }

    public record NodeSpec(
            String id,
            String url,
            String method,
            Map<String, String> headers,
            long timeoutMs,
            boolean root,
            long intervalMs,
            double priority,
            String bodyTemplate,
            Map<String, Object> defaultVars,
            UnresolvedPlaceholderPolicy unresolvedPlaceholderPolicy,
            boolean terminal,
            boolean eagerSlotRelease,
            Integer maxConcurrency,
            Integer maxVisits,
            List<VisitGuardSpec> guards,
            Condition pruneWhen,
            NavigatorSpec navigator
    ) {
    }
}
