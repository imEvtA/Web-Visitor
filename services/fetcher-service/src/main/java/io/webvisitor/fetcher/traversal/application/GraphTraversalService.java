package io.webvisitor.fetcher.traversal.application;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.contracts.events.ParsedDataEvent;
import io.webvisitor.contracts.util.UuidV7;
import io.webvisitor.fetcher.classifier.domain.ResponseClassifierPort;
import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import io.webvisitor.fetcher.http.domain.HttpClientPort;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.fetcher.traversal.domain.GraphConfig;

/**
 * Orchestrates 3-color FSM graph traversal with priority queuing, trace correlation,
 * multi-instance atomic run initiation, and non-blocking Virtual Thread dispatching.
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
    private final ConcurrentHashMap<String, ReentrantLock> targetLocks = new ConcurrentHashMap<>();
    private final Set<String> activeDrains = ConcurrentHashMap.newKeySet();

    @Autowired
    public GraphTraversalService(
            GraphCache graphCache,
            FsmStatePort fsmStatePort,
            HttpClientPort httpClientPort,
            ResponseClassifierPort responseClassifierPort,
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
                true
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
                false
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
            boolean ownsExecutor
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
            List<GraphConfig.NodeSpec> roots = config.rootNodes();
            if (roots.isEmpty()) {
                continue;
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
                    dispatchDrain(config, runIdToDrain);
                }
            } catch (Exception ex) {
                log.warn("Root trigger tick failed for target '{}': {}", config.targetId(), ex.getMessage(), ex);
            }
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
        Duration runTtl = effectiveRunTtl(config);
        Duration stateTtl = effectiveStateTtl(config);

        String runIdToDrain = null;
        ReentrantLock lock = lockFor(config.targetId());
        lock.lock();
        try {
            Optional<FsmStatePort.FsmSnapshot> stateOpt = fsmStatePort.getFsmState(config.targetId());
            if (stateOpt.isEmpty() || stateOpt.get().status() == FsmStatePort.RunStatus.COMPLETED) {
                return;
            }
            FsmStatePort.FsmSnapshot state = stateOpt.get();
            String runId = state.runId();

            if (!fsmStatePort.consumeTrace(config.targetId(), runId, event.traceId(), event.nodeId())) {
                log.debug("Ignoring stale or duplicate ParsedDataEvent trace='{}' node='{}' for target '{}' activeRun='{}'",
                        event.traceId(), event.nodeId(), config.targetId(), runId);
                return;
            }

            fsmStatePort.setNodeColor(config.targetId(), runId, event.nodeId(), NodeColor.BLACK, runTtl);

            Map<String, Object> transitionData = event.transitionData() != null ? event.transitionData() : Map.of();
            Map<String, Object> mergedContext = new LinkedHashMap<>(state.context());
            mergedContext.putAll(transitionData);

            long nextTimeout = System.currentTimeMillis() + config.runTimeoutMs();
            if (!fsmStatePort.updateContext(config.targetId(), runId, mergedContext, nextTimeout, stateTtl)) {
                log.debug("Active run changed while updating context for target '{}' run '{}'", config.targetId(), runId);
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
            dispatchDrain(config, runIdToDrain);
        }
    }

    private void dispatchDrain(GraphConfig config, String runId) {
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
                                dispatchDrain(latestConfig, runId);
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

                    // Execute HTTP and Valkey/Kafka outside any target lock so Virtual Threads never pin/contend.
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
