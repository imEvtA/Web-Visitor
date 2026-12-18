package io.webvisitor.fetcher.traversal.domain;

import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Immutable parsed graph configuration cached in memory per {@code target_id}.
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
        Map<String, NodeSpec> nodes,
        List<TransitionRule> transitions
) {

    private static final Logger log = LoggerFactory.getLogger(GraphConfig.class);

    public List<NodeSpec> rootNodes() {
        return nodes.values().stream().filter(NodeSpec::root).toList();
    }

    public List<TransitionRule> outgoingFrom(String nodeId) {
        return transitions.stream().filter(t -> t.from().equals(nodeId)).toList();
    }

    public boolean allowsRevisit(String nodeId) {
        return transitions.stream().anyMatch(t -> t.to().equals(nodeId) && t.allowRevisit());
    }

    public Set<String> revisitAllowedNodeIds() {
        return transitions.stream()
                .filter(TransitionRule::allowRevisit)
                .map(TransitionRule::to)
                .collect(Collectors.toUnmodifiableSet());
    }

    @SuppressWarnings("unchecked")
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

        Map<String, Object> def = event.graphDefinition() != null ? event.graphDefinition() : Map.of();
        Map<String, NodeSpec> nodeMap = new LinkedHashMap<>();
        Object rawNodes = def.get("nodes");
        if (rawNodes instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) {
                    throw new IllegalArgumentException("Graph node entry must be an object, got: " + item);
                }
                NodeSpec node = parseNode((Map<String, Object>) map, intervalMs);
                if (nodeMap.put(node.id(), node) != null) {
                    throw new IllegalArgumentException("Duplicate graph node id: " + node.id());
                }
            }
        } else if (rawNodes != null) {
            throw new IllegalArgumentException("graph_definition.nodes must be an array");
        }

        List<TransitionRule> rules = new ArrayList<>();
        Object rawTransitions = def.get("transitions");
        if (rawTransitions instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) {
                    throw new IllegalArgumentException("Graph transition entry must be an object, got: " + item);
                }
                rules.add(parseTransition((Map<String, Object>) map));
            }
        } else if (rawTransitions != null) {
            throw new IllegalArgumentException("graph_definition.transitions must be an array");
        }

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
                Map.copyOf(nodeMap),
                List.copyOf(rules)
        );
    }

    @SuppressWarnings("unchecked")
    private static NodeSpec parseNode(Map<String, Object> map, long defaultIntervalMs) {
        String id = asString(map.get("id"));
        String url = asString(map.get("url"));
        if (id == null || url == null) {
            throw new IllegalArgumentException("Graph node must specify non-blank 'id' and 'url': " + map);
        }
        if (id.indexOf(':') >= 0) {
            throw new IllegalArgumentException("Graph node 'id' must not contain ':': " + id);
        }
        String method = parseOptionalNonBlankString(map, "method", "GET", "node.method");
        Map<String, String> headers = new LinkedHashMap<>();
        if (map.get("headers") instanceof Map<?, ?> rawHeaders) {
            rawHeaders.forEach((k, v) -> {
                if (k != null && v != null) {
                    headers.put(String.valueOf(k), String.valueOf(v));
                }
            });
        } else if (map.get("headers") != null) {
            throw new IllegalArgumentException("node.headers must be an object for node '" + id + "'");
        }
        long timeoutMs = parsePositiveLong(map.get("timeout_ms"), 5_000L, "node.timeout_ms");
        boolean root = parseBoolean(map, "root", "node.root");
        long intervalMs = parsePositiveLong(map.get("interval_ms"), defaultIntervalMs, "node.interval_ms");
        double priority = parseDouble(map.get("priority"), 0.0, "node.priority");
        return new NodeSpec(id, url, method, Map.copyOf(headers), timeoutMs, root, intervalMs, priority);
    }

    private static TransitionRule parseTransition(Map<String, Object> map) {
        String from = asString(map.get("from"));
        String to = asString(map.get("to"));
        if (from == null || to == null) {
            throw new IllegalArgumentException("Graph transition must specify non-blank 'from' and 'to': " + map);
        }
        String whenKey = parseOptionalNonBlankString(map, "when_key", null, "transition.when_key");
        Object whenEquals = map.get("when_equals");
        double priority = parseDouble(map.get("priority"), 0.0, "transition.priority");
        boolean allowRevisit = parseBoolean(map, "allow_revisit", "transition.allow_revisit");
        return new TransitionRule(from, to, whenKey, whenEquals, priority, allowRevisit);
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

    private static String asString(Object val) {
        return val instanceof String s && !s.isBlank() ? s : null;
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

    private static String parseOptionalNonBlankString(
            Map<String, Object> map,
            String key,
            String defaultVal,
            String fieldName
    ) {
        Object val = map.get(key);
        if (val == null) {
            return defaultVal;
        }
        if (!(val instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must be a non-blank string, got: " + val);
        }
        return s;
    }

    private static long parsePositiveLong(Object val, long fallback, String fieldName) {
        if (val == null) {
            return fallback;
        }
        long parsed;
        switch (val) {
            case Byte b -> parsed = b.longValue();
            case Short s -> parsed = s.longValue();
            case Integer i -> parsed = i.longValue();
            case Long l -> parsed = l;
            case BigInteger bi -> {
                try {
                    parsed = bi.longValueExact();
                } catch (ArithmeticException ex) {
                    throw new IllegalArgumentException(fieldName + " is out of long range: " + val, ex);
                }
            }
            default -> throw new IllegalArgumentException(
                    fieldName + " must be a positive integer, got: " + val);
        }
        if (parsed <= 0) {
            throw new IllegalArgumentException(fieldName + " must be > 0, got: " + parsed);
        }
        return parsed;
    }

    private static double parseDouble(Object val, double fallback, String fieldName) {
        if (val == null) {
            return fallback;
        }
        if (!(val instanceof Number n) || !Double.isFinite(n.doubleValue())) {
            throw new IllegalArgumentException(fieldName + " must be a finite number, got: " + val);
        }
        return n.doubleValue();
    }

    public record NodeSpec(
            String id,
            String url,
            String method,
            Map<String, String> headers,
            long timeoutMs,
            boolean root,
            long intervalMs,
            double priority
    ) {
    }

    public record TransitionRule(
            String from,
            String to,
            String whenKey,
            Object whenEquals,
            double priority,
            boolean allowRevisit
    ) {
        public boolean matches(Map<String, Object> context) {
            if (whenKey == null || whenKey.isBlank()) {
                return true;
            }
            Object actual = context != null ? context.get(whenKey) : null;
            if (actual == null) {
                return false;
            }
            if (whenEquals == null) {
                if (actual instanceof Boolean b) {
                    return b;
                }
                if (actual instanceof String s) {
                    return !s.isBlank();
                }
                return true;
            }
            if (whenEquals instanceof Number expectedNum && actual instanceof Number actualNum) {
                return Double.compare(expectedNum.doubleValue(), actualNum.doubleValue()) == 0;
            }
            return String.valueOf(whenEquals).equals(String.valueOf(actual));
        }
    }
}
