package io.webvisitor.parser.orchestrator.application;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import io.webvisitor.contracts.enums.DeliveryMode;
import io.webvisitor.contracts.enums.StrategyStatus;
import io.webvisitor.contracts.events.StrategyUpdateEvent;
import io.webvisitor.parser.orchestrator.domain.ControlPlaneClientPort;

@Component
public class StrategyCache {

    private static final Logger log = LoggerFactory.getLogger(StrategyCache.class);

    private final ControlPlaneClientPort controlPlaneClient;
    private final ConcurrentHashMap<String, CachedStrategy> strategies = new ConcurrentHashMap<>();

    public StrategyCache(ControlPlaneClientPort controlPlaneClient) {
        this.controlPlaneClient = controlPlaneClient;
    }

    public void onStrategyUpdate(StrategyUpdateEvent event) {
        String key = key(event.targetId(), event.nodeId());
        if (event.status() != StrategyStatus.ACTIVE) {
            strategies.remove(key);
            return;
        }

        String scriptBody = resolveScriptBody(event);
        if (scriptBody == null || scriptBody.isBlank()) {
            log.warn("Unable to resolve script body for active strategy {} v{}", key, event.strategyVersion());
            return;
        }
        strategies.put(key, new CachedStrategy(event.targetId(), event.nodeId(), event.strategyVersion(), scriptBody));
    }

    public Optional<CachedStrategy> getActive(String targetId, String nodeId) {
        return Optional.ofNullable(strategies.get(key(targetId, nodeId)));
    }

    private String resolveScriptBody(StrategyUpdateEvent event) {
        if (event.deliveryMode() == DeliveryMode.REFERENCE) {
            return controlPlaneClient.fetchScriptBody(event.scriptUri()).orElse(null);
        }
        return event.scriptBody();
    }

    private static String key(String targetId, String nodeId) {
        return targetId + ":" + nodeId;
    }

    public record CachedStrategy(
            String targetId,
            String nodeId,
            int version,
            String scriptBody
            ) {

    }
}
