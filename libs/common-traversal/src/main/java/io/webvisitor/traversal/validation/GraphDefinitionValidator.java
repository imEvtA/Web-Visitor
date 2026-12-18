package io.webvisitor.traversal.validation;

import io.webvisitor.traversal.condition.Condition;
import io.webvisitor.traversal.guard.VisitGuardSpec;
import io.webvisitor.traversal.model.CombinatorSpec;
import io.webvisitor.traversal.model.FrontierMode;
import io.webvisitor.traversal.model.NavigatorSpec;
import io.webvisitor.traversal.model.SpecParsers;
import io.webvisitor.traversal.model.TraversalBounds;
import io.webvisitor.traversal.model.UnresolvedPlaceholderPolicy;
import io.webvisitor.traversal.model.VisitedPolicy;
import io.webvisitor.traversal.terminal.TerminalRuleSpec;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Validates Stage 1 and Stage 1.5 {@code graph_definition} payloads against {@code docs/stage1_5-traversal.md} §7,
 * preserving 100% backward compatibility with Stage 1 definitions while failing fast on invalid options.
 */
public class GraphDefinitionValidator {

    private static final int MIN_TASK_TIMEOUT_MS = 500;
    private static final Set<String> TOP_LEVEL_KEYS = Set.of(
            "frontier_mode", "visited_policy", "canonicalize_url", "ignored_query_params",
            "max_concurrency", "task_timeout_ms", "bounds", "guards", "terminal_rules",
            "navigator", "nodes", "transitions", "combinators"
    );
    private static final Set<String> NODE_KEYS = Set.of(
            "id", "url", "method", "headers", "timeout_ms", "root", "interval_ms", "priority",
            "body_template", "default_vars", "unresolved_placeholder_policy",
            "terminal", "eager_slot_release", "max_concurrency", "max_visits",
            "guards", "prune_when", "navigator"
    );
    private static final Set<String> TRANSITION_KEYS = Set.of(
            "from", "to", "when_key", "when_equals", "priority", "allow_revisit", "when"
    );
    private static final Set<String> NEXT_KEYS = Set.of(
            "type", "from", "to", "when", "context_map", "set_vars", "priority", "allow_revisit"
    );
    private static final Set<String> FAN_OUT_KEYS = Set.of(
            "type", "from", "to", "items_key", "item_var", "index_var", "item_field_map",
            "filter", "dedupe_by", "sort_by", "sort_order", "limit", "priority", "priority_key", "allow_revisit"
    );
    private static final Set<String> PAGINATE_KEYS = Set.of(
            "type", "from", "to", "mode", "cursor_key", "target_var", "page_var", "step",
            "has_more", "has_more_key", "stop_when", "max_pages", "priority", "allow_revisit"
    );
    private static final Set<String> SEQUENCE_KEYS = Set.of("type", "steps");
    private static final Set<String> SEQUENCE_STEP_KEYS = Set.of(
            "node_id", "when", "context_map", "set_vars", "priority", "allow_revisit"
    );
    private static final Set<String> SWITCH_KEYS = Set.of("type", "from", "branches");
    private static final Set<String> SWITCH_BRANCH_KEYS = Set.of(
            "when", "action", "to", "context_map", "set_vars", "priority", "allow_revisit"
    );

    public void validate(Map<String, Object> graphDefinition) {
        validate(graphDefinition, Map.of());
    }

    public void validate(Map<String, Object> graphDefinition, Map<String, Object> targetPolicy) {
        if (graphDefinition == null) {
            throw new GraphValidationException("graph_definition must not be null");
        }
        Map<String, Object> policy = targetPolicy != null ? targetPolicy : Map.of();
        try {
            validateInternal(graphDefinition, policy);
        } catch (GraphValidationException ex) {
            throw ex;
        } catch (IllegalArgumentException ex) {
            throw new GraphValidationException(ex.getMessage(), ex);
        }
    }

    private void validateInternal(Map<String, Object> def, Map<String, Object> policy) {
        SpecParsers.rejectUnknownKeys(def, TOP_LEVEL_KEYS, "graph_definition");
        String rawFrontier = SpecParsers.optionalNonBlankString(def, "frontier_mode", "graph_definition.frontier_mode");
        if (rawFrontier != null) {
            FrontierMode.fromWire(rawFrontier);
        }

        String rawVisitedPolicy = SpecParsers.optionalNonBlankString(def, "visited_policy", "graph_definition.visited_policy");
        VisitedPolicy visitedPolicy = rawVisitedPolicy != null
                ? VisitedPolicy.fromWire(rawVisitedPolicy)
                : VisitedPolicy.PER_NODE;

        SpecParsers.optionalBoolean(def, "canonicalize_url", visitedPolicy == VisitedPolicy.PER_REQUEST, "graph_definition.canonicalize_url");
        SpecParsers.optionalStringList(def, "ignored_query_params", "graph_definition.ignored_query_params");

        int effectiveMaxConcurrency = resolveMaxConcurrency(def, policy);
        Long effectiveRunTimeoutMs = SpecParsers.optionalLong(policy, "run_timeout_ms", "policy.run_timeout_ms");
        if (effectiveRunTimeoutMs != null && effectiveRunTimeoutMs <= 0) {
            throw new GraphValidationException("policy.run_timeout_ms must be > 0, got: " + effectiveRunTimeoutMs);
        }
        Long effectiveTaskTimeoutMs = resolveAndValidateTaskTimeout(def, policy, effectiveRunTimeoutMs);

        TraversalBounds bounds = TraversalBounds.fromMap(
                SpecParsers.optionalObjectMap(def, "bounds", "graph_definition.bounds")
        );

        List<VisitGuardSpec> graphGuards = parseGuards(def.get("guards"), "graph_definition.guards");
        boolean requiresSameOriginRoot = graphGuards.stream().anyMatch(GraphDefinitionValidator::usesSameOriginAsRoot);

        parseTerminalRules(def.get("terminal_rules"), "graph_definition.terminal_rules");

        if (def.get("navigator") != null) {
            NavigatorSpec.fromMap(SpecParsers.requireObjectMap(def.get("navigator"), "graph_definition.navigator"));
        }

        Map<String, NodeMeta> nodes = parseAndValidateNodes(def.get("nodes"), effectiveMaxConcurrency, effectiveTaskTimeoutMs);
        if (nodes.isEmpty()) {
            throw new GraphValidationException("graph_definition.nodes must not be empty");
        }
        List<NodeMeta> rootNodes = nodes.values().stream().filter(NodeMeta::root).toList();
        if (rootNodes.isEmpty()) {
            throw new GraphValidationException("graph_definition must declare at least one root: true node");
        }

        for (NodeMeta node : nodes.values()) {
            if (node.requiresSameOriginRoot()) {
                requiresSameOriginRoot = true;
            }
        }
        if (requiresSameOriginRoot && rootNodes.stream().noneMatch(r -> isConcreteHttpOriginUrl(r.url()))) {
            throw new GraphValidationException(
                    "OriginScopeGuard.same_origin_as_root requires at least one root node with a valid absolute http/https URL without host placeholders"
            );
        }

        validateTransitions(def.get("transitions"), nodes);
        validateCombinators(def.get("combinators"), nodes, visitedPolicy, bounds.maxFanOutPerTask());
    }

    private static int resolveMaxConcurrency(Map<String, Object> def, Map<String, Object> policy) {
        Integer graphConc = SpecParsers.optionalIntInRange(def, "max_concurrency", 1, 64, "graph_definition.max_concurrency");
        Integer policyConc = SpecParsers.optionalIntInRange(policy, "max_concurrency", 1, 64, "policy.max_concurrency");
        return policyConc != null ? policyConc : (graphConc != null ? graphConc : 1);
    }

    private static Long resolveAndValidateTaskTimeout(
            Map<String, Object> def,
            Map<String, Object> policy,
            Long runTimeoutMs
    ) {
        Long graphTaskTimeout = SpecParsers.optionalLong(def, "task_timeout_ms", "graph_definition.task_timeout_ms");
        Long policyTaskTimeout = SpecParsers.optionalLong(policy, "task_timeout_ms", "policy.task_timeout_ms");
        if (graphTaskTimeout != null) {
            validateTaskTimeoutValue(graphTaskTimeout, "graph_definition.task_timeout_ms", runTimeoutMs);
        }
        if (policyTaskTimeout != null) {
            validateTaskTimeoutValue(policyTaskTimeout, "policy.task_timeout_ms", runTimeoutMs);
        }
        return policyTaskTimeout != null ? policyTaskTimeout : graphTaskTimeout;
    }

    private static void validateTaskTimeoutValue(long value, String fieldName, Long runTimeoutMs) {
        if (value < MIN_TASK_TIMEOUT_MS) {
            throw new GraphValidationException(
                    fieldName + " must be >= " + MIN_TASK_TIMEOUT_MS + ", got: " + value
            );
        }
        if (runTimeoutMs != null && value > runTimeoutMs) {
            throw new GraphValidationException(
                    fieldName + " (" + value + ") must be <= run_timeout_ms (" + runTimeoutMs + ")"
            );
        }
    }

    private static Map<String, NodeMeta> parseAndValidateNodes(
            Object rawNodes,
            int effectiveMaxConcurrency,
            Long effectiveTaskTimeoutMs
    ) {
        if (!(rawNodes instanceof Collection<?> list)) {
            throw new GraphValidationException("graph_definition.nodes must be a non-empty array");
        }
        Map<String, NodeMeta> nodes = new LinkedHashMap<>();
        for (Object item : list) {
            Map<String, Object> map = SpecParsers.requireObjectMap(item, "graph_definition.nodes[]");
            SpecParsers.rejectUnknownKeys(map, NODE_KEYS, "graph_definition.nodes[]");
            String id = SpecParsers.requireIdentifier(map.get("id"), "node.id");
            String url = SpecParsers.requireNonBlankString(map.get("url"), "node.url");
            if (map.get("method") != null) {
                SpecParsers.requireHttpMethod(map.get("method"), "node.method");
            }
            if (map.get("headers") != null) {
                Map<String, Object> headers = SpecParsers.requireObjectMap(map.get("headers"), "node.headers");
                for (Map.Entry<String, Object> h : headers.entrySet()) {
                    SpecParsers.requireNoCrlf(h.getKey(), "node.headers.<key>");
                    String headerVal = SpecParsers.requireNonBlankString(h.getValue(), "node.headers." + h.getKey());
                    SpecParsers.requireNoCrlf(headerVal, "node.headers." + h.getKey());
                }
            }
            Long timeoutMs = SpecParsers.optionalLong(map, "timeout_ms", "node.timeout_ms");
            if (timeoutMs != null && timeoutMs <= 0) {
                throw new GraphValidationException("node.timeout_ms must be > 0 for node '" + id + "'");
            }
            if (timeoutMs != null && effectiveTaskTimeoutMs != null && timeoutMs > effectiveTaskTimeoutMs) {
                throw new GraphValidationException(
                        "node '" + id + "' timeout_ms (" + timeoutMs
                                + ") exceeds task_timeout_ms (" + effectiveTaskTimeoutMs + ")"
                );
            }
            boolean root = SpecParsers.optionalBoolean(map, "root", false, "node.root");
            Long intervalMs = SpecParsers.optionalLong(map, "interval_ms", "node.interval_ms");
            if (intervalMs != null && intervalMs <= 0) {
                throw new GraphValidationException("node.interval_ms must be > 0 for node '" + id + "'");
            }
            if (map.get("priority") != null) {
                SpecParsers.requireFiniteDouble(map.get("priority"), "node.priority");
            }
            if (map.containsKey("body_template") && map.get("body_template") != null
                    && !(map.get("body_template") instanceof String)) {
                throw new GraphValidationException("node.body_template must be a string for node '" + id + "'");
            }
            SpecParsers.optionalObjectMap(map, "default_vars", "node.default_vars");
            String rawPolicy = SpecParsers.optionalNonBlankString(
                    map, "unresolved_placeholder_policy", "node.unresolved_placeholder_policy"
            );
            if (rawPolicy != null) {
                UnresolvedPlaceholderPolicy.fromWire(rawPolicy);
            }
            boolean terminal = SpecParsers.optionalBoolean(map, "terminal", false, "node.terminal");
            boolean eagerSlotRelease = SpecParsers.optionalBoolean(map, "eager_slot_release", false, "node.eager_slot_release");
            if (eagerSlotRelease && !terminal) {
                throw new GraphValidationException(
                        "node '" + id + "' enables eager_slot_release=true without terminal=true"
                );
            }
            Integer nodeMaxConc = SpecParsers.optionalIntInRange(
                    map, "max_concurrency", 1, 64, "node.max_concurrency"
            );
            if (nodeMaxConc != null && nodeMaxConc > effectiveMaxConcurrency) {
                throw new GraphValidationException(
                        "node '" + id + "' max_concurrency (" + nodeMaxConc
                                + ") exceeds max_concurrency (" + effectiveMaxConcurrency + ")"
                );
            }
            SpecParsers.optionalIntInRange(map, "max_visits", 1, Integer.MAX_VALUE, "node.max_visits");
            List<VisitGuardSpec> nodeGuards = parseGuards(map.get("guards"), "node '" + id + "' guards");
            boolean nodeSameOrigin = nodeGuards.stream().anyMatch(GraphDefinitionValidator::usesSameOriginAsRoot);
            if (map.get("prune_when") != null) {
                Condition.fromMap(SpecParsers.requireObjectMap(map.get("prune_when"), "node.prune_when"));
            }
            if (map.get("navigator") != null) {
                if (terminal) {
                    throw new GraphValidationException(
                            "Terminal node '" + id + "' must not attach node.navigator"
                    );
                }
                NavigatorSpec.fromMap(SpecParsers.requireObjectMap(map.get("navigator"), "node.navigator"));
            }

            NodeMeta meta = new NodeMeta(id, url, root, terminal, nodeSameOrigin);
            if (nodes.put(id, meta) != null) {
                throw new GraphValidationException("Duplicate graph node id: " + id);
            }
        }
        return nodes;
    }

    private static void validateTransitions(Object rawTransitions, Map<String, NodeMeta> nodes) {
        if (rawTransitions == null) {
            return;
        }
        if (!(rawTransitions instanceof Collection<?> list)) {
            throw new GraphValidationException("graph_definition.transitions must be an array");
        }
        for (Object item : list) {
            Map<String, Object> map = SpecParsers.requireObjectMap(item, "graph_definition.transitions[]");
            SpecParsers.rejectUnknownKeys(map, TRANSITION_KEYS, "transition");
            String from = SpecParsers.requireIdentifier(map.get("from"), "transition.from");
            String to = SpecParsers.requireIdentifier(map.get("to"), "transition.to");
            assertNodeExists(nodes, from, "transition.from");
            assertNodeExists(nodes, to, "transition.to");
            assertNotTerminalSource(nodes, from, "transition");
            String whenKey = SpecParsers.optionalNonBlankString(map, "when_key", "transition.when_key");
            boolean hasWhenEquals = map.containsKey("when_equals") && map.get("when_equals") != null;
            if (hasWhenEquals && whenKey == null) {
                throw new GraphValidationException("transition.when_equals requires transition.when_key");
            }
            if (map.get("priority") != null) {
                SpecParsers.requireFiniteDouble(map.get("priority"), "transition.priority");
            }
            SpecParsers.optionalBoolean(map, "allow_revisit", false, "transition.allow_revisit");
            if (map.get("when") != null) {
                if (whenKey != null || map.containsKey("when_equals")) {
                    throw new GraphValidationException("transition.when cannot be combined with when_key or when_equals");
                }
                Condition.fromMap(SpecParsers.requireObjectMap(map.get("when"), "transition.when"));
            }
        }
    }

    private static void validateCombinators(
            Object rawCombinators,
            Map<String, NodeMeta> nodes,
            VisitedPolicy visitedPolicy,
            int maxFanOutPerTask
    ) {
        if (rawCombinators == null) {
            return;
        }
        if (!(rawCombinators instanceof Collection<?> list)) {
            throw new GraphValidationException("graph_definition.combinators must be an array");
        }
        for (Object item : list) {
            Map<String, Object> map = SpecParsers.requireObjectMap(item, "graph_definition.combinators[]");
            String type = SpecParsers.requireNonBlankString(map.get("type"), "combinator.type").toUpperCase(Locale.ROOT);
            switch (type) {
                case "NEXT" -> validateNextCombinator(map, nodes);
                case "FAN_OUT" -> validateFanOutCombinator(map, nodes, visitedPolicy, maxFanOutPerTask);
                case "PAGINATE" -> validatePaginateCombinator(map, nodes, visitedPolicy);
                case "SEQUENCE" -> validateSequenceCombinator(map, nodes);
                case "SWITCH" -> validateSwitchCombinator(map, nodes);
                default -> throw new GraphValidationException("Unsupported combinator type: " + type);
            }
        }
    }

    private static void validateNextCombinator(Map<String, Object> map, Map<String, NodeMeta> nodes) {
        SpecParsers.rejectUnknownKeys(map, NEXT_KEYS, "combinator(NEXT)");
        String from = SpecParsers.requireIdentifier(map.get("from"), "NEXT.from");
        String to = SpecParsers.requireIdentifier(map.get("to"), "NEXT.to");
        assertNodeExists(nodes, from, "NEXT.from");
        assertNodeExists(nodes, to, "NEXT.to");
        assertNotTerminalSource(nodes, from, "NEXT");
        if (map.get("when") != null) {
            Condition.fromMap(SpecParsers.requireObjectMap(map.get("when"), "NEXT.when"));
        }
        validateStringMap(map.get("context_map"), "NEXT.context_map");
        SpecParsers.optionalObjectMap(map, "set_vars", "NEXT.set_vars");
        if (map.get("priority") != null) {
            SpecParsers.requireFiniteDouble(map.get("priority"), "NEXT.priority");
        }
        SpecParsers.optionalBoolean(map, "allow_revisit", false, "NEXT.allow_revisit");
    }

    private static void validateFanOutCombinator(
            Map<String, Object> map,
            Map<String, NodeMeta> nodes,
            VisitedPolicy visitedPolicy,
            int maxFanOutPerTask
    ) {
        SpecParsers.rejectUnknownKeys(map, FAN_OUT_KEYS, "combinator(FAN_OUT)");
        String from = SpecParsers.requireIdentifier(map.get("from"), "FAN_OUT.from");
        String to = SpecParsers.requireIdentifier(map.get("to"), "FAN_OUT.to");
        assertNodeExists(nodes, from, "FAN_OUT.from");
        assertNodeExists(nodes, to, "FAN_OUT.to");
        assertNotTerminalSource(nodes, from, "FAN_OUT");

        SpecParsers.requireNonBlankString(map.get("items_key"), "FAN_OUT.items_key");
        String itemVar = SpecParsers.optionalNonBlankString(map, "item_var", "FAN_OUT.item_var");
        SpecParsers.optionalNonBlankString(map, "index_var", "FAN_OUT.index_var");
        Map<String, String> itemFieldMap = validateStringMap(map.get("item_field_map"), "FAN_OUT.item_field_map");
        if (itemVar == null && itemFieldMap.isEmpty()) {
            throw new GraphValidationException("FAN_OUT requires item_var or non-empty item_field_map");
        }
        if (map.get("filter") != null) {
            Condition.fromMap(SpecParsers.requireObjectMap(map.get("filter"), "FAN_OUT.filter"));
        }
        SpecParsers.optionalNonBlankString(map, "dedupe_by", "FAN_OUT.dedupe_by");
        String sortBy = SpecParsers.optionalNonBlankString(map, "sort_by", "FAN_OUT.sort_by");
        String sortOrder = SpecParsers.optionalNonBlankString(map, "sort_order", "FAN_OUT.sort_order");
        if (sortOrder != null) {
            if (sortBy == null) {
                throw new GraphValidationException("FAN_OUT.sort_order requires FAN_OUT.sort_by");
            }
            io.webvisitor.traversal.model.SortOrder.fromWire(sortOrder);
        }
        Integer limit = SpecParsers.optionalIntInRange(map, "limit", 1, Integer.MAX_VALUE, "FAN_OUT.limit");
        if (limit != null && limit > maxFanOutPerTask) {
            throw new GraphValidationException(
                    "FAN_OUT.limit (" + limit + ") exceeds bounds.max_fan_out_per_task (" + maxFanOutPerTask + ")"
            );
        }
        if (map.get("priority") != null) {
            SpecParsers.requireFiniteDouble(map.get("priority"), "FAN_OUT.priority");
        }
        String priorityKey = SpecParsers.optionalNonBlankString(map, "priority_key", "FAN_OUT.priority_key");
        if (map.get("priority") != null && priorityKey != null) {
            throw new GraphValidationException("FAN_OUT cannot specify both priority and priority_key");
        }
        boolean allowRevisit = SpecParsers.optionalBoolean(map, "allow_revisit", false, "FAN_OUT.allow_revisit");
        if (visitedPolicy == VisitedPolicy.PER_NODE && !allowRevisit) {
            throw new GraphValidationException(
                    "FAN_OUT targeting '" + to + "' under visited_policy=PER_NODE requires allow_revisit=true (or switch to visited_policy=PER_REQUEST)"
            );
        }
    }

    private static void validatePaginateCombinator(
            Map<String, Object> map,
            Map<String, NodeMeta> nodes,
            VisitedPolicy visitedPolicy
    ) {
        SpecParsers.rejectUnknownKeys(map, PAGINATE_KEYS, "combinator(PAGINATE)");
        String from = SpecParsers.requireIdentifier(map.get("from"), "PAGINATE.from");
        String to = SpecParsers.optionalNonBlankString(map, "to", "PAGINATE.to");
        if (to == null) {
            to = from;
        } else {
            SpecParsers.requireIdentifier(to, "PAGINATE.to");
        }
        assertNodeExists(nodes, from, "PAGINATE.from");
        assertNodeExists(nodes, to, "PAGINATE.to");
        assertNotTerminalSource(nodes, from, "PAGINATE");
        if (!to.equals(from)) {
            NodeMeta toMeta = nodes.get(to);
            if (toMeta != null && toMeta.terminal()) {
                throw new GraphValidationException(
                        "PAGINATE cannot target terminal node '" + to + "' from '" + from + "'"
                );
            }
        }

        String rawMode = SpecParsers.requireNonBlankString(map.get("mode"), "PAGINATE.mode").toUpperCase(Locale.ROOT);
        CombinatorSpec.PaginateMode mode;
        try {
            mode = CombinatorSpec.PaginateMode.valueOf(rawMode);
        } catch (IllegalArgumentException ex) {
            throw new GraphValidationException("Unsupported PAGINATE.mode: " + rawMode, ex);
        }
        if (mode == CombinatorSpec.PaginateMode.CURSOR) {
            SpecParsers.requireNonBlankString(map.get("cursor_key"), "PAGINATE.cursor_key");
            SpecParsers.requireNonBlankString(map.get("target_var"), "PAGINATE.target_var");
            if (map.get("page_var") != null || map.get("step") != null) {
                throw new GraphValidationException("PAGINATE mode=CURSOR must not specify page_var or step");
            }
        } else {
            SpecParsers.requireNonBlankString(map.get("page_var"), "PAGINATE.page_var");
            SpecParsers.optionalIntInRange(map, "step", 1, Integer.MAX_VALUE, "PAGINATE.step");
            if (map.get("cursor_key") != null || map.get("target_var") != null) {
                throw new GraphValidationException(
                        "PAGINATE mode=PAGE_NUMBER must not specify cursor_key or target_var"
                );
            }
        }
        Condition hasMore = map.get("has_more") != null
                ? Condition.fromMap(SpecParsers.requireObjectMap(map.get("has_more"), "PAGINATE.has_more"))
                : null;
        String hasMoreKey = SpecParsers.optionalNonBlankString(map, "has_more_key", "PAGINATE.has_more_key");
        if (hasMore == null && hasMoreKey == null) {
            throw new GraphValidationException("PAGINATE requires has_more or has_more_key");
        }
        if (map.get("stop_when") != null) {
            Condition.fromMap(SpecParsers.requireObjectMap(map.get("stop_when"), "PAGINATE.stop_when"));
        }
        if (!map.containsKey("max_pages") || map.get("max_pages") == null) {
            throw new GraphValidationException("PAGINATE.max_pages is required and must be >= 1");
        }
        SpecParsers.requireIntInRange(map.get("max_pages"), 1, Integer.MAX_VALUE, "PAGINATE.max_pages");
        if (map.get("priority") != null) {
            SpecParsers.requireFiniteDouble(map.get("priority"), "PAGINATE.priority");
        }
        boolean allowRevisit = SpecParsers.optionalBoolean(map, "allow_revisit", false, "PAGINATE.allow_revisit");
        if (visitedPolicy == VisitedPolicy.PER_NODE && !allowRevisit) {
            throw new GraphValidationException(
                    "PAGINATE targeting '" + to + "' under visited_policy=PER_NODE requires allow_revisit=true (or switch to visited_policy=PER_REQUEST)"
            );
        }
    }

    private static void validateSequenceCombinator(Map<String, Object> map, Map<String, NodeMeta> nodes) {
        SpecParsers.rejectUnknownKeys(map, SEQUENCE_KEYS, "combinator(SEQUENCE)");
        if (!(map.get("steps") instanceof Collection<?> rawSteps) || rawSteps.size() < 2) {
            throw new GraphValidationException("SEQUENCE.steps must contain at least 2 steps");
        }
        int idx = 0;
        int total = rawSteps.size();
        for (Object item : rawSteps) {
            Map<String, Object> step = SpecParsers.requireObjectMap(item, "SEQUENCE.steps[" + idx + "]");
            SpecParsers.rejectUnknownKeys(step, SEQUENCE_STEP_KEYS, "SEQUENCE.steps[" + idx + "]");
            String nodeId = SpecParsers.requireIdentifier(step.get("node_id"), "SEQUENCE.steps[" + idx + "].node_id");
            assertNodeExists(nodes, nodeId, "SEQUENCE.steps[" + idx + "].node_id");
            if (idx == 0) {
                boolean allowRevisit = SpecParsers.optionalBoolean(step, "allow_revisit", false, "SEQUENCE.step.allow_revisit");
                if (step.get("when") != null
                        || step.get("context_map") != null
                        || step.get("set_vars") != null
                        || step.get("priority") != null
                        || allowRevisit) {
                    throw new GraphValidationException(
                            "SEQUENCE.steps[0] must not specify transition fields (when, context_map, set_vars, priority, allow_revisit=true)"
                    );
                }
            }
            if (idx < total - 1) {
                assertNotTerminalSource(nodes, nodeId, "SEQUENCE step " + idx);
            }
            if (step.get("when") != null) {
                Condition.fromMap(SpecParsers.requireObjectMap(step.get("when"), "SEQUENCE.step.when"));
            }
            validateStringMap(step.get("context_map"), "SEQUENCE.step.context_map");
            SpecParsers.optionalObjectMap(step, "set_vars", "SEQUENCE.step.set_vars");
            if (step.get("priority") != null) {
                SpecParsers.requireFiniteDouble(step.get("priority"), "SEQUENCE.step.priority");
            }
            SpecParsers.optionalBoolean(step, "allow_revisit", false, "SEQUENCE.step.allow_revisit");
            idx++;
        }
    }

    private static void validateSwitchCombinator(Map<String, Object> map, Map<String, NodeMeta> nodes) {
        SpecParsers.rejectUnknownKeys(map, SWITCH_KEYS, "combinator(SWITCH)");
        String from = SpecParsers.requireIdentifier(map.get("from"), "SWITCH.from");
        assertNodeExists(nodes, from, "SWITCH.from");
        assertNotTerminalSource(nodes, from, "SWITCH");

        if (!(map.get("branches") instanceof Collection<?> rawBranches) || rawBranches.isEmpty()) {
            throw new GraphValidationException("SWITCH.branches must be a non-empty array");
        }
        boolean seenDefault = false;
        for (Object item : rawBranches) {
            if (seenDefault) {
                throw new GraphValidationException(
                        "SWITCH branch cannot appear after an unconditional default branch"
                );
            }
            Map<String, Object> branch = SpecParsers.requireObjectMap(item, "SWITCH.branches[]");
            SpecParsers.rejectUnknownKeys(branch, SWITCH_BRANCH_KEYS, "SWITCH.branches[]");
            if (branch.get("when") != null) {
                Condition.fromMap(SpecParsers.requireObjectMap(branch.get("when"), "SWITCH.branch.when"));
            } else {
                seenDefault = true;
            }
            String rawAction = SpecParsers.requireNonBlankString(branch.get("action"), "SWITCH.branch.action").toUpperCase(Locale.ROOT);
            CombinatorSpec.SwitchAction action;
            try {
                action = CombinatorSpec.SwitchAction.valueOf(rawAction);
            } catch (IllegalArgumentException ex) {
                throw new GraphValidationException("Unsupported SWITCH.branch.action: " + rawAction, ex);
            }
            String to = SpecParsers.optionalNonBlankString(branch, "to", "SWITCH.branch.to");
            boolean allowRevisit = SpecParsers.optionalBoolean(branch, "allow_revisit", false, "SWITCH.branch.allow_revisit");
            if (action == CombinatorSpec.SwitchAction.ROUTE) {
                SpecParsers.requireIdentifier(to, "SWITCH.branch.to");
                assertNodeExists(nodes, to, "SWITCH.branch.to");
            } else {
                if (to != null) {
                    throw new GraphValidationException("SWITCH.branch.to must be omitted for action=" + action);
                }
                if (branch.get("context_map") != null
                        || branch.get("set_vars") != null
                        || branch.get("priority") != null
                        || allowRevisit) {
                    throw new GraphValidationException(
                            "SWITCH branch with action=" + action
                                    + " must not specify context_map, set_vars, priority, or allow_revisit=true"
                    );
                }
            }
            validateStringMap(branch.get("context_map"), "SWITCH.branch.context_map");
            SpecParsers.optionalObjectMap(branch, "set_vars", "SWITCH.branch.set_vars");
            if (branch.get("priority") != null) {
                SpecParsers.requireFiniteDouble(branch.get("priority"), "SWITCH.branch.priority");
            }
        }
    }

    private static List<VisitGuardSpec> parseGuards(Object rawGuards, String context) {
        if (rawGuards == null) {
            return List.of();
        }
        if (!(rawGuards instanceof Collection<?> list)) {
            throw new GraphValidationException(context + " must be an array");
        }
        List<VisitGuardSpec> out = new ArrayList<>(list.size());
        for (Object item : list) {
            out.add(VisitGuardSpec.fromMap(SpecParsers.requireObjectMap(item, context + "[]")));
        }
        return out;
    }

    private static List<TerminalRuleSpec> parseTerminalRules(Object rawRules, String context) {
        if (rawRules == null) {
            return List.of();
        }
        if (!(rawRules instanceof Collection<?> list)) {
            throw new GraphValidationException(context + " must be an array");
        }
        List<TerminalRuleSpec> out = new ArrayList<>(list.size());
        for (Object item : list) {
            out.add(TerminalRuleSpec.fromMap(SpecParsers.requireObjectMap(item, context + "[]")));
        }
        return out;
    }

    private static Map<String, String> validateStringMap(Object raw, String fieldName) {
        if (raw == null) {
            return Map.of();
        }
        Map<String, Object> obj = SpecParsers.requireObjectMap(raw, fieldName);
        Map<String, String> out = new LinkedHashMap<>(obj.size());
        for (Map.Entry<String, Object> e : obj.entrySet()) {
            out.put(e.getKey(), SpecParsers.requireNonBlankString(e.getValue(), fieldName + "." + e.getKey()));
        }
        return out;
    }

    private static void assertNodeExists(Map<String, NodeMeta> nodes, String nodeId, String role) {
        if (!nodes.containsKey(nodeId)) {
            throw new GraphValidationException(role + " references unknown node id: " + nodeId);
        }
    }

    private static void assertNotTerminalSource(Map<String, NodeMeta> nodes, String nodeId, String context) {
        NodeMeta meta = nodes.get(nodeId);
        if (meta != null && meta.terminal()) {
            throw new GraphValidationException(
                    "Terminal node '" + nodeId + "' cannot be used as source in " + context
            );
        }
    }

    private static boolean usesSameOriginAsRoot(VisitGuardSpec spec) {
        return switch (spec) {
            case VisitGuardSpec.OriginScope origin -> origin.sameOriginAsRoot();
            case VisitGuardSpec.AllOf all -> all.guards().stream().anyMatch(GraphDefinitionValidator::usesSameOriginAsRoot);
            case VisitGuardSpec.AnyOf any -> any.guards().stream().anyMatch(GraphDefinitionValidator::usesSameOriginAsRoot);
            case VisitGuardSpec.Not not -> usesSameOriginAsRoot(not.guard());
            default -> false;
        };
    }

    private static boolean isConcreteHttpOriginUrl(String rawUrl) {
        int schemeSep = rawUrl.indexOf("://");
        if (schemeSep <= 0) {
            return false;
        }
        String scheme = rawUrl.substring(0, schemeSep).toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return false;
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
        if (authority.isBlank()
                || authority.contains("{")
                || authority.contains("}")
                || authority.contains("@")
                || authority.endsWith(":")) {
            return false;
        }
        try {
            URI originUri = URI.create(scheme + "://" + authority + "/");
            if (originUri.getHost() == null || originUri.getHost().isBlank()) {
                return false;
            }
            int port = originUri.getPort();
            return port == -1 || (port >= 1 && port <= 65535);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private record NodeMeta(
            String id,
            String url,
            boolean root,
            boolean terminal,
            boolean requiresSameOriginRoot
    ) {
    }
}
