package io.webvisitor.fetcher.traversal.application;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.contracts.events.ParsedDataEvent;
import io.webvisitor.fetcher.classifier.domain.ResponseClassifierPort;
import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import io.webvisitor.fetcher.http.domain.HttpClientPort;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.fetcher.traversal.domain.GraphConfig;

/**
 * Orchestrates 3-color FSM graph traversal with priority queuing and timeout
 * recovery.
 */
@Service
public class GraphTraversalService {

    private final GraphCache graphCache;
    private final FsmStatePort fsmStatePort;
    private final HttpClientPort httpClientPort;
    private final ResponseClassifierPort responseClassifierPort;
    private final Duration fsmTtl;
    private final long defaultRunTimeoutMs;
    private final ConcurrentHashMap<String, ReentrantLock> targetLocks = new ConcurrentHashMap<>();

    public GraphTraversalService(
            GraphCache graphCache,
            FsmStatePort fsmStatePort,
            HttpClientPort httpClientPort,
            ResponseClassifierPort responseClassifierPort,
            @Value("${fetcher.fsm.ttl-seconds:3600}") long fsmTtlSeconds,
            @Value("${fetcher.traversal.default-run-timeout-ms:15000}") long defaultRunTimeoutMs
    ) {
        this.graphCache = graphCache;
        this.fsmStatePort = fsmStatePort;
        this.httpClientPort = httpClientPort;
        this.responseClassifierPort = responseClassifierPort;
        this.fsmTtl = Duration.ofSeconds(fsmTtlSeconds);
        this.defaultRunTimeoutMs = defaultRunTimeoutMs;
    }

    public void onGraphUpdate(GraphUpdateEvent event) {
        GraphConfig config = GraphConfig.fromEvent(event, defaultRunTimeoutMs);
        graphCache.put(config);
    }

    @Scheduled(fixedDelayString = "${fetcher.traversal.poll-interval-ms:250}")
    public void tickRootTriggers() {
        long now = System.currentTimeMillis();
        for (GraphConfig config : graphCache.all()) {
            if (config.targetStatus() != TargetStatus.ACTIVE) {
                continue;
            }
            List<GraphConfig.NodeSpec> roots = config.rootNodes();
            if (roots.isEmpty()) {
                continue;
            }

            String runIdToDrain = null;
            ReentrantLock lock = lockFor(config.targetId());
            lock.lock();
            try {
                Optional<FsmStatePort.FsmSnapshot> existing = fsmStatePort.getFsmState(config.targetId());
                boolean shouldStart = isReadyToStart(existing, now, config.defaultIntervalMs());

                if (shouldStart) {
                    runIdToDrain = UUID.randomUUID().toString();
                    fsmStatePort.initRun(
                            config.targetId(),
                            runIdToDrain,
                            Map.of(),
                            now + config.runTimeoutMs(),
                            fsmTtl
                    );
                    for (GraphConfig.NodeSpec root : roots) {
                        fsmStatePort.setNodeColor(config.targetId(), runIdToDrain, root.id(), NodeColor.WHITE, fsmTtl);
                        fsmStatePort.enqueueNode(config.targetId(), runIdToDrain, root.id(), root.priority(), fsmTtl);
                    }
                }
            } finally {
                lock.unlock();
            }

            if (runIdToDrain != null) {
                drainQueue(config, runIdToDrain);
            }
        }
    }

    public void onParsedData(ParsedDataEvent event) {
        Optional<GraphConfig> configOpt = graphCache.get(event.targetId());
        if (configOpt.isEmpty() || configOpt.get().targetStatus() != TargetStatus.ACTIVE) {
            return;
        }
        GraphConfig config = configOpt.get();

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

            fsmStatePort.setNodeColor(config.targetId(), runId, event.nodeId(), NodeColor.BLACK, fsmTtl);

            Map<String, Object> mergedContext = new LinkedHashMap<>(state.context());
            if (event.transitionData() != null) {
                mergedContext.putAll(event.transitionData());
            }
            long nextTimeout = System.currentTimeMillis() + config.runTimeoutMs();
            fsmStatePort.updateContext(config.targetId(), mergedContext, nextTimeout, fsmTtl);

            boolean enqueuedAny = false;
            for (GraphConfig.TransitionRule rule : config.outgoingFrom(event.nodeId())) {
                if (!rule.matches(mergedContext)) {
                    continue;
                }
                NodeColor targetColor = fsmStatePort.getNodeColor(config.targetId(), runId, rule.to());
                if (targetColor == NodeColor.WHITE || rule.allowRevisit()) {
                    fsmStatePort.enqueueNode(config.targetId(), runId, rule.to(), rule.priority(), fsmTtl);
                    enqueuedAny = true;
                }
            }

            if (enqueuedAny) {
                runIdToDrain = runId;
            } else {
                completeIfIdle(config.targetId(), runId);
            }
        } finally {
            lock.unlock();
        }

        if (runIdToDrain != null) {
            drainQueue(config, runIdToDrain);
        }
    }

    public void drainQueue(GraphConfig config, String runId) {
        while (true) {
            String nextNodeId;
            Map<String, Object> contextSnapshot;

            ReentrantLock lock = lockFor(config.targetId());
            lock.lock();
            try {
                Optional<String> popped = fsmStatePort.popHighestPriorityNode(config.targetId(), runId);
                if (popped.isEmpty()) {
                    completeIfIdle(config.targetId(), runId);
                    return;
                }
                nextNodeId = popped.get();
                NodeColor color = fsmStatePort.getNodeColor(config.targetId(), runId, nextNodeId);
                if (color != NodeColor.WHITE && !config.allowsRevisit(nextNodeId)) {
                    continue;
                }
                fsmStatePort.setNodeColor(config.targetId(), runId, nextNodeId, NodeColor.GRAY, fsmTtl);
                contextSnapshot = fsmStatePort.getFsmState(config.targetId())
                        .map(FsmStatePort.FsmSnapshot::context)
                        .orElse(Map.of());
            } finally {
                lock.unlock();
            }

            GraphConfig.NodeSpec node = config.nodes().get(nextNodeId);
            if (node == null) {
                continue;
            }
            String resolvedUrl = UrlTemplateRenderer.render(node.url(), contextSnapshot);
            String traceId = UUID.randomUUID().toString();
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

            if (!outcome.dispatchedToParser()) {
                ReentrantLock finishLock = lockFor(config.targetId());
                finishLock.lock();
                try {
                    fsmStatePort.setNodeColor(config.targetId(), runId, nextNodeId, NodeColor.BLACK, fsmTtl);
                    completeIfIdle(config.targetId(), runId);
                } finally {
                    finishLock.unlock();
                }
            }
        }
    }

    private static boolean isReadyToStart(
            Optional<FsmStatePort.FsmSnapshot> existing,
            long now,
            long intervalMs
    ) {
        if (existing.isEmpty()) {
            return true;
        }
        FsmStatePort.FsmSnapshot snapshot = existing.get();
        if (snapshot.status() == FsmStatePort.RunStatus.COMPLETED) {
            return (now - snapshot.lastTransitionAtMs()) >= intervalMs;
        }
        return now >= snapshot.timeoutAtMs();
    }

    private void completeIfIdle(String targetId, String runId) {
        if (fsmStatePort.isQueueEmpty(targetId, runId) && !fsmStatePort.hasActiveGrayNodes(targetId, runId)) {
            fsmStatePort.markRunCompleted(targetId, runId, fsmTtl);
        }
    }

    private ReentrantLock lockFor(String targetId) {
        return targetLocks.computeIfAbsent(targetId, ignored -> new ReentrantLock());
    }
}
