package io.webvisitor.parser.orchestrator.application;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import io.webvisitor.contracts.enums.DeliveryMode;
import io.webvisitor.contracts.enums.StrategyStatus;
import io.webvisitor.contracts.events.StrategyUpdateEvent;
import io.webvisitor.parser.orchestrator.domain.ControlPlaneClientPort;
import io.webvisitor.parser.validator.domain.StrategyHealthPort;

@Component
public class StrategyCache implements StrategyHealthPort {

    private static final Logger log = LoggerFactory.getLogger(StrategyCache.class);

    private final ControlPlaneClientPort controlPlaneClient;
    private final ConcurrentHashMap<String, CachedStrategy> strategies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> degradedVersions = new ConcurrentHashMap<>();

    public StrategyCache(ControlPlaneClientPort controlPlaneClient) {
        this.controlPlaneClient = controlPlaneClient;
    }

    public void onStrategyUpdate(StrategyUpdateEvent event) {
        if (event == null || event.targetId() == null || event.nodeId() == null) {
            throw new IllegalArgumentException("StrategyUpdateEvent must specify target_id and node_id");
        }
        if (event.status() == null) {
            throw new IllegalArgumentException("StrategyUpdateEvent.status must not be null");
        }
        if (event.strategyVersion() <= 0) {
            throw new IllegalArgumentException(
                    "StrategyUpdateEvent.strategy_version must be > 0, got: " + event.strategyVersion()
            );
        }
        if (event.status() == StrategyStatus.ACTIVE && event.deliveryMode() == null) {
            throw new IllegalArgumentException("Active StrategyUpdateEvent.delivery_mode must not be null");
        }

        String key = key(event.targetId(), event.nodeId());
        if (event.status() != StrategyStatus.ACTIVE) {
            strategies.computeIfPresent(key, (k, existing) -> {
                if (event.strategyVersion() >= existing.version()) {
                    degradedVersions.remove(k);
                    return null;
                }
                return existing;
            });
            return;
        }

        CachedStrategy current = strategies.get(key);
        if (current != null && event.strategyVersion() < current.version()) {
            log.debug("Ignoring stale active strategy {} v{} (current v{})",
                    key, event.strategyVersion(), current.version());
            return;
        }

        String scriptBody = resolveScriptBody(event);
        if (scriptBody == null || scriptBody.isBlank()) {
            throw new IllegalArgumentException(
                    "Unable to resolve non-blank script body for active strategy " + key + " v" + event.strategyVersion()
            );
        }
        strategies.compute(key, (k, existing) -> {
            if (existing != null && event.strategyVersion() < existing.version()) {
                return existing;
            }
            degradedVersions.remove(k);
            return new CachedStrategy(event.targetId(), event.nodeId(), event.strategyVersion(), scriptBody);
        });
    }

    public void removeByKey(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("strategy key must not be null or blank");
        }
        strategies.remove(key);
        degradedVersions.remove(key);
    }

    public Optional<CachedStrategy> getActive(String targetId, String nodeId) {
        return Optional.ofNullable(strategies.get(key(targetId, nodeId)));
    }

    @Override
    public boolean markDegraded(String targetId, String nodeId, int strategyVersion, String reason) {
        if (strategyVersion <= 0) {
            throw new IllegalArgumentException("strategyVersion must be > 0, got: " + strategyVersion);
        }
        String key = key(targetId, nodeId);
        AtomicBoolean newlyDegraded = new AtomicBoolean(false);
        degradedVersions.compute(key, (k, existingVersion) -> {
            CachedStrategy active = strategies.get(k);
            if (active != null && active.version() != strategyVersion) {
                return existingVersion;
            }
            if (existingVersion == null || strategyVersion > existingVersion) {
                newlyDegraded.set(true);
                return strategyVersion;
            }
            return existingVersion;
        });
        if (newlyDegraded.get()) {
            log.warn("Marked strategy {} v{} as DEGRADED: {}", key, strategyVersion, reason);
        }
        return newlyDegraded.get();
    }

    @Override
    public boolean isDegraded(String targetId, String nodeId, int strategyVersion) {
        Integer degradedVersion = degradedVersions.get(key(targetId, nodeId));
        return degradedVersion != null && degradedVersion == strategyVersion;
    }

    private String resolveScriptBody(StrategyUpdateEvent event) {
        if (event.deliveryMode() == DeliveryMode.REFERENCE) {
            return controlPlaneClient.fetchScriptBody(event.scriptUri()).orElse(null);
        }
        return event.scriptBody();
    }

    private static String key(String targetId, String nodeId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalArgumentException("targetId must not be null or blank");
        }
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId must not be null or blank");
        }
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
