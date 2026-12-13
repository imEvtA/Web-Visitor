package io.webvisitor.fetcher.traversal.domain;

import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable parsed graph configuration cached in memory per {@code target_id}.
 */
public record GraphConfig(
        String targetId,
        int graphVersion,
        TargetStatus targetStatus,
        boolean dedupEnabled,
        CompressionType compressionType,
        long defaultIntervalMs,
        long runTimeoutMs,
        Map<String, NodeSpec> nodes,
        List<TransitionRule> transitions
) {

    public List<NodeSpec> rootNodes() {
        return nodes.values().stream().filter(NodeSpec::root).toList();
    }

    public List<TransitionRule> outgoingFrom(String nodeId) {
        return transitions.stream().filter(t -> t.from().equals(nodeId)).toList();
    }

    public boolean allowsRevisit(String nodeId) {
        return transitions.stream().anyMatch(t -> t.to().equals(nodeId) && t.allowRevisit());
    }

    @SuppressWarnings("unchecked")
    public static GraphConfig fromEvent(GraphUpdateEvent event, long fallbackRunTimeoutMs) {
        Map<String, Object> policy = event.policy() != null ? event.policy() : Map.of();
        boolean dedup = Boolean.TRUE.equals(policy.get("dedup"));
        CompressionType compression = parseCompression(policy.get("compression"));
        long intervalMs = asLong(policy.get("interval_ms"), 5_000L);
        long runTimeoutMs = asLong(policy.get("run_timeout_ms"), fallbackRunTimeoutMs);

        Map<String, Object> def = event.graphDefinition() != null ? event.graphDefinition() : Map.of();
        Map<String, NodeSpec> nodeMap = new LinkedHashMap<>();
        Object rawNodes = def.get("nodes");
        if (rawNodes instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    NodeSpec node = parseNode((Map<String, Object>) map, intervalMs);
                    if (node != null) {
                        nodeMap.put(node.id(), node);
                    }
                }
            }
        }

        List<TransitionRule> rules = new ArrayList<>();
        Object rawTransitions = def.get("transitions");
        if (rawTransitions instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    TransitionRule rule = parseTransition((Map<String, Object>) map);
                    if (rule != null) {
                        rules.add(rule);
                    }
                }
            }
        }

        long effectiveInterval = nodeMap.values().stream()
                .filter(NodeSpec::root)
                .mapToLong(NodeSpec::intervalMs)
                .filter(v -> v > 0)
                .min()
                .orElse(intervalMs);

        return new GraphConfig(
                event.targetId(),
                event.graphVersion(),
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
            return null;
        }
        String method = asString(map.get("method"));
        if (method == null) {
            method = "GET";
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (map.get("headers") instanceof Map<?, ?> rawHeaders) {
            rawHeaders.forEach((k, v) -> {
                if (k != null && v != null) {
                    headers.put(String.valueOf(k), String.valueOf(v));
                }
            });
        }
        long timeoutMs = asLong(map.get("timeout_ms"), 5_000L);
        boolean root = Boolean.TRUE.equals(map.get("root"));
        long intervalMs = asLong(map.get("interval_ms"), defaultIntervalMs);
        double priority = asDouble(map.get("priority"), 0.0);
        return new NodeSpec(id, url, method, Map.copyOf(headers), timeoutMs, root, intervalMs, priority);
    }

    private static TransitionRule parseTransition(Map<String, Object> map) {
        String from = asString(map.get("from"));
        String to = asString(map.get("to"));
        if (from == null || to == null) {
            return null;
        }
        String whenKey = asString(map.get("when_key"));
        Object whenEquals = map.get("when_equals");
        double priority = asDouble(map.get("priority"), 0.0);
        boolean allowRevisit = Boolean.TRUE.equals(map.get("allow_revisit"));
        return new TransitionRule(from, to, whenKey, whenEquals, priority, allowRevisit);
    }

    private static CompressionType parseCompression(Object raw) {
        if (raw instanceof String s) {
            return switch (s) {
                case "lz4" -> CompressionType.LZ4;
                case "zstd" -> CompressionType.ZSTD;
                default -> CompressionType.NONE;
            };
        }
        return CompressionType.NONE;
    }

    private static String asString(Object val) {
        return val instanceof String s && !s.isBlank() ? s : null;
    }

    private static long asLong(Object val, long fallback) {
        return val instanceof Number n ? n.longValue() : fallback;
    }

    private static double asDouble(Object val, double fallback) {
        return val instanceof Number n ? n.doubleValue() : fallback;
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
            return String.valueOf(whenEquals).equals(String.valueOf(actual));
        }
    }
}
