package io.webvisitor.fetcher.traversal.domain;

import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.traversal.condition.Condition;
import io.webvisitor.traversal.guard.VisitGuardSpec;
import io.webvisitor.traversal.model.CombinatorSpec;
import io.webvisitor.traversal.model.FrontierMode;
import io.webvisitor.traversal.model.NavigatorMode;
import io.webvisitor.traversal.model.NavigatorSpec;
import io.webvisitor.traversal.model.SortOrder;
import io.webvisitor.traversal.model.SpecParsers;
import io.webvisitor.traversal.model.TraversalBounds;
import io.webvisitor.traversal.model.UnresolvedPlaceholderPolicy;
import io.webvisitor.traversal.model.VisitedPolicy;
import io.webvisitor.traversal.terminal.TerminalRuleSpec;

import java.math.BigInteger;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Immutable parsed graph configuration cached in memory per {@code target_id},
 * supporting both Stage 1 definitions and full Stage 1.5 traversal specifications.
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
        List<TransitionRule> transitions,
        List<CombinatorSpec> combinators,
        Set<Origin> rootOrigins
) {

    public GraphConfig(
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
        this(
                targetId,
                graphVersion,
                updatedAt,
                targetStatus,
                dedupEnabled,
                compressionType,
                defaultIntervalMs,
                runTimeoutMs,
                FrontierMode.PRIORITY,
                VisitedPolicy.PER_NODE,
                false,
                Set.of(),
                1,
                computeDefaultTaskTimeoutMs(runTimeoutMs, nodes),
                TraversalBounds.defaults(),
                List.of(),
                List.of(),
                null,
                nodes,
                transitions,
                List.of(),
                extractRootOrigins(nodes)
        );
    }

    public List<NodeSpec> rootNodes() {
        return nodes.values().stream().filter(NodeSpec::root).toList();
    }

    public List<TransitionRule> outgoingFrom(String nodeId) {
        return transitions.stream().filter(t -> t.from().equals(nodeId)).toList();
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
        for (TransitionRule rule : transitions) {
            if (rule.allowRevisit()) {
                ids.add(rule.to());
            }
        }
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
        if (node == null) {
            return true;
        }
        if (node.terminal()) {
            return true;
        }
        if (effectiveNavigator(nodeId) != null) {
            return false;
        }
        return outgoingFrom(nodeId).isEmpty() && combinatorsFrom(nodeId).isEmpty();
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
            if (node.navigator() != null) {
                return true;
            }
            if (node.guards().stream().anyMatch(GraphConfig::guardUsesJs)) {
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

    public boolean hasStage15Features() {
        return frontierMode != FrontierMode.PRIORITY
                || visitedPolicy != VisitedPolicy.PER_NODE
                || maxConcurrency > 1
                || !guards.isEmpty()
                || !terminalRules.isEmpty()
                || navigator != null
                || !combinators.isEmpty()
                || transitions.stream().anyMatch(t -> t.when() != null)
                || nodes.values().stream().anyMatch(n ->
                        n.terminal() || n.eagerSlotRelease() || n.maxConcurrency() != null
                                || n.maxVisits() != null || !n.guards().isEmpty()
                                || n.pruneWhen() != null || n.navigator() != null
                                || n.bodyTemplate() != null || !n.defaultVars().isEmpty()
                                || n.unresolvedPlaceholderPolicy() != UnresolvedPlaceholderPolicy.EMPTY_STRING);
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

        String rawFrontier = SpecParsers.optionalNonBlankString(def, "frontier_mode", "graph_definition.frontier_mode");
        FrontierMode frontierMode = rawFrontier != null ? FrontierMode.fromWire(rawFrontier) : FrontierMode.PRIORITY;

        String rawVisited = SpecParsers.optionalNonBlankString(def, "visited_policy", "graph_definition.visited_policy");
        VisitedPolicy visitedPolicy = rawVisited != null ? VisitedPolicy.fromWire(rawVisited) : VisitedPolicy.PER_NODE;

        boolean canonicalizeUrl = SpecParsers.optionalBoolean(
                def, "canonicalize_url", visitedPolicy == VisitedPolicy.PER_REQUEST, "graph_definition.canonicalize_url"
        );
        Set<String> ignoredQueryParams = Set.copyOf(
                SpecParsers.optionalStringList(def, "ignored_query_params", "graph_definition.ignored_query_params")
        );

        Integer graphConc = SpecParsers.optionalIntInRange(def, "max_concurrency", 1, 64, "graph_definition.max_concurrency");
        Integer policyConc = SpecParsers.optionalIntInRange(policy, "max_concurrency", 1, 64, "policy.max_concurrency");
        int maxConcurrency = policyConc != null ? policyConc : (graphConc != null ? graphConc : 1);

        TraversalBounds bounds = TraversalBounds.fromMap(
                SpecParsers.optionalObjectMap(def, "bounds", "graph_definition.bounds")
        );
        List<VisitGuardSpec> graphGuards = parseGuards(def.get("guards"), "graph_definition.guards");
        List<TerminalRuleSpec> terminalRules = parseTerminalRules(def.get("terminal_rules"), "graph_definition.terminal_rules");
        NavigatorSpec graphNavigator = def.get("navigator") != null
                ? NavigatorSpec.fromMap(SpecParsers.requireObjectMap(def.get("navigator"), "graph_definition.navigator"))
                : null;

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

        Long graphTaskTimeout = SpecParsers.optionalLong(def, "task_timeout_ms", "graph_definition.task_timeout_ms");
        Long policyTaskTimeout = SpecParsers.optionalLong(policy, "task_timeout_ms", "policy.task_timeout_ms");
        if (graphTaskTimeout != null && (graphTaskTimeout < 500L || graphTaskTimeout > runTimeoutMs)) {
            throw new IllegalArgumentException(
                    "graph_definition.task_timeout_ms must be in [500, " + runTimeoutMs + "], got: " + graphTaskTimeout
            );
        }
        if (policyTaskTimeout != null && (policyTaskTimeout < 500L || policyTaskTimeout > runTimeoutMs)) {
            throw new IllegalArgumentException(
                    "policy.task_timeout_ms must be in [500, " + runTimeoutMs + "], got: " + policyTaskTimeout
            );
        }
        long taskTimeoutMs = policyTaskTimeout != null
                ? policyTaskTimeout
                : (graphTaskTimeout != null ? graphTaskTimeout : computeDefaultTaskTimeoutMs(runTimeoutMs, nodeMap));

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

        List<CombinatorSpec> combinators = parseCombinators(def.get("combinators"));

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
                frontierMode,
                visitedPolicy,
                canonicalizeUrl,
                ignoredQueryParams,
                maxConcurrency,
                taskTimeoutMs,
                bounds,
                graphGuards,
                terminalRules,
                graphNavigator,
                Map.copyOf(nodeMap),
                List.copyOf(rules),
                List.copyOf(combinators),
                extractRootOrigins(nodeMap)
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
        String bodyTemplate = null;
        if (map.containsKey("body_template") && map.get("body_template") != null) {
            if (!(map.get("body_template") instanceof String s)) {
                throw new IllegalArgumentException("node.body_template must be a string for node '" + id + "'");
            }
            bodyTemplate = s;
        }
        Map<String, Object> defaultVars = SpecParsers.optionalObjectMap(map, "default_vars", "node.default_vars");
        String rawPolicy = SpecParsers.optionalNonBlankString(
                map, "unresolved_placeholder_policy", "node.unresolved_placeholder_policy"
        );
        UnresolvedPlaceholderPolicy placeholderPolicy = rawPolicy != null
                ? UnresolvedPlaceholderPolicy.fromWire(rawPolicy)
                : UnresolvedPlaceholderPolicy.EMPTY_STRING;
        boolean terminal = parseBoolean(map, "terminal", "node.terminal");
        boolean eagerSlotRelease = parseBoolean(map, "eager_slot_release", "node.eager_slot_release");
        Integer nodeMaxConc = SpecParsers.optionalIntInRange(map, "max_concurrency", 1, 64, "node.max_concurrency");
        Integer maxVisits = SpecParsers.optionalIntInRange(map, "max_visits", 1, Integer.MAX_VALUE, "node.max_visits");
        List<VisitGuardSpec> guards = parseGuards(map.get("guards"), "node.guards");
        Condition pruneWhen = map.get("prune_when") != null
                ? Condition.fromMap(SpecParsers.requireObjectMap(map.get("prune_when"), "node.prune_when"))
                : null;
        NavigatorSpec navigator = map.get("navigator") != null
                ? NavigatorSpec.fromMap(SpecParsers.requireObjectMap(map.get("navigator"), "node.navigator"))
                : null;
        return new NodeSpec(
                id, url, method, Map.copyOf(headers), timeoutMs, root, intervalMs, priority,
                bodyTemplate, defaultVars, placeholderPolicy, terminal, eagerSlotRelease,
                nodeMaxConc, maxVisits, guards, pruneWhen, navigator
        );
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
        Condition when = map.get("when") != null
                ? Condition.fromMap(SpecParsers.requireObjectMap(map.get("when"), "transition.when"))
                : null;
        return new TransitionRule(from, to, whenKey, whenEquals, priority, allowRevisit, when);
    }

    private static List<CombinatorSpec> parseCombinators(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("graph_definition.combinators must be an array");
        }
        List<CombinatorSpec> out = new ArrayList<>();
        for (Object item : list) {
            Map<String, Object> map = SpecParsers.requireObjectMap(item, "graph_definition.combinators[]");
            String type = SpecParsers.requireNonBlankString(map.get("type"), "combinator.type").toUpperCase(Locale.ROOT);
            switch (type) {
                case "NEXT" -> out.add(parseNext(map));
                case "FAN_OUT" -> out.add(parseFanOut(map));
                case "PAGINATE" -> out.add(parsePaginate(map));
                case "SEQUENCE" -> out.addAll(desugarSequence(map));
                case "SWITCH" -> out.add(parseSwitch(map));
                default -> throw new IllegalArgumentException("Unsupported combinator type: " + type);
            }
        }
        return out;
    }

    private static CombinatorSpec.Next parseNext(Map<String, Object> map) {
        String from = SpecParsers.requireIdentifier(map.get("from"), "NEXT.from");
        String to = SpecParsers.requireIdentifier(map.get("to"), "NEXT.to");
        Condition when = map.get("when") != null
                ? Condition.fromMap(SpecParsers.requireObjectMap(map.get("when"), "NEXT.when"))
                : null;
        Map<String, String> contextMap = optionalStringMap(map.get("context_map"), "NEXT.context_map");
        Map<String, Object> setVars = SpecParsers.optionalObjectMap(map, "set_vars", "NEXT.set_vars");
        Double priority = map.get("priority") != null ? SpecParsers.requireFiniteDouble(map.get("priority"), "NEXT.priority") : null;
        boolean allowRevisit = SpecParsers.optionalBoolean(map, "allow_revisit", false, "NEXT.allow_revisit");
        return new CombinatorSpec.Next(from, to, when, contextMap, setVars, priority, allowRevisit);
    }

    private static CombinatorSpec.FanOut parseFanOut(Map<String, Object> map) {
        String from = SpecParsers.requireIdentifier(map.get("from"), "FAN_OUT.from");
        String to = SpecParsers.requireIdentifier(map.get("to"), "FAN_OUT.to");
        String itemsKey = SpecParsers.requireNonBlankString(map.get("items_key"), "FAN_OUT.items_key");
        String itemVar = SpecParsers.optionalNonBlankString(map, "item_var", "FAN_OUT.item_var");
        String indexVar = SpecParsers.optionalNonBlankString(map, "index_var", "FAN_OUT.index_var");
        Map<String, String> itemFieldMap = optionalStringMap(map.get("item_field_map"), "FAN_OUT.item_field_map");
        Condition filter = map.get("filter") != null
                ? Condition.fromMap(SpecParsers.requireObjectMap(map.get("filter"), "FAN_OUT.filter"))
                : null;
        String dedupeBy = SpecParsers.optionalNonBlankString(map, "dedupe_by", "FAN_OUT.dedupe_by");
        String sortBy = SpecParsers.optionalNonBlankString(map, "sort_by", "FAN_OUT.sort_by");
        String sortOrderRaw = SpecParsers.optionalNonBlankString(map, "sort_order", "FAN_OUT.sort_order");
        SortOrder sortOrder = sortOrderRaw != null ? SortOrder.fromWire(sortOrderRaw) : null;
        Integer limit = SpecParsers.optionalIntInRange(map, "limit", 1, Integer.MAX_VALUE, "FAN_OUT.limit");
        Double priority = map.get("priority") != null ? SpecParsers.requireFiniteDouble(map.get("priority"), "FAN_OUT.priority") : null;
        String priorityKey = SpecParsers.optionalNonBlankString(map, "priority_key", "FAN_OUT.priority_key");
        boolean allowRevisit = SpecParsers.optionalBoolean(map, "allow_revisit", false, "FAN_OUT.allow_revisit");
        return new CombinatorSpec.FanOut(
                from, to, itemsKey, itemVar, indexVar, itemFieldMap, filter,
                dedupeBy, sortBy, sortOrder, limit, priority, priorityKey, allowRevisit
        );
    }

    private static CombinatorSpec.Paginate parsePaginate(Map<String, Object> map) {
        String from = SpecParsers.requireIdentifier(map.get("from"), "PAGINATE.from");
        String to = SpecParsers.optionalNonBlankString(map, "to", "PAGINATE.to");
        CombinatorSpec.PaginateMode mode = CombinatorSpec.PaginateMode.valueOf(
                SpecParsers.requireNonBlankString(map.get("mode"), "PAGINATE.mode").toUpperCase(Locale.ROOT)
        );
        String cursorKey = SpecParsers.optionalNonBlankString(map, "cursor_key", "PAGINATE.cursor_key");
        String targetVar = SpecParsers.optionalNonBlankString(map, "target_var", "PAGINATE.target_var");
        String pageVar = SpecParsers.optionalNonBlankString(map, "page_var", "PAGINATE.page_var");
        Integer step = SpecParsers.optionalIntInRange(map, "step", 1, Integer.MAX_VALUE, "PAGINATE.step");
        Condition hasMore = map.get("has_more") != null
                ? Condition.fromMap(SpecParsers.requireObjectMap(map.get("has_more"), "PAGINATE.has_more"))
                : null;
        String hasMoreKey = SpecParsers.optionalNonBlankString(map, "has_more_key", "PAGINATE.has_more_key");
        Condition stopWhen = map.get("stop_when") != null
                ? Condition.fromMap(SpecParsers.requireObjectMap(map.get("stop_when"), "PAGINATE.stop_when"))
                : null;
        int maxPages = SpecParsers.requireIntInRange(map.get("max_pages"), 1, Integer.MAX_VALUE, "PAGINATE.max_pages");
        Double priority = map.get("priority") != null ? SpecParsers.requireFiniteDouble(map.get("priority"), "PAGINATE.priority") : null;
        boolean allowRevisit = SpecParsers.optionalBoolean(map, "allow_revisit", false, "PAGINATE.allow_revisit");
        return new CombinatorSpec.Paginate(
                from, to != null ? to : from, mode, cursorKey, targetVar, pageVar,
                step != null ? step : 1, hasMore, hasMoreKey, stopWhen, maxPages, priority, allowRevisit
        );
    }

    private static List<CombinatorSpec.Next> desugarSequence(Map<String, Object> map) {
        if (!(map.get("steps") instanceof List<?> rawSteps) || rawSteps.size() < 2) {
            throw new IllegalArgumentException("SEQUENCE.steps must contain at least 2 steps");
        }
        List<CombinatorSpec.Next> expanded = new ArrayList<>(rawSteps.size() - 1);
        Map<String, Object> prev = SpecParsers.requireObjectMap(rawSteps.get(0), "SEQUENCE.steps[0]");
        String prevNode = SpecParsers.requireIdentifier(prev.get("node_id"), "SEQUENCE.steps[0].node_id");
        for (int i = 1; i < rawSteps.size(); i++) {
            Map<String, Object> curr = SpecParsers.requireObjectMap(rawSteps.get(i), "SEQUENCE.steps[" + i + "]");
            String currNode = SpecParsers.requireIdentifier(curr.get("node_id"), "SEQUENCE.steps[" + i + "].node_id");
            Condition when = curr.get("when") != null
                    ? Condition.fromMap(SpecParsers.requireObjectMap(curr.get("when"), "SEQUENCE.step.when"))
                    : null;
            Map<String, String> contextMap = optionalStringMap(curr.get("context_map"), "SEQUENCE.step.context_map");
            Map<String, Object> setVars = SpecParsers.optionalObjectMap(curr, "set_vars", "SEQUENCE.step.set_vars");
            Double priority = curr.get("priority") != null ? SpecParsers.requireFiniteDouble(curr.get("priority"), "SEQUENCE.step.priority") : null;
            boolean allowRevisit = SpecParsers.optionalBoolean(curr, "allow_revisit", false, "SEQUENCE.step.allow_revisit");
            expanded.add(new CombinatorSpec.Next(prevNode, currNode, when, contextMap, setVars, priority, allowRevisit));
            prevNode = currNode;
        }
        return expanded;
    }

    private static CombinatorSpec.Switch parseSwitch(Map<String, Object> map) {
        String from = SpecParsers.requireIdentifier(map.get("from"), "SWITCH.from");
        if (!(map.get("branches") instanceof List<?> rawBranches) || rawBranches.isEmpty()) {
            throw new IllegalArgumentException("SWITCH.branches must be a non-empty array");
        }
        List<CombinatorSpec.SwitchBranch> branches = new ArrayList<>(rawBranches.size());
        for (Object item : rawBranches) {
            Map<String, Object> b = SpecParsers.requireObjectMap(item, "SWITCH.branches[]");
            Condition when = b.get("when") != null
                    ? Condition.fromMap(SpecParsers.requireObjectMap(b.get("when"), "SWITCH.branch.when"))
                    : null;
            CombinatorSpec.SwitchAction action = CombinatorSpec.SwitchAction.valueOf(
                    SpecParsers.requireNonBlankString(b.get("action"), "SWITCH.branch.action").toUpperCase(Locale.ROOT)
            );
            String to = SpecParsers.optionalNonBlankString(b, "to", "SWITCH.branch.to");
            Map<String, String> contextMap = optionalStringMap(b.get("context_map"), "SWITCH.branch.context_map");
            Map<String, Object> setVars = SpecParsers.optionalObjectMap(b, "set_vars", "SWITCH.branch.set_vars");
            Double priority = b.get("priority") != null ? SpecParsers.requireFiniteDouble(b.get("priority"), "SWITCH.branch.priority") : null;
            boolean allowRevisit = SpecParsers.optionalBoolean(b, "allow_revisit", false, "SWITCH.branch.allow_revisit");
            branches.add(new CombinatorSpec.SwitchBranch(when, action, to, contextMap, setVars, priority, allowRevisit));
        }
        return new CombinatorSpec.Switch(from, branches);
    }

    private static List<VisitGuardSpec> parseGuards(Object raw, String context) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException(context + " must be an array");
        }
        List<VisitGuardSpec> out = new ArrayList<>(list.size());
        for (Object item : list) {
            out.add(VisitGuardSpec.fromMap(SpecParsers.requireObjectMap(item, context + "[]")));
        }
        return List.copyOf(out);
    }

    private static List<TerminalRuleSpec> parseTerminalRules(Object raw, String context) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException(context + " must be an array");
        }
        List<TerminalRuleSpec> out = new ArrayList<>(list.size());
        for (Object item : list) {
            out.add(TerminalRuleSpec.fromMap(SpecParsers.requireObjectMap(item, context + "[]")));
        }
        return List.copyOf(out);
    }

    private static Map<String, String> optionalStringMap(Object raw, String fieldName) {
        if (raw == null) {
            return Map.of();
        }
        Map<String, Object> obj = SpecParsers.requireObjectMap(raw, fieldName);
        Map<String, String> out = new LinkedHashMap<>(obj.size());
        for (Map.Entry<String, Object> e : obj.entrySet()) {
            out.put(e.getKey(), SpecParsers.requireNonBlankString(e.getValue(), fieldName + "." + e.getKey()));
        }
        return Map.copyOf(out);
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
            default -> throw new IllegalArgumentException(fieldName + " must be a positive integer, got: " + val);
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

    public record Origin(String scheme, String host, int effectivePort) {
        public static Origin fromUri(URI uri) {
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            int effective = port > 0 ? port : ("https".equals(scheme) ? 443 : 80);
            return new Origin(scheme, host, effective);
        }

        public static java.util.Optional<Origin> tryFromUrl(String rawUrl) {
            if (rawUrl == null || rawUrl.isBlank()) {
                return java.util.Optional.empty();
            }
            int schemeSep = rawUrl.indexOf("://");
            if (schemeSep <= 0) {
                return java.util.Optional.empty();
            }
            String scheme = rawUrl.substring(0, schemeSep).toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return java.util.Optional.empty();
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
                return java.util.Optional.empty();
            }
            try {
                URI uri = URI.create(scheme + "://" + authority + "/");
                if (uri.getHost() == null || uri.getHost().isBlank()) {
                    return java.util.Optional.empty();
                }
                return java.util.Optional.of(fromUri(uri));
            } catch (IllegalArgumentException ex) {
                return java.util.Optional.empty();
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
        public NodeSpec(
                String id,
                String url,
                String method,
                Map<String, String> headers,
                long timeoutMs,
                boolean root,
                long intervalMs,
                double priority
        ) {
            this(
                    id, url, method, headers, timeoutMs, root, intervalMs, priority,
                    null, Map.of(), UnresolvedPlaceholderPolicy.EMPTY_STRING,
                    false, false, null, null, List.of(), null, null
            );
        }
    }

    public record TransitionRule(
            String from,
            String to,
            String whenKey,
            Object whenEquals,
            double priority,
            boolean allowRevisit,
            Condition when
    ) {
        public TransitionRule(
                String from,
                String to,
                String whenKey,
                Object whenEquals,
                double priority,
                boolean allowRevisit
        ) {
            this(from, to, whenKey, whenEquals, priority, allowRevisit, null);
        }

        public boolean matches(Map<String, Object> context) {
            if (when != null) {
                return false; // evaluated via ConditionEvaluator in Stage 1.5 engine
            }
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
