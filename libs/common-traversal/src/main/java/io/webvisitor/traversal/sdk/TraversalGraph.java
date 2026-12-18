package io.webvisitor.traversal.sdk;

import io.webvisitor.traversal.condition.Condition;
import io.webvisitor.traversal.guard.VisitGuardSpec;
import io.webvisitor.traversal.guard.VisitGuards;
import io.webvisitor.traversal.model.CombinatorSpec;
import io.webvisitor.traversal.model.FrontierMode;
import io.webvisitor.traversal.model.NavigatorMode;
import io.webvisitor.traversal.model.NavigatorSpec;
import io.webvisitor.traversal.model.NodeSpec;
import io.webvisitor.traversal.model.SortOrder;
import io.webvisitor.traversal.model.SpecParsers;
import io.webvisitor.traversal.model.TraversalBounds;
import io.webvisitor.traversal.model.UnresolvedPlaceholderPolicy;
import io.webvisitor.traversal.model.VisitedPolicy;
import io.webvisitor.traversal.terminal.TerminalRuleSpec;
import io.webvisitor.traversal.validation.GraphDefinitionValidator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Type-safe Java Fluent SDK for building and validating Stage 1 / Stage 1.5 {@code graph_definition} maps.
 */
public final class TraversalGraph {

    private static final GraphDefinitionValidator VALIDATOR = new GraphDefinitionValidator();

    private final FrontierMode frontierMode;
    private Integer maxConcurrency;
    private VisitedPolicy visitedPolicy = VisitedPolicy.PER_NODE;
    private Boolean canonicalizeUrl;
    private final List<String> ignoredQueryParams = new ArrayList<>();
    private Long taskTimeoutMs;
    private TraversalBounds bounds = TraversalBounds.defaults();
    private final List<VisitGuardSpec> guards = new ArrayList<>();
    private final List<TerminalRuleSpec> terminalRules = new ArrayList<>();
    private NavigatorSpec navigator;
    private final List<NodeSpec> nodes = new ArrayList<>();
    private final List<CombinatorSpec> combinators = new ArrayList<>();

    private TraversalGraph(FrontierMode frontierMode) {
        this.frontierMode = Objects.requireNonNull(frontierMode, "frontierMode must not be null");
    }

    public static TraversalGraph priority() {
        return new TraversalGraph(FrontierMode.PRIORITY);
    }

    public static TraversalGraph bfs() {
        return new TraversalGraph(FrontierMode.BFS);
    }

    public static TraversalGraph dfs() {
        return new TraversalGraph(FrontierMode.DFS);
    }

    public TraversalGraph maxConcurrency(int maxConcurrency) {
        if (maxConcurrency < 1 || maxConcurrency > 64) {
            throw new IllegalArgumentException("maxConcurrency must be in [1, 64], got: " + maxConcurrency);
        }
        this.maxConcurrency = maxConcurrency;
        return this;
    }

    public TraversalGraph visitedPolicy(VisitedPolicy visitedPolicy) {
        this.visitedPolicy = Objects.requireNonNull(visitedPolicy, "visitedPolicy must not be null");
        return this;
    }

    public TraversalGraph canonicalizeUrl(boolean canonicalizeUrl) {
        this.canonicalizeUrl = canonicalizeUrl;
        return this;
    }

    public TraversalGraph ignoredQueryParams(String... params) {
        for (String param : params) {
            SpecParsers.requireNonBlankString(param, "ignoredQueryParams[]");
            ignoredQueryParams.add(param);
        }
        return this;
    }

    public TraversalGraph taskTimeoutMs(long taskTimeoutMs) {
        if (taskTimeoutMs < 500) {
            throw new IllegalArgumentException("taskTimeoutMs must be >= 500, got: " + taskTimeoutMs);
        }
        this.taskTimeoutMs = taskTimeoutMs;
        return this;
    }

    public TraversalGraph bounds(Consumer<BoundsBuilder> customizer) {
        BoundsBuilder b = new BoundsBuilder(this.bounds);
        customizer.accept(b);
        this.bounds = b.build();
        return this;
    }

    public TraversalGraph guards(Consumer<VisitGuards.Builder> customizer) {
        VisitGuards.Builder b = VisitGuards.builder();
        customizer.accept(b);
        this.guards.addAll(b.build());
        return this;
    }

    public TraversalGraph guard(VisitGuardSpec guard) {
        this.guards.add(Objects.requireNonNull(guard, "guard must not be null"));
        return this;
    }

    public TraversalGraph terminalRule(TerminalRuleSpec rule) {
        this.terminalRules.add(Objects.requireNonNull(rule, "terminalRule must not be null"));
        return this;
    }

    public TraversalGraph navigator(String scriptBody) {
        return navigator(scriptBody, NavigatorMode.REPLACE);
    }

    public TraversalGraph navigator(String scriptBody, NavigatorMode mode) {
        this.navigator = new NavigatorSpec(scriptBody, mode);
        return this;
    }

    public TraversalGraph root(String id, String url) {
        return root(id, url, _ -> {
        });
    }

    public TraversalGraph root(String id, String url, Consumer<NodeBuilder> customizer) {
        NodeBuilder b = new NodeBuilder(id, url, true, false);
        customizer.accept(b);
        this.nodes.add(b.build());
        return this;
    }

    public TraversalGraph node(String id, String url) {
        return node(id, url, _ -> {
        });
    }

    public TraversalGraph node(String id, String url, Consumer<NodeBuilder> customizer) {
        NodeBuilder b = new NodeBuilder(id, url, false, false);
        customizer.accept(b);
        this.nodes.add(b.build());
        return this;
    }

    public TraversalGraph rootTerminal(String id, String url) {
        return rootTerminal(id, url, _ -> {
        });
    }

    public TraversalGraph rootTerminal(String id, String url, Consumer<NodeBuilder> customizer) {
        NodeBuilder b = new NodeBuilder(id, url, true, true);
        customizer.accept(b);
        this.nodes.add(b.build());
        return this;
    }

    public TraversalGraph terminalNode(String id, String url) {
        return terminalNode(id, url, _ -> {
        });
    }

    public TraversalGraph terminalNode(String id, String url, Consumer<NodeBuilder> customizer) {
        NodeBuilder b = new NodeBuilder(id, url, false, true);
        customizer.accept(b);
        this.nodes.add(b.build());
        return this;
    }

    public TraversalGraph next(String from, String to) {
        return next(from, to, _ -> {
        });
    }

    public TraversalGraph next(String from, String to, Consumer<NextBuilder> customizer) {
        NextBuilder b = new NextBuilder(from, to);
        customizer.accept(b);
        this.combinators.add(b.build());
        return this;
    }

    public TraversalGraph fanOut(String from, String to, Consumer<FanOutBuilder> customizer) {
        FanOutBuilder b = new FanOutBuilder(from, to);
        customizer.accept(b);
        this.combinators.add(b.build());
        return this;
    }

    public TraversalGraph paginate(String nodeId, Consumer<PaginateBuilder> customizer) {
        PaginateBuilder b = new PaginateBuilder(nodeId);
        customizer.accept(b);
        this.combinators.add(b.build());
        return this;
    }

    public TraversalGraph sequence(Consumer<SequenceBuilder> customizer) {
        SequenceBuilder b = new SequenceBuilder();
        customizer.accept(b);
        this.combinators.add(b.build());
        return this;
    }

    public TraversalGraph switchBranch(String from, Consumer<SwitchBuilder> customizer) {
        SwitchBuilder b = new SwitchBuilder(from);
        customizer.accept(b);
        this.combinators.add(b.build());
        return this;
    }

    public Map<String, Object> buildDefinition() {
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("frontier_mode", frontierMode.wireValue());
        def.put("visited_policy", visitedPolicy.wireValue());
        if (canonicalizeUrl != null) {
            def.put("canonicalize_url", canonicalizeUrl);
        }
        if (!ignoredQueryParams.isEmpty()) {
            def.put("ignored_query_params", List.copyOf(ignoredQueryParams));
        }
        if (maxConcurrency != null) {
            def.put("max_concurrency", maxConcurrency);
        }
        if (taskTimeoutMs != null) {
            def.put("task_timeout_ms", taskTimeoutMs);
        }
        def.put("bounds", bounds.toMap());
        if (!guards.isEmpty()) {
            def.put("guards", guards.stream().map(VisitGuardSpec::toMap).toList());
        }
        if (!terminalRules.isEmpty()) {
            def.put("terminal_rules", terminalRules.stream().map(TerminalRuleSpec::toMap).toList());
        }
        if (navigator != null) {
            def.put("navigator", navigator.toMap());
        }
        def.put("nodes", nodes.stream().map(NodeSpec::toMap).toList());
        if (!combinators.isEmpty()) {
            def.put("combinators", combinators.stream().map(CombinatorSpec::toMap).toList());
        }
        Map<String, Object> result = Map.copyOf(def);
        VALIDATOR.validate(result);
        return result;
    }

    public static final class BoundsBuilder {
        private int maxDepth;
        private int maxTasksPerRun;
        private Integer maxVisitsPerNode;
        private int maxFanOutPerTask;

        BoundsBuilder(TraversalBounds existing) {
            this.maxDepth = existing.maxDepth();
            this.maxTasksPerRun = existing.maxTasksPerRun();
            this.maxVisitsPerNode = existing.maxVisitsPerNode();
            this.maxFanOutPerTask = existing.maxFanOutPerTask();
        }

        public BoundsBuilder maxDepth(int maxDepth) {
            this.maxDepth = maxDepth;
            return this;
        }

        public BoundsBuilder maxTasksPerRun(int maxTasksPerRun) {
            this.maxTasksPerRun = maxTasksPerRun;
            return this;
        }

        public BoundsBuilder maxVisitsPerNode(int maxVisitsPerNode) {
            this.maxVisitsPerNode = maxVisitsPerNode;
            return this;
        }

        public BoundsBuilder maxFanOutPerTask(int maxFanOutPerTask) {
            this.maxFanOutPerTask = maxFanOutPerTask;
            return this;
        }

        TraversalBounds build() {
            return new TraversalBounds(maxDepth, maxTasksPerRun, maxVisitsPerNode, maxFanOutPerTask);
        }
    }

    public static final class NodeBuilder {
        private final String id;
        private final String url;
        private final boolean root;
        private final boolean terminal;
        private String method;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private Long timeoutMs;
        private Long intervalMs;
        private Double priority;
        private String bodyTemplate;
        private Map<String, Object> defaultVars = Map.of();
        private UnresolvedPlaceholderPolicy unresolvedPlaceholderPolicy;
        private boolean eagerSlotRelease;
        private Integer maxConcurrency;
        private Integer maxVisits;
        private final List<VisitGuardSpec> guards = new ArrayList<>();
        private Condition pruneWhen;
        private NavigatorSpec navigator;

        NodeBuilder(String id, String url, boolean root, boolean terminal) {
            this.id = id;
            this.url = url;
            this.root = root;
            this.terminal = terminal;
        }

        public NodeBuilder method(String method) {
            this.method = method;
            return this;
        }

        public NodeBuilder header(String name, String value) {
            SpecParsers.requireNonBlankString(name, "header.name");
            SpecParsers.requireNoCrlf(name, "header.name");
            SpecParsers.requireNonBlankString(value, "header.value");
            SpecParsers.requireNoCrlf(value, "header.value");
            this.headers.put(name, value);
            return this;
        }

        public NodeBuilder timeoutMs(long timeoutMs) {
            this.timeoutMs = timeoutMs;
            return this;
        }

        public NodeBuilder intervalMs(long intervalMs) {
            this.intervalMs = intervalMs;
            return this;
        }

        public NodeBuilder priority(double priority) {
            this.priority = priority;
            return this;
        }

        public NodeBuilder bodyTemplate(String bodyTemplate) {
            this.bodyTemplate = bodyTemplate;
            return this;
        }

        public NodeBuilder defaultVars(Map<String, Object> defaultVars) {
            this.defaultVars = SpecParsers.copyStringMapAllowNullValues(defaultVars, "node.default_vars");
            return this;
        }

        public NodeBuilder unresolvedPlaceholderPolicy(UnresolvedPlaceholderPolicy policy) {
            this.unresolvedPlaceholderPolicy = policy;
            return this;
        }

        public NodeBuilder eagerSlotRelease(boolean eagerSlotRelease) {
            this.eagerSlotRelease = eagerSlotRelease;
            return this;
        }

        public NodeBuilder maxConcurrency(int maxConcurrency) {
            this.maxConcurrency = maxConcurrency;
            return this;
        }

        public NodeBuilder maxVisits(int maxVisits) {
            this.maxVisits = maxVisits;
            return this;
        }

        public NodeBuilder guards(Consumer<VisitGuards.Builder> customizer) {
            VisitGuards.Builder b = VisitGuards.builder();
            customizer.accept(b);
            this.guards.addAll(b.build());
            return this;
        }

        public NodeBuilder pruneWhen(Condition pruneWhen) {
            this.pruneWhen = pruneWhen;
            return this;
        }

        public NodeBuilder navigator(String scriptBody) {
            return navigator(scriptBody, NavigatorMode.REPLACE);
        }

        public NodeBuilder navigator(String scriptBody, NavigatorMode mode) {
            this.navigator = new NavigatorSpec(scriptBody, mode);
            return this;
        }

        NodeSpec build() {
            return new NodeSpec(
                    id, url, method, headers, timeoutMs, root, intervalMs, priority,
                    bodyTemplate, defaultVars, unresolvedPlaceholderPolicy,
                    terminal, eagerSlotRelease, maxConcurrency, maxVisits,
                    guards, pruneWhen, navigator
            );
        }
    }

    public static final class NextBuilder {
        private final String from;
        private final String to;
        private Condition when;
        private final Map<String, String> contextMap = new LinkedHashMap<>();
        private final Map<String, Object> setVars = new LinkedHashMap<>();
        private Double priority;
        private boolean allowRevisit;

        NextBuilder(String from, String to) {
            this.from = from;
            this.to = to;
        }

        public NextBuilder when(Condition when) {
            this.when = when;
            return this;
        }

        /**
         * Maps {@code sourcePath} into {@code targetVar}; stored on the wire as {@code {targetVar -> sourcePath}}.
         */
        public NextBuilder mapContext(String sourcePath, String targetVar) {
            SpecParsers.requireNonBlankString(sourcePath, "NEXT.context_map.sourcePath");
            SpecParsers.requireNonBlankString(targetVar, "NEXT.context_map.targetVar");
            this.contextMap.put(targetVar, sourcePath);
            return this;
        }

        public NextBuilder setVar(String key, Object value) {
            this.setVars.put(key, value);
            return this;
        }

        public NextBuilder priority(double priority) {
            this.priority = priority;
            return this;
        }

        public NextBuilder allowRevisit(boolean allowRevisit) {
            this.allowRevisit = allowRevisit;
            return this;
        }

        CombinatorSpec.Next build() {
            return new CombinatorSpec.Next(from, to, when, contextMap, setVars, priority, allowRevisit);
        }
    }

    public static final class FanOutBuilder {
        private final String from;
        private final String to;
        private String itemsKey;
        private String itemVar;
        private String indexVar;
        private final Map<String, String> itemFieldMap = new LinkedHashMap<>();
        private Condition filter;
        private String dedupeBy;
        private String sortBy;
        private SortOrder sortOrder;
        private Integer limit;
        private Double priority;
        private String priorityKey;
        private boolean allowRevisit;

        FanOutBuilder(String from, String to) {
            this.from = from;
            this.to = to;
        }

        public FanOutBuilder itemsKey(String itemsKey) {
            this.itemsKey = itemsKey;
            return this;
        }

        public FanOutBuilder itemVar(String itemVar) {
            this.itemVar = itemVar;
            return this;
        }

        public FanOutBuilder indexVar(String indexVar) {
            this.indexVar = indexVar;
            return this;
        }

        /**
         * Maps {@code sourceField} from each item into {@code targetVar}; stored on the wire as {@code {targetVar -> sourceField}}.
         */
        public FanOutBuilder mapItemField(String sourceField, String targetVar) {
            SpecParsers.requireNonBlankString(sourceField, "FAN_OUT.item_field_map.sourceField");
            SpecParsers.requireNonBlankString(targetVar, "FAN_OUT.item_field_map.targetVar");
            this.itemFieldMap.put(targetVar, sourceField);
            return this;
        }

        public FanOutBuilder filter(Condition filter) {
            this.filter = filter;
            return this;
        }

        public FanOutBuilder dedupeBy(String dedupeBy) {
            this.dedupeBy = dedupeBy;
            return this;
        }

        public FanOutBuilder sortBy(String sortBy, SortOrder sortOrder) {
            this.sortBy = sortBy;
            this.sortOrder = sortOrder;
            return this;
        }

        public FanOutBuilder limit(int limit) {
            this.limit = limit;
            return this;
        }

        public FanOutBuilder priority(double priority) {
            this.priority = priority;
            return this;
        }

        public FanOutBuilder priorityKey(String priorityKey) {
            this.priorityKey = priorityKey;
            return this;
        }

        public FanOutBuilder allowRevisit(boolean allowRevisit) {
            this.allowRevisit = allowRevisit;
            return this;
        }

        CombinatorSpec.FanOut build() {
            return new CombinatorSpec.FanOut(
                    from, to, itemsKey, itemVar, indexVar, itemFieldMap,
                    filter, dedupeBy, sortBy, sortOrder, limit, priority, priorityKey, allowRevisit
            );
        }
    }

    public static final class PaginateBuilder {
        private final String from;
        private String to;
        private CombinatorSpec.PaginateMode mode = CombinatorSpec.PaginateMode.CURSOR;
        private String cursorKey;
        private String targetVar;
        private String pageVar;
        private int step = 1;
        private Condition hasMore;
        private String hasMoreKey;
        private Condition stopWhen;
        private int maxPages = 10;
        private Double priority;
        private boolean allowRevisit;

        PaginateBuilder(String nodeId) {
            this.from = nodeId;
            this.to = nodeId;
        }

        public PaginateBuilder to(String to) {
            this.to = to;
            return this;
        }

        public PaginateBuilder cursorMode(String cursorKey, String targetVar) {
            this.mode = CombinatorSpec.PaginateMode.CURSOR;
            this.cursorKey = cursorKey;
            this.targetVar = targetVar;
            this.pageVar = null;
            this.step = 1;
            return this;
        }

        public PaginateBuilder pageNumberMode(String pageVar, int step) {
            this.mode = CombinatorSpec.PaginateMode.PAGE_NUMBER;
            this.pageVar = pageVar;
            this.step = step;
            this.cursorKey = null;
            this.targetVar = null;
            return this;
        }

        public PaginateBuilder hasMore(Condition hasMore) {
            this.hasMore = hasMore;
            return this;
        }

        public PaginateBuilder hasMoreKey(String hasMoreKey) {
            this.hasMoreKey = hasMoreKey;
            return this;
        }

        public PaginateBuilder stopWhen(Condition stopWhen) {
            this.stopWhen = stopWhen;
            return this;
        }

        public PaginateBuilder maxPages(int maxPages) {
            this.maxPages = maxPages;
            return this;
        }

        public PaginateBuilder priority(double priority) {
            this.priority = priority;
            return this;
        }

        public PaginateBuilder allowRevisit(boolean allowRevisit) {
            this.allowRevisit = allowRevisit;
            return this;
        }

        CombinatorSpec.Paginate build() {
            return new CombinatorSpec.Paginate(
                    from, to, mode, cursorKey, targetVar, pageVar, step,
                    hasMore, hasMoreKey, stopWhen, maxPages, priority, allowRevisit
            );
        }
    }

    public static final class SequenceBuilder {
        private final List<CombinatorSpec.SequenceStep> steps = new ArrayList<>();

        public SequenceBuilder step(String nodeId) {
            steps.add(new CombinatorSpec.SequenceStep(nodeId, null, Map.of(), Map.of(), null, false));
            return this;
        }

        public SequenceBuilder step(String nodeId, Condition when) {
            steps.add(new CombinatorSpec.SequenceStep(nodeId, when, Map.of(), Map.of(), null, false));
            return this;
        }

        public SequenceBuilder step(
                String nodeId,
                Condition when,
                Map<String, String> contextMap,
                Map<String, Object> setVars,
                Double priority,
                boolean allowRevisit
        ) {
            steps.add(new CombinatorSpec.SequenceStep(nodeId, when, contextMap, setVars, priority, allowRevisit));
            return this;
        }

        CombinatorSpec.Sequence build() {
            return new CombinatorSpec.Sequence(steps);
        }
    }

    public static final class SwitchBuilder {
        private final String from;
        private final List<CombinatorSpec.SwitchBranch> branches = new ArrayList<>();

        SwitchBuilder(String from) {
            this.from = from;
        }

        public SwitchBuilder routeWhen(Condition when, String to) {
            if (when == null) {
                throw new IllegalArgumentException(
                        "routeWhen requires a non-null condition (use otherwiseRoute(to) for the default branch)"
                );
            }
            branches.add(new CombinatorSpec.SwitchBranch(
                    when, CombinatorSpec.SwitchAction.ROUTE, to, Map.of(), Map.of(), null, false
            ));
            return this;
        }

        public SwitchBuilder otherwiseRoute(String to) {
            branches.add(new CombinatorSpec.SwitchBranch(
                    null, CombinatorSpec.SwitchAction.ROUTE, to, Map.of(), Map.of(), null, false
            ));
            return this;
        }

        public SwitchBuilder pruneWhen(Condition when) {
            branches.add(new CombinatorSpec.SwitchBranch(
                    when, CombinatorSpec.SwitchAction.PRUNE_SUBTREE, null, Map.of(), Map.of(), null, false
            ));
            return this;
        }

        public SwitchBuilder otherwisePrune() {
            branches.add(new CombinatorSpec.SwitchBranch(
                    null, CombinatorSpec.SwitchAction.PRUNE_SUBTREE, null, Map.of(), Map.of(), null, false
            ));
            return this;
        }

        public SwitchBuilder completeRunWhen(Condition when) {
            branches.add(new CombinatorSpec.SwitchBranch(
                    when, CombinatorSpec.SwitchAction.COMPLETE_RUN, null, Map.of(), Map.of(), null, false
            ));
            return this;
        }

        public SwitchBuilder otherwiseCompleteRun() {
            branches.add(new CombinatorSpec.SwitchBranch(
                    null, CombinatorSpec.SwitchAction.COMPLETE_RUN, null, Map.of(), Map.of(), null, false
            ));
            return this;
        }

        CombinatorSpec.Switch build() {
            return new CombinatorSpec.Switch(from, branches);
        }
    }
}
