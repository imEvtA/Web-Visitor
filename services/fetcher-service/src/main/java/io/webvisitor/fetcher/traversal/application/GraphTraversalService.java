package io.webvisitor.fetcher.traversal.application;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.contracts.events.ParsedDataEvent;
import io.webvisitor.contracts.util.UuidV7;
import io.webvisitor.fetcher.classifier.domain.ResponseClassifierPort;
import io.webvisitor.fetcher.http.adapter.SafeAddressValidator;
import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import io.webvisitor.fetcher.http.domain.HttpClientPort;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.fetcher.traversal.domain.GraphConfig;
import io.webvisitor.fetcher.traversal.domain.TraversalTask;
import io.webvisitor.fetcher.traversal.guard.TerminalRuleEvaluator;
import io.webvisitor.fetcher.traversal.guard.VisitGuardEvaluator;
import io.webvisitor.fetcher.traversal.guard.VisitGuardRegistry;
import io.webvisitor.fetcher.traversal.navigator.GraalJsNavigatorRunner;
import io.webvisitor.traversal.command.TraversalCommand;
import io.webvisitor.traversal.condition.ConditionContext;
import io.webvisitor.traversal.condition.ConditionEvaluator;
import io.webvisitor.traversal.guard.VertexCandidate;
import io.webvisitor.traversal.guard.VisitDecision;
import io.webvisitor.traversal.guard.VisitGuardSpec;
import io.webvisitor.traversal.model.NavigatorMode;
import io.webvisitor.traversal.model.NavigatorSpec;
import io.webvisitor.traversal.model.VisitedPolicy;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Orchestrates both Stage 1 flat-context 3-color FSM traversal and Stage 1.5 hybrid stackframe traversal
 * (parallel {@code max_concurrency}, {@code PRIORITY}/{@code BFS}/{@code DFS}, {@code PER_NODE}/{@code PER_REQUEST},
 * stage-partitioned {@code VisitGuard}, {@code TerminalRule}, {@code GraphPruning}, Layer-1 combinators,
 * and Layer-2 {@code GraalJS} navigator).
 */
@Service
public class GraphTraversalService {

    private static final Logger log = LoggerFactory.getLogger(GraphTraversalService.class);

    private final GraphCache graphCache;
    private final FsmStatePort fsmStatePort;
    private final HttpClientPort httpClientPort;
    private final ResponseClassifierPort responseClassifierPort;
    private final Duration fsmTtl;
    private final long defaultRunTimeoutMs;
    private final Executor drainExecutor;
    private final ExecutorService ownedExecutor;
    private final MeterRegistry meterRegistry;
    private final VisitGuardEvaluator guardEvaluator;
    private final TerminalRuleEvaluator terminalEvaluator;
    private final CombinatorEngine combinatorEngine;
    private final GraalJsNavigatorRunner navigatorRunner;

    private final ConcurrentHashMap<String, ReentrantLock> targetLocks = new ConcurrentHashMap<>();
    private final Set<String> activeDrains = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, AtomicInteger> activeWorkersByRun = new ConcurrentHashMap<>();
    private final Set<String> abortedRuns = ConcurrentHashMap.newKeySet();

    @Autowired
    public GraphTraversalService(
            GraphCache graphCache,
            FsmStatePort fsmStatePort,
            HttpClientPort httpClientPort,
            ResponseClassifierPort responseClassifierPort,
            VisitGuardRegistry guardRegistry,
            GraalJsNavigatorRunner navigatorRunner,
            MeterRegistry meterRegistry,
            @Value("${fetcher.fsm.ttl-seconds:3600}") long fsmTtlSeconds,
            @Value("${fetcher.traversal.default-run-timeout-ms:15000}") long defaultRunTimeoutMs
    ) {
        this(
                graphCache,
                fsmStatePort,
                httpClientPort,
                responseClassifierPort,
                fsmTtlSeconds,
                defaultRunTimeoutMs,
                Executors.newVirtualThreadPerTaskExecutor(),
                true,
                guardRegistry != null ? guardRegistry : new VisitGuardRegistry(),
                navigatorRunner != null ? navigatorRunner : new GraalJsNavigatorRunner(),
                meterRegistry != null ? meterRegistry : new SimpleMeterRegistry()
        );
    }

    public GraphTraversalService(
            GraphCache graphCache,
            FsmStatePort fsmStatePort,
            HttpClientPort httpClientPort,
            ResponseClassifierPort responseClassifierPort,
            long fsmTtlSeconds,
            long defaultRunTimeoutMs
    ) {
        this(
                graphCache,
                fsmStatePort,
                httpClientPort,
                responseClassifierPort,
                fsmTtlSeconds,
                defaultRunTimeoutMs,
                Executors.newVirtualThreadPerTaskExecutor(),
                true,
                new VisitGuardRegistry(),
                new GraalJsNavigatorRunner(),
                new SimpleMeterRegistry()
        );
    }

    GraphTraversalService(
            GraphCache graphCache,
            FsmStatePort fsmStatePort,
            HttpClientPort httpClientPort,
            ResponseClassifierPort responseClassifierPort,
            long fsmTtlSeconds,
            long defaultRunTimeoutMs,
            Executor drainExecutor
    ) {
        this(
                graphCache,
                fsmStatePort,
                httpClientPort,
                responseClassifierPort,
                fsmTtlSeconds,
                defaultRunTimeoutMs,
                drainExecutor,
                false,
                new VisitGuardRegistry(),
                new GraalJsNavigatorRunner(),
                new SimpleMeterRegistry()
        );
    }

    private GraphTraversalService(
            GraphCache graphCache,
            FsmStatePort fsmStatePort,
            HttpClientPort httpClientPort,
            ResponseClassifierPort responseClassifierPort,
            long fsmTtlSeconds,
            long defaultRunTimeoutMs,
            Executor drainExecutor,
            boolean ownsExecutor,
            VisitGuardRegistry guardRegistry,
            GraalJsNavigatorRunner navigatorRunner,
            MeterRegistry meterRegistry
    ) {
        if (fsmTtlSeconds <= 0) {
            throw new IllegalArgumentException("fetcher.fsm.ttl-seconds must be > 0, got: " + fsmTtlSeconds);
        }
        if (defaultRunTimeoutMs <= 0) {
            throw new IllegalArgumentException("fetcher.traversal.default-run-timeout-ms must be > 0, got: " + defaultRunTimeoutMs);
        }
        this.graphCache = graphCache;
        this.fsmStatePort = fsmStatePort;
        this.httpClientPort = httpClientPort;
        this.responseClassifierPort = responseClassifierPort;
        this.fsmTtl = Duration.ofSeconds(fsmTtlSeconds);
        this.defaultRunTimeoutMs = defaultRunTimeoutMs;
        this.drainExecutor = drainExecutor;
        this.ownedExecutor = ownsExecutor && drainExecutor instanceof ExecutorService es ? es : null;
        this.navigatorRunner = navigatorRunner;
        this.meterRegistry = meterRegistry;
        this.guardEvaluator = new VisitGuardEvaluator(
                guardRegistry,
                new SafeAddressValidator(),
                navigatorRunner::evaluateGuard
        );
        this.terminalEvaluator = new TerminalRuleEvaluator(navigatorRunner::evaluateTerminal);
        this.combinatorEngine = new CombinatorEngine();
    }

    public void onGraphUpdate(GraphUpdateEvent event) {
        GraphConfig config = GraphConfig.fromEvent(event, defaultRunTimeoutMs);
        graphCache.put(config);
    }

    public void onGraphTombstone(String targetId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalArgumentException("targetId must not be null or blank");
        }
        graphCache.remove(targetId);
        targetLocks.remove(targetId);
    }

    @Scheduled(fixedDelayString = "${fetcher.traversal.poll-interval-ms:250}")
    public void tickRootTriggers() {
        for (GraphConfig config : graphCache.all()) {
            if (config.targetStatus() != TargetStatus.ACTIVE) {
                continue;
            }
            if (config.hasStage15Features()) {
                tickRootStage15(config);
            } else {
                tickRootLegacy(config);
            }
        }
    }

    private void tickRootLegacy(GraphConfig config) {
        List<GraphConfig.NodeSpec> roots = config.rootNodes();
        if (roots.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        try {
            String runIdToDrain = null;
            Duration runTtl = effectiveRunTtl(config);
            Duration stateTtl = effectiveStateTtl(config);
            ReentrantLock lock = lockFor(config.targetId());
            lock.lock();
            try {
                String candidateRunId = UuidV7.randomUuidString();
                boolean started = fsmStatePort.tryStartRun(
                        config.targetId(),
                        candidateRunId,
                        Map.of(),
                        now,
                        config.defaultIntervalMs(),
                        now + config.runTimeoutMs(),
                        stateTtl
                );
                if (started) {
                    runIdToDrain = candidateRunId;
                    for (GraphConfig.NodeSpec root : roots) {
                        fsmStatePort.setNodeColor(config.targetId(), runIdToDrain, root.id(), NodeColor.WHITE, runTtl);
                        fsmStatePort.enqueueNode(config.targetId(), runIdToDrain, root.id(), root.priority(), runTtl);
                    }
                } else {
                    Optional<FsmStatePort.FsmSnapshot> existing = fsmStatePort.getFsmState(config.targetId());
                    if (existing.isPresent()
                            && existing.get().status() == FsmStatePort.RunStatus.IN_PROGRESS
                            && !fsmStatePort.isQueueEmpty(config.targetId(), existing.get().runId())) {
                        runIdToDrain = existing.get().runId();
                    }
                }
            } finally {
                lock.unlock();
            }
            if (runIdToDrain != null) {
                dispatchDrainLegacy(config, runIdToDrain);
            }
        } catch (Exception ex) {
            log.warn("Root trigger tick failed for target '{}': {}", config.targetId(), ex.getMessage(), ex);
        }
    }

    private void tickRootStage15(GraphConfig config) {
        List<GraphConfig.NodeSpec> roots = config.rootNodes();
        if (roots.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        Duration runTtl = effectiveRunTtl(config);
        Duration stateTtl = effectiveStateTtl(config);
        List<String> allNodeIds = List.copyOf(config.nodes().keySet());
        String runIdToDispatch = null;
        try {
            ReentrantLock lock = lockFor(config.targetId());
            lock.lock();
            try {
                String candidateRunId = UuidV7.randomUuidString();
                FsmStatePort.StartRunResult startRes = fsmStatePort.tryStartRunV2(
                        config.targetId(),
                        candidateRunId,
                        now,
                        config.defaultIntervalMs(),
                        now + config.runTimeoutMs(),
                        stateTtl
                );
                if (startRes.started()) {
                    if (startRes.supersededRunId() != null) {
                        abortedRuns.remove(config.targetId() + ":" + startRes.supersededRunId());
                        fsmStatePort.cleanupRunKeys(config.targetId(), startRes.supersededRunId(), allNodeIds);
                    }
                    runIdToDispatch = candidateRunId;
                    for (GraphConfig.NodeSpec root : roots) {
                        Map<String, Object> frame = new LinkedHashMap<>(root.defaultVars());
                        Optional<String> rootUrlOpt = UrlTemplateRenderer.renderUrl(
                                root.url(), frame, null, root.unresolvedPlaceholderPolicy()
                        );
                        if (rootUrlOpt.isEmpty()) {
                            continue;
                        }
                        URI rootUri = URI.create(rootUrlOpt.get());
                        if (config.canonicalizeUrl()) {
                            rootUri = UrlCanonicalizer.canonicalize(rootUri, config.ignoredQueryParams());
                        }
                        String rootBody = root.bodyTemplate() != null
                                ? UrlTemplateRenderer.renderTemplate(root.bodyTemplate(), frame, root.unresolvedPlaceholderPolicy(), false).orElse(null)
                                : null;
                        String visitKey = computeVisitKey(config, root, frame, rootUri, rootBody);
                        boolean knownTerminal = root.terminal()
                                || config.isStructurallyTerminal(root.id())
                                || terminalEvaluator.isPreFetchTerminal(
                                        config.terminalRules(),
                                        rootUri,
                                        new ConditionContext(Map.of(), frame, Map.of(), Map.of(),
                                                Map.of("depth", 0, "attempt", 1, "url", rootUri.toString(),
                                                        "host", rootUri.getHost() != null ? rootUri.getHost() : "",
                                                        "path", rootUri.getRawPath() != null && !rootUri.getRawPath().isEmpty() ? rootUri.getRawPath() : "/"))
                                );
                        TraversalTask task = new TraversalTask(
                                UuidV7.randomUuidString(),
                                runIdToDispatch,
                                root.id(),
                                null,
                                null,
                                0,
                                root.priority(),
                                0L,
                                1,
                                knownTerminal,
                                false,
                                visitKey,
                                frame,
                                null
                        );
                        fsmStatePort.enqueueTask(
                                config.targetId(),
                                task,
                                config.frontierMode(),
                                config.bounds().maxTasksPerRun(),
                                runTtl
                        );
                    }
                } else {
                    Optional<FsmStatePort.FsmSnapshot> existing = fsmStatePort.getFsmState(config.targetId());
                    if (existing.isPresent() && existing.get().status() == FsmStatePort.RunStatus.IN_PROGRESS) {
                        String existingRunId = existing.get().runId();
                        List<String> reaped = fsmStatePort.reapTimedOutTasks(
                                config.targetId(), existingRunId, now, config.maxConcurrency(), runTtl
                        );
                        if (!reaped.isEmpty()) {
                            log.warn("Reaped {} timed-out tasks for target '{}' run '{}'",
                                    reaped.size(), config.targetId(), existingRunId);
                        }
                        if (!fsmStatePort.isRunQueueEmpty(config.targetId(), existingRunId, allNodeIds)) {
                            runIdToDispatch = existingRunId;
                        } else {
                            fsmStatePort.completeIfIdleV2(config.targetId(), existingRunId, allNodeIds, now, stateTtl);
                        }
                    }
                }
            } finally {
                lock.unlock();
            }

            if (runIdToDispatch != null) {
                dispatchStage15Slots(config, runIdToDispatch);
            }
        } catch (Exception ex) {
            log.warn("Stage 1.5 root trigger tick failed for target '{}': {}", config.targetId(), ex.getMessage(), ex);
        }
    }

    public void onParsedData(ParsedDataEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("ParsedDataEvent must not be null");
        }
        requireKeySegment(event.targetId(), "target_id");
        requireKeySegment(event.nodeId(), "node_id");
        if (event.traceId() == null || event.traceId().isBlank()) {
            throw new IllegalArgumentException("ParsedDataEvent trace_id must not be null or blank");
        }
        Optional<GraphConfig> configOpt = graphCache.get(event.targetId());
        if (configOpt.isEmpty() || configOpt.get().targetStatus() != TargetStatus.ACTIVE) {
            return;
        }
        GraphConfig config = configOpt.get();
        if (config.hasStage15Features()) {
            onParsedDataStage15(config, event);
        } else {
            onParsedDataLegacy(config, event);
        }
    }

    private void onParsedDataLegacy(GraphConfig config, ParsedDataEvent event) {
        Duration runTtl = effectiveRunTtl(config);
        Duration stateTtl = effectiveStateTtl(config);
        String runIdToDrain = null;
        ReentrantLock lock = lockFor(config.targetId());
        lock.lock();
        try {
            Optional<FsmStatePort.FsmSnapshot> stateOpt = fsmStatePort.getFsmState(config.targetId());
            if (stateOpt.isEmpty() || stateOpt.get().status() != FsmStatePort.RunStatus.IN_PROGRESS) {
                return;
            }
            FsmStatePort.FsmSnapshot state = stateOpt.get();
            String runId = state.runId();

            if (!fsmStatePort.consumeTrace(config.targetId(), runId, event.traceId(), event.nodeId())) {
                return;
            }

            fsmStatePort.setNodeColor(config.targetId(), runId, event.nodeId(), NodeColor.BLACK, runTtl);

            Map<String, Object> transitionData = event.transitionData() != null ? event.transitionData() : Map.of();
            Map<String, Object> mergedContext = new LinkedHashMap<>(state.context());
            mergedContext.putAll(transitionData);

            long nextTimeout = System.currentTimeMillis() + config.runTimeoutMs();
            if (!fsmStatePort.updateContext(config.targetId(), runId, mergedContext, nextTimeout, stateTtl)) {
                return;
            }

            boolean enqueuedAny = false;
            for (GraphConfig.TransitionRule rule : config.outgoingFrom(event.nodeId())) {
                if (!rule.matches(transitionData)) {
                    continue;
                }
                NodeColor targetColor = fsmStatePort.getNodeColor(config.targetId(), runId, rule.to());
                if (targetColor == NodeColor.WHITE || (targetColor == NodeColor.BLACK && rule.allowRevisit())) {
                    fsmStatePort.enqueueNode(config.targetId(), runId, rule.to(), rule.priority(), runTtl);
                    enqueuedAny = true;
                }
            }

            if (enqueuedAny || !fsmStatePort.isQueueEmpty(config.targetId(), runId)) {
                runIdToDrain = runId;
            } else {
                fsmStatePort.completeIfIdle(config.targetId(), runId, System.currentTimeMillis(), stateTtl);
            }
        } finally {
            lock.unlock();
        }
        if (runIdToDrain != null) {
            dispatchDrainLegacy(config, runIdToDrain);
        }
    }

    private void onParsedDataStage15(GraphConfig config, ParsedDataEvent event) {
        Duration runTtl = effectiveRunTtl(config);
        Duration stateTtl = effectiveStateTtl(config);
        List<String> allNodeIds = List.copyOf(config.nodes().keySet());
        String targetId = config.targetId();

        Optional<FsmStatePort.FsmSnapshot> stateOpt = fsmStatePort.getFsmState(targetId);
        if (stateOpt.isEmpty() || stateOpt.get().status() != FsmStatePort.RunStatus.IN_PROGRESS) {
            return;
        }
        String runId = stateOpt.get().runId();
        if (isRunAborted(targetId, runId)) {
            return;
        }

        // Strict atomic ZREM == 1 gate eliminates double-decrement on late/eager-released events
        Optional<TraversalTask> taskOpt = fsmStatePort.releaseInflightTask(
                targetId, runId, event.traceId(), event.nodeId(), true, true, runTtl
        );
        if (taskOpt.isEmpty()) {
            return;
        }
        TraversalTask task = taskOpt.get();
        GraphConfig.NodeSpec node = config.nodes().get(task.nodeId());
        if (node == null) {
            fsmStatePort.completeIfIdleV2(targetId, runId, allNodeIds, System.currentTimeMillis(), stateTtl);
            return;
        }

        Map<String, Object> transitionData = event.transitionData() != null ? event.transitionData() : Map.of();
        Map<String, Object> shared = fsmStatePort.getSharedContext(targetId, runId);
        URI currentUri = safeResolveTaskUri(node, task, shared).orElse(null);
        Map<String, Object> meta = buildMetaMap(task, currentUri, 200);
        ConditionContext condCtx = new ConditionContext(transitionData, task.frameContext(), shared, Map.of(), meta);

        // POST_PARSE VisitGuards
        List<VisitGuardSpec> allGuards = combinedGuards(config, node);
        VertexCandidate postCandidate = new VertexCandidate(
                targetId, runId, task.nodeId(), task.parentNodeId(), task.depth(),
                node.method(), currentUri, node.headers(), task.frameContext(), shared, transitionData, null
        );
        VisitDecision postGuardDecision = guardEvaluator.evaluateAll(
                allGuards, VisitGuardEvaluator.Stage.POST_PARSE, postCandidate, config.rootOrigins()
        );
        if (postGuardDecision.action() == VisitDecision.Action.ABORT_RUN) {
            abortRun(config, runId, postGuardDecision.reasonCode());
            return;
        }
        if (postGuardDecision.action() == VisitDecision.Action.SKIP) {
            recordGuardSkipped(targetId, task.nodeId(), "post_parse", postGuardDecision.reasonCode());
            fsmStatePort.completeIfIdleV2(targetId, runId, allNodeIds, System.currentTimeMillis(), stateTtl);
            dispatchStage15Slots(config, runId);
            return;
        }

        // TerminalRule & pruneWhen
        boolean terminal = task.knownTerminal()
                || config.isStructurallyTerminal(task.nodeId())
                || task.depth() >= config.bounds().maxDepth()
                || terminalEvaluator.isPostParseTerminal(config.terminalRules(), currentUri, condCtx);
        if (terminal) {
            fsmStatePort.completeIfIdleV2(targetId, runId, allNodeIds, System.currentTimeMillis(), stateTtl);
            dispatchStage15Slots(config, runId);
            return;
        }
        if (node.pruneWhen() != null && ConditionEvaluator.evaluate(node.pruneWhen(), condCtx)) {
            recordPruningMetric(targetId, task.nodeId(), "PRUNE_SUBTREE");
            fsmStatePort.completeIfIdleV2(targetId, runId, allNodeIds, System.currentTimeMillis(), stateTtl);
            dispatchStage15Slots(config, runId);
            return;
        }

        // Collect commands from Layer 1 combinators and/or Layer 2 GraalJS navigator
        List<TraversalCommand> rawCommands = new ArrayList<>();
        NavigatorSpec effectiveNav = config.effectiveNavigator(task.nodeId());
        if (effectiveNav == null || effectiveNav.mode() == NavigatorMode.APPEND) {
            rawCommands.addAll(combinatorEngine.evaluateCombinators(
                    config, task.nodeId(), task.frameContext(), shared, transitionData, meta
            ));
        }
        if (effectiveNav != null) {
            FsmStatePort.RunStats stats = fsmStatePort.getRunStats(targetId, runId, task.nodeId(), allNodeIds);
            Map<String, Object> navCtx = new LinkedHashMap<>();
            navCtx.put("targetId", targetId);
            navCtx.put("runId", runId);
            navCtx.put("taskId", task.taskId());
            navCtx.put("parentTaskId", task.parentTaskId());
            navCtx.put("nodeId", task.nodeId());
            navCtx.put("url", currentUri != null ? currentUri.toString() : "");
            navCtx.put("depth", task.depth());
            navCtx.put("attempt", task.attempt());
            navCtx.put("frame", task.frameContext());
            navCtx.put("shared", shared);
            navCtx.put("transitionData", transitionData);
            navCtx.put("stats", Map.of(
                    "taskCount", stats.taskCount(),
                    "nodeVisits", stats.nodeVisits(),
                    "queueSize", stats.queueSize(),
                    "inFlightCount", stats.inFlightCount()
            ));
            GraalJsNavigatorRunner.NavigatorResult navRes = navigatorRunner.navigate(effectiveNav.scriptBody(), navCtx);
            if (isRunAborted(targetId, runId)) {
                return;
            }
            if (navRes.success()) {
                rawCommands.addAll(navRes.commands());
            } else {
                log.warn("Navigator JS failed ({}) for target '{}' node '{}': {}",
                        navRes.errorReason(), targetId, task.nodeId(), navRes.errorMessage());
            }
        }

        CombinatorEngine.ReducedCommands reduced = combinatorEngine.reduce(rawCommands);
        if (reduced.abortRun() != null) {
            abortRun(config, runId, VisitDecision.ReasonCode.CUSTOM_JS);
            return;
        }
        for (TraversalCommand.SetSharedCommand setShared : reduced.sharedUpdates()) {
            fsmStatePort.putShared(targetId, runId, setShared.key(), setShared.value(), runTtl);
        }
        if (reduced.completeRun() != null) {
            fsmStatePort.finishRun(targetId, runId, FsmStatePort.RunStatus.COMPLETED, allNodeIds, System.currentTimeMillis(), stateTtl);
            return;
        }
        for (TraversalCommand.PruneFrontierCommand pf : reduced.pruneFrontiers()) {
            int pruned = fsmStatePort.pruneFrontier(
                    targetId, runId, task.parentTaskId(), pf.siblingsOnly(), pf.nodeId(), pf.minDepth(),
                    allNodeIds, System.currentTimeMillis(), stateTtl
            );
            if (pruned > 0) {
                recordPruningMetric(targetId, task.nodeId(), "PRUNE_FRONTIER");
            }
        }
        if (reduced.markTerminal() != null || reduced.pruneSubtree() != null) {
            fsmStatePort.completeIfIdleV2(targetId, runId, allNodeIds, System.currentTimeMillis(), stateTtl);
            dispatchStage15Slots(config, runId);
            return;
        }

        Map<String, Object> updatedShared = reduced.sharedUpdates().isEmpty()
                ? shared
                : fsmStatePort.getSharedContext(targetId, runId);
        enqueueExpansions(config, runId, task, currentUri, transitionData, updatedShared, reduced.expansions(), runTtl);

        if (!fsmStatePort.isRunQueueEmpty(targetId, runId, allNodeIds)) {
            dispatchStage15Slots(config, runId);
        } else {
            fsmStatePort.completeIfIdleV2(targetId, runId, allNodeIds, System.currentTimeMillis(), stateTtl);
        }
    }

    private void enqueueExpansions(
            GraphConfig config,
            String runId,
            TraversalTask parentTask,
            URI parentUri,
            Map<String, Object> transitionData,
            Map<String, Object> shared,
            List<TraversalCommand> expansions,
            Duration runTtl
    ) {
        if (expansions == null || expansions.isEmpty()) {
            return;
        }
        int nextDepth = parentTask.depth() + 1;
        if (nextDepth > config.bounds().maxDepth()) {
            return;
        }
        for (TraversalCommand cmd : expansions) {
            switch (cmd) {
                case TraversalCommand.EnqueueCommand enq ->
                        enqueueSingleChild(config, runId, parentTask, parentUri, transitionData, shared,
                                enq.nodeId(), enq.framePatch(), enq.priority(), enq.allowRevisit(), nextDepth, runTtl);
                case TraversalCommand.PaginateCommand pag -> {
                    String hopKey = "_page_hop:" + pag.nodeId();
                    Map<String, Object> patch = new LinkedHashMap<>(pag.framePatch());
                    int nextHop;
                    if (patch.get(hopKey) instanceof Number explicitHop) {
                        nextHop = explicitHop.intValue();
                        if (nextHop > pag.maxPages()) {
                            break;
                        }
                    } else {
                        int currentHop = parentTask.frameContext().get(hopKey) instanceof Number n ? n.intValue() : 1;
                        if (currentHop >= pag.maxPages()) {
                            break;
                        }
                        nextHop = currentHop + 1;
                        patch.put(hopKey, nextHop);
                    }
                    enqueueSingleChild(config, runId, parentTask, parentUri, transitionData, shared,
                            pag.nodeId(), patch, pag.priority(), pag.allowRevisit(), parentTask.depth(), runTtl);
                }
                case TraversalCommand.FanOutCommand fo -> {
                    int limit = fo.limit() != null
                            ? Math.min(fo.limit(), config.bounds().maxFanOutPerTask())
                            : config.bounds().maxFanOutPerTask();
                    int count = Math.min(fo.items().size(), limit);
                    for (int i = 0; i < count; i++) {
                        Map<String, Object> patch = new LinkedHashMap<>();
                        patch.put(fo.itemVar(), fo.items().get(i));
                        enqueueSingleChild(config, runId, parentTask, parentUri, transitionData, shared,
                                fo.nodeId(), patch, fo.priority(), fo.allowRevisit(), nextDepth, runTtl);
                    }
                }
                default -> {
                }
            }
        }
    }

    private void enqueueSingleChild(
            GraphConfig config,
            String runId,
            TraversalTask parentTask,
            URI parentUri,
            Map<String, Object> parentTransition,
            Map<String, Object> shared,
            String targetNodeId,
            Map<String, Object> framePatch,
            Double priorityOverride,
            boolean allowRevisit,
            int depth,
            Duration runTtl
    ) {
        GraphConfig.NodeSpec targetNode = config.nodes().get(targetNodeId);
        if (targetNode == null) {
            return;
        }
        Map<String, Object> childFrame = new LinkedHashMap<>(parentTask.frameContext());
        if (framePatch != null && !framePatch.isEmpty()) {
            childFrame.putAll(framePatch);
        }
        Map<String, Object> merged = mergeContext(targetNode.defaultVars(), shared, childFrame);
        Optional<String> urlOpt = UrlTemplateRenderer.renderUrl(
                targetNode.url(), merged, parentUri, targetNode.unresolvedPlaceholderPolicy()
        );
        if (urlOpt.isEmpty()) {
            return;
        }
        URI resolvedUri = URI.create(urlOpt.get());
        if (config.canonicalizeUrl()) {
            resolvedUri = UrlCanonicalizer.canonicalize(resolvedUri, config.ignoredQueryParams());
        }
        String renderedBody = targetNode.bodyTemplate() != null
                ? UrlTemplateRenderer.renderTemplate(targetNode.bodyTemplate(), merged, targetNode.unresolvedPlaceholderPolicy(), false).orElse(null)
                : null;
        String visitKey = computeVisitKey(config, targetNode, merged, resolvedUri, renderedBody);
        NodeColor existingColor = fsmStatePort.getNodeColor(config.targetId(), runId, visitKey);
        if (existingColor == NodeColor.BLACK && !allowRevisit) {
            return;
        }
        if (existingColor == NodeColor.GRAY && (config.visitedPolicy() == VisitedPolicy.PER_REQUEST || !allowRevisit)) {
            return;
        }

        boolean knownTerminal = targetNode.terminal()
                || config.isStructurallyTerminal(targetNodeId)
                || depth >= config.bounds().maxDepth()
                || terminalEvaluator.isPreFetchTerminal(
                        config.terminalRules(),
                        resolvedUri,
                        new ConditionContext(parentTransition, childFrame, shared, Map.of(), buildMetaMap(parentTask, resolvedUri, 0))
                );

        TraversalTask child = new TraversalTask(
                UuidV7.randomUuidString(),
                runId,
                targetNodeId,
                parentTask.taskId(),
                parentTask.nodeId(),
                depth,
                priorityOverride != null ? priorityOverride : targetNode.priority(),
                0L,
                1,
                knownTerminal,
                allowRevisit,
                visitKey,
                childFrame,
                parentUri != null ? parentUri.toString() : null
        );
        fsmStatePort.enqueueTask(config.targetId(), child, config.frontierMode(), config.bounds().maxTasksPerRun(), runTtl);
    }

    private void dispatchStage15Slots(GraphConfig config, String runId) {
        String runKey = config.targetId() + ":" + runId;
        if (isRunAborted(config.targetId(), runId)) {
            return;
        }
        AtomicInteger workers = activeWorkersByRun.computeIfAbsent(runKey, ignored -> new AtomicInteger(0));
        int targetWorkers = config.maxConcurrency();
        int spawnBudget = targetWorkers - workers.get();
        for (int i = 0; i < spawnBudget; i++) {
            int current = workers.get();
            if (current >= targetWorkers) {
                return;
            }
            if (!workers.compareAndSet(current, current + 1)) {
                continue;
            }
            try {
                drainExecutor.execute(() -> {
                    try {
                        runStage15WorkerLoop(config.targetId(), runId);
                    } finally {
                        int remaining = workers.decrementAndGet();
                        if (remaining == 0 && !isRunAborted(config.targetId(), runId)) {
                            GraphConfig latest = graphCache.get(config.targetId()).orElse(null);
                            if (latest != null && latest.targetStatus() == TargetStatus.ACTIVE) {
                                Optional<FsmStatePort.FsmSnapshot> snap = fsmStatePort.getFsmState(config.targetId());
                                if (snap.isPresent()
                                        && runId.equals(snap.get().runId())
                                        && snap.get().status() == FsmStatePort.RunStatus.IN_PROGRESS
                                        && !fsmStatePort.isRunQueueEmpty(config.targetId(), runId, List.copyOf(latest.nodes().keySet()))) {
                                    dispatchStage15Slots(latest, runId);
                                } else {
                                    activeWorkersByRun.remove(runKey, workers);
                                }
                            } else {
                                activeWorkersByRun.remove(runKey, workers);
                            }
                        }
                    }
                });
            } catch (RuntimeException | Error ex) {
                workers.decrementAndGet();
                throw ex;
            }
            if (fsmStatePort.isRunQueueEmpty(config.targetId(), runId, List.copyOf(config.nodes().keySet()))) {
                return;
            }
        }
    }

    private void runStage15WorkerLoop(String targetId, String runId) {
        while (true) {
            Optional<GraphConfig> configOpt = graphCache.get(targetId);
            if (configOpt.isEmpty() || configOpt.get().targetStatus() != TargetStatus.ACTIVE) {
                return;
            }
            if (isRunAborted(targetId, runId)) {
                return;
            }
            GraphConfig config = configOpt.get();
            List<String> allNodeIds = List.copyOf(config.nodes().keySet());
            Map<String, Integer> nodeConc = new LinkedHashMap<>();
            Map<String, Integer> nodeMaxVisits = new LinkedHashMap<>();
            for (GraphConfig.NodeSpec ns : config.nodes().values()) {
                nodeConc.put(ns.id(), config.effectiveNodeMaxConcurrency(ns.id()));
                Integer mv = ns.maxVisits() != null ? ns.maxVisits() : config.bounds().maxVisitsPerNode();
                if (mv != null) {
                    nodeMaxVisits.put(ns.id(), mv);
                }
            }
            Duration runTtl = effectiveRunTtl(config);
            Duration stateTtl = effectiveStateTtl(config);
            long deadlineMs = System.currentTimeMillis() + config.taskTimeoutMs();

            Optional<TraversalTask> claimedOpt = fsmStatePort.claimNextTask(
                    targetId, runId, allNodeIds, nodeConc, config.maxConcurrency(), nodeMaxVisits, deadlineMs, runTtl
            );
            if (claimedOpt.isEmpty()) {
                fsmStatePort.completeIfIdleV2(targetId, runId, allNodeIds, System.currentTimeMillis(), stateTtl);
                return;
            }
            executeStage15Task(config, runId, claimedOpt.get(), allNodeIds, runTtl, stateTtl);
        }
    }

    private void executeStage15Task(
            GraphConfig config,
            String runId,
            TraversalTask task,
            List<String> allNodeIds,
            Duration runTtl,
            Duration stateTtl
    ) {
        String targetId = config.targetId();
        GraphConfig.NodeSpec node = config.nodes().get(task.nodeId());
        if (node == null) {
            fsmStatePort.releaseInflightTask(targetId, runId, task.taskId(), task.nodeId(), false, true, runTtl);
            return;
        }
        Map<String, Object> shared = fsmStatePort.getSharedContext(targetId, runId);
        Map<String, Object> merged = mergeContext(node.defaultVars(), shared, task.frameContext());
        URI parentUri = task.parentUrl() != null ? URI.create(task.parentUrl()) : null;

        Optional<String> urlOpt;
        Optional<Map<String, String>> headersOpt;
        Optional<String> bodyOpt;
        try {
            urlOpt = UrlTemplateRenderer.renderUrl(node.url(), merged, parentUri, node.unresolvedPlaceholderPolicy());
            headersOpt = UrlTemplateRenderer.renderHeaders(node.headers(), merged, node.unresolvedPlaceholderPolicy());
            bodyOpt = node.bodyTemplate() != null
                    ? UrlTemplateRenderer.renderTemplate(node.bodyTemplate(), merged, node.unresolvedPlaceholderPolicy(), false)
                    : Optional.ofNullable(null);
        } catch (IllegalArgumentException ex) {
            log.warn("Template rendering failed for target '{}' node '{}': {}", targetId, node.id(), ex.getMessage());
            fsmStatePort.releaseInflightTask(targetId, runId, task.taskId(), task.nodeId(), false, true, runTtl);
            return;
        }
        if (urlOpt.isEmpty() || headersOpt.isEmpty()) {
            fsmStatePort.releaseInflightTask(targetId, runId, task.taskId(), task.nodeId(), false, true, runTtl);
            return;
        }

        URI resolvedUri = URI.create(urlOpt.get());
        if (config.canonicalizeUrl()) {
            resolvedUri = UrlCanonicalizer.canonicalize(resolvedUri, config.ignoredQueryParams());
        }
        String renderedBody = bodyOpt.orElse(null);
        String requestHash = config.visitedPolicy() == VisitedPolicy.PER_REQUEST
                ? UrlCanonicalizer.requestHash(node.method(), resolvedUri.toString(), renderedBody)
                : null;

        List<VisitGuardSpec> allGuards = combinedGuards(config, node);
        VertexCandidate preCandidate = new VertexCandidate(
                targetId, runId, node.id(), task.parentNodeId(), task.depth(),
                node.method(), resolvedUri, headersOpt.get(), task.frameContext(), shared, Map.of(), null
        );
        VisitDecision preDecision = guardEvaluator.evaluateAll(
                allGuards, VisitGuardEvaluator.Stage.PRE_FETCH, preCandidate, config.rootOrigins()
        );
        if (preDecision.action() == VisitDecision.Action.ABORT_RUN) {
            abortRun(config, runId, preDecision.reasonCode());
            return;
        }
        if (preDecision.action() == VisitDecision.Action.SKIP) {
            recordGuardSkipped(targetId, node.id(), "pre_fetch", preDecision.reasonCode());
            // PRE_FETCH skip MUST decrement visit_inflight without locking key as BLACK
            fsmStatePort.releaseInflightTask(targetId, runId, task.taskId(), task.nodeId(), false, true, runTtl);
            return;
        }

        Set<Integer> allowedStatuses = guardEvaluator.collectAllowedHttpStatuses(allGuards);
        URI finalResolvedUri = resolvedUri;
        FetchRequest request = new FetchRequest(
                targetId,
                node.id(),
                task.taskId(),
                finalResolvedUri.toString(),
                node.method(),
                headersOpt.get(),
                node.timeoutMs(),
                renderedBody,
                (from, next) -> guardEvaluator.evaluateAll(
                        allGuards,
                        VisitGuardEvaluator.Stage.ON_REDIRECT,
                        new VertexCandidate(
                                targetId, runId, node.id(), task.parentNodeId(), task.depth(),
                                node.method(), next, headersOpt.get(), task.frameContext(), shared, Map.of(),
                                new VertexCandidate.ResponseMeta(302, null, -1, from)
                        ),
                        config.rootOrigins()
                ),
                head -> guardEvaluator.evaluateAll(
                        allGuards,
                        VisitGuardEvaluator.Stage.RESPONSE_HEAD,
                        new VertexCandidate(
                                targetId, runId, node.id(), task.parentNodeId(), task.depth(),
                                node.method(), head.finalUri(), headersOpt.get(), task.frameContext(), shared, Map.of(),
                                new VertexCandidate.ResponseMeta(head.httpStatus(), head.contentType(), head.contentLength(), head.redirectedFromUri())
                        ),
                        config.rootOrigins()
                ),
                config.blocksPrivateNetworks()
        );

        boolean dispatchedToParser = false;
        try {
            FetchResponse response = httpClientPort.execute(request);
            // Discard in-flight HTTP results immediately if run was aborted while waiting for network
            if (isRunAborted(targetId, runId)) {
                return;
            }
            if (response.guardDecision() != null && response.guardDecision().action() != VisitDecision.Action.VISIT) {
                if (response.guardDecision().action() == VisitDecision.Action.ABORT_RUN) {
                    abortRun(config, runId, response.guardDecision().reasonCode());
                    return;
                }
                recordGuardSkipped(targetId, node.id(), "response_head", response.guardDecision().reasonCode());
                fsmStatePort.releaseInflightTask(targetId, runId, task.taskId(), task.nodeId(), false, true, runTtl);
                return;
            }
            ResponseClassifierPort.ClassificationOutcome outcome = responseClassifierPort.classifyAndHandle(
                    request,
                    response,
                    config.dedupEnabled(),
                    config.compressionType(),
                    requestHash,
                    allowedStatuses
            );
            dispatchedToParser = outcome.dispatchedToParser();
        } catch (Exception ex) {
            log.warn("Stage 1.5 fetch/classify failed for target '{}' node '{}' task '{}': {}",
                    targetId, node.id(), task.taskId(), ex.getMessage(), ex);
        }

        if (!dispatchedToParser) {
            fsmStatePort.releaseInflightTask(targetId, runId, task.taskId(), task.nodeId(), true, true, runTtl);
            fsmStatePort.completeIfIdleV2(targetId, runId, allNodeIds, System.currentTimeMillis(), stateTtl);
        } else if (node.eagerSlotRelease() && (task.knownTerminal() || node.terminal())) {
            fsmStatePort.releaseInflightTask(targetId, runId, task.taskId(), task.nodeId(), true, true, runTtl);
            fsmStatePort.completeIfIdleV2(targetId, runId, allNodeIds, System.currentTimeMillis(), stateTtl);
        }
    }

    private void abortRun(GraphConfig config, String runId, VisitDecision.ReasonCode reasonCode) {
        String runKey = config.targetId() + ":" + runId;
        abortedRuns.add(runKey);
        log.warn("Aborting traversal run '{}' for target '{}' (reason={})", runId, config.targetId(), reasonCode);
        Counter.builder("visitor_traversal_aborted_total")
                .tag("target", config.targetId())
                .tag("reason", reasonCode != null ? reasonCode.name() : "GUARD_ERROR")
                .register(meterRegistry)
                .increment();
        fsmStatePort.finishRun(
                config.targetId(),
                runId,
                FsmStatePort.RunStatus.ABORTED,
                List.copyOf(config.nodes().keySet()),
                System.currentTimeMillis(),
                effectiveStateTtl(config)
        );
    }

    private boolean isRunAborted(String targetId, String runId) {
        return abortedRuns.contains(targetId + ":" + runId);
    }

    private void recordGuardSkipped(String targetId, String nodeId, String guardStage, VisitDecision.ReasonCode code) {
        Counter.builder("visitor_traversal_guard_skipped_total")
                .tag("target", targetId)
                .tag("node", nodeId)
                .tag("guard", guardStage)
                .tag("reason", code != null ? code.name() : "CONDITION_FALSE")
                .register(meterRegistry)
                .increment();
    }

    private void recordPruningMetric(String targetId, String nodeId, String action) {
        Counter.builder("visitor_traversal_pruned_total")
                .tag("target", targetId)
                .tag("node", nodeId)
                .tag("action", action)
                .register(meterRegistry)
                .increment();
    }

    // ==================== Stage 1 Legacy Drain (100% preserved) ====================

    private void dispatchDrainLegacy(GraphConfig config, String runId) {
        String drainKey = config.targetId() + ":" + runId;
        if (!activeDrains.add(drainKey)) {
            return;
        }
        try {
            drainExecutor.execute(() -> {
                try {
                    drainQueue(config, runId);
                } catch (Exception ex) {
                    log.warn("Unexpected error while draining queue for target '{}' run '{}': {}",
                            config.targetId(), runId, ex.getMessage(), ex);
                } finally {
                    activeDrains.remove(drainKey);
                    try {
                        GraphConfig latestConfig = graphCache.get(config.targetId()).orElse(null);
                        if (latestConfig != null && latestConfig.targetStatus() == TargetStatus.ACTIVE) {
                            Optional<FsmStatePort.FsmSnapshot> stateOpt = fsmStatePort.getFsmState(config.targetId());
                            if (stateOpt.isPresent()
                                    && runId.equals(stateOpt.get().runId())
                                    && stateOpt.get().status() == FsmStatePort.RunStatus.IN_PROGRESS
                                    && !fsmStatePort.isQueueEmpty(config.targetId(), runId)) {
                                dispatchDrainLegacy(latestConfig, runId);
                            }
                        }
                    } catch (Exception ex) {
                        log.warn("Failed to re-check drain queue for target '{}' run '{}': {}",
                                config.targetId(), runId, ex.getMessage(), ex);
                    }
                }
            });
        } catch (RuntimeException | Error ex) {
            activeDrains.remove(drainKey);
            throw ex;
        }
    }

    public void drainQueue(GraphConfig initialConfig, String runId) {
        while (true) {
            Optional<GraphConfig> currentOpt = graphCache.get(initialConfig.targetId());
            if (currentOpt.isEmpty() || currentOpt.get().targetStatus() != TargetStatus.ACTIVE) {
                return;
            }
            GraphConfig config = currentOpt.get();
            Duration runTtl = effectiveRunTtl(config);
            Duration stateTtl = effectiveStateTtl(config);

            String traceId = UuidV7.randomUuidString();
            Optional<FsmStatePort.ClaimedNode> claimedOpt = fsmStatePort.claimNextNode(
                    config.targetId(),
                    runId,
                    traceId,
                    config.revisitAllowedNodeIds(),
                    runTtl
            );
            if (claimedOpt.isEmpty()) {
                fsmStatePort.completeIfIdle(config.targetId(), runId, System.currentTimeMillis(), stateTtl);
                return;
            }

            FsmStatePort.ClaimedNode claimed = claimedOpt.get();
            String nextNodeId = claimed.nodeId();
            boolean dispatchedToParser = false;
            try {
                GraphConfig.NodeSpec node = config.nodes().get(nextNodeId);
                if (node == null) {
                    log.warn("Skipping unknown node '{}' in target '{}' run '{}'",
                            nextNodeId, config.targetId(), runId);
                } else {
                    String resolvedUrl = UrlTemplateRenderer.render(node.url(), claimed.context());
                    FetchRequest request = new FetchRequest(
                            config.targetId(),
                            node.id(),
                            traceId,
                            resolvedUrl,
                            node.method(),
                            node.headers(),
                            node.timeoutMs()
                    );
                    FetchResponse response = httpClientPort.execute(request);
                    ResponseClassifierPort.ClassificationOutcome outcome = responseClassifierPort.classifyAndHandle(
                            request,
                            response,
                            config.dedupEnabled(),
                            config.compressionType()
                    );
                    dispatchedToParser = outcome.dispatchedToParser();
                }
            } catch (Exception ex) {
                log.warn("Fetch or classification failed for target '{}' node '{}' run '{}': {}",
                        config.targetId(), nextNodeId, runId, ex.getMessage(), ex);
            }

            if (!dispatchedToParser) {
                markNodeFinished(config.targetId(), runId, nextNodeId, traceId, runTtl, stateTtl);
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        if (ownedExecutor != null) {
            ownedExecutor.close();
        }
    }

    private static List<VisitGuardSpec> combinedGuards(GraphConfig config, GraphConfig.NodeSpec node) {
        if (config.guards().isEmpty() && node.guards().isEmpty()) {
            return List.of();
        }
        List<VisitGuardSpec> all = new ArrayList<>(config.guards().size() + node.guards().size());
        all.addAll(config.guards());
        all.addAll(node.guards());
        return all;
    }

    private static Map<String, Object> mergeContext(
            Map<String, Object> defaults,
            Map<String, Object> shared,
            Map<String, Object> frame
    ) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (defaults != null) merged.putAll(defaults);
        if (shared != null) merged.putAll(shared);
        if (frame != null) merged.putAll(frame);
        return merged;
    }

    private static String computeVisitKey(GraphConfig config, GraphConfig.NodeSpec node, Map<String, Object> context, URI resolvedUri) {
        return computeVisitKey(config, node, context, resolvedUri, null);
    }

    private static String computeVisitKey(
            GraphConfig config,
            GraphConfig.NodeSpec node,
            Map<String, Object> context,
            URI resolvedUri,
            String renderedBody
    ) {
        if (config.visitedPolicy() == VisitedPolicy.PER_REQUEST && resolvedUri != null) {
            String reqHash = UrlCanonicalizer.requestHash(node.method(), resolvedUri.toString(), renderedBody);
            return node.id() + ":" + reqHash;
        }
        return node.id();
    }

    private static Optional<URI> safeResolveTaskUri(GraphConfig.NodeSpec node, TraversalTask task, Map<String, Object> shared) {
        try {
            Map<String, Object> merged = mergeContext(node.defaultVars(), shared, task.frameContext());
            URI parentUri = task.parentUrl() != null ? URI.create(task.parentUrl()) : null;
            return UrlTemplateRenderer.renderUrl(node.url(), merged, parentUri, node.unresolvedPlaceholderPolicy())
                    .map(URI::create);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private static Map<String, Object> buildMetaMap(TraversalTask task, URI uri, int httpStatus) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("depth", task.depth());
        meta.put("attempt", task.attempt());
        meta.put("url", uri != null ? uri.toString() : "");
        meta.put("host", uri != null && uri.getHost() != null ? uri.getHost() : "");
        meta.put("path", uri != null && uri.getRawPath() != null ? uri.getRawPath() : "/");
        if (httpStatus > 0) {
            meta.put("httpStatus", httpStatus);
        }
        return meta;
    }

    private Duration effectiveRunTtl(GraphConfig config) {
        long minForRunSeconds = Math.max(1L, (config.runTimeoutMs() + 999L) / 1_000L) + 60L;
        return Duration.ofSeconds(Math.max(fsmTtl.toSeconds(), minForRunSeconds));
    }

    private Duration effectiveStateTtl(GraphConfig config) {
        long minForIntervalSeconds = Math.max(1L, (config.defaultIntervalMs() * 2L + 999L) / 1_000L) + 60L;
        return Duration.ofSeconds(Math.max(effectiveRunTtl(config).toSeconds(), minForIntervalSeconds));
    }

    private void markNodeFinished(
            String targetId,
            String runId,
            String nodeId,
            String traceId,
            Duration runTtl,
            Duration stateTtl
    ) {
        fsmStatePort.setNodeColor(targetId, runId, nodeId, NodeColor.BLACK, runTtl);
        fsmStatePort.consumeTrace(targetId, runId, traceId, nodeId);
        fsmStatePort.completeIfIdle(targetId, runId, System.currentTimeMillis(), stateTtl);
    }

    private static void requireKeySegment(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("ParsedDataEvent " + fieldName + " must not be null or blank");
        }
        if (value.indexOf(':') >= 0) {
            throw new IllegalArgumentException("ParsedDataEvent " + fieldName + " must not contain ':'");
        }
    }

    private ReentrantLock lockFor(String targetId) {
        return targetLocks.computeIfAbsent(targetId, ignored -> new ReentrantLock());
    }
}
