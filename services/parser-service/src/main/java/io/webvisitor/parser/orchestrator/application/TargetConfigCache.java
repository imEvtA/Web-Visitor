package io.webvisitor.parser.orchestrator.application;

import io.webvisitor.parser.orchestrator.domain.ControlPlaneClientPort;
import io.webvisitor.parser.validator.domain.TargetPolicyConfig;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

@Component
public class TargetConfigCache {

    private final ControlPlaneClientPort controlPlaneClient;
    private final ConcurrentHashMap<String, TargetPolicyConfig> cache = new ConcurrentHashMap<>();

    public TargetConfigCache(ControlPlaneClientPort controlPlaneClient) {
        this.controlPlaneClient = controlPlaneClient;
    }

    public TargetPolicyConfig getOrLoad(String targetId) {
        TargetPolicyConfig existing = cache.get(targetId);
        if (existing != null) {
            return existing;
        }
        return controlPlaneClient.fetchTargetConfig(targetId)
                .map(loaded -> {
                    cache.put(targetId, loaded);
                    return loaded;
                })
                .orElseGet(() -> TargetPolicyConfig.defaults(targetId));
    }

    public void put(TargetPolicyConfig config) {
        cache.put(config.targetId(), config);
    }
}
