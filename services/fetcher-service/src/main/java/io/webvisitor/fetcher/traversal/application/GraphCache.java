package io.webvisitor.fetcher.traversal.application;

import io.webvisitor.fetcher.traversal.domain.GraphConfig;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class GraphCache {

    private final ConcurrentHashMap<String, GraphConfig> graphs = new ConcurrentHashMap<>();

    public void put(GraphConfig incoming) {
        if (incoming == null) {
            throw new IllegalArgumentException("GraphConfig must not be null");
        }
        graphs.compute(incoming.targetId(), (targetId, existing) -> {
            if (existing == null) {
                return incoming;
            }
            if (incoming.graphVersion() < existing.graphVersion()) {
                return existing;
            }
            if (incoming.graphVersion() == existing.graphVersion()
                    && incoming.updatedAt().isBefore(existing.updatedAt())) {
                return existing;
            }
            return incoming;
        });
    }

    public void remove(String targetId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalArgumentException("targetId must not be null or blank");
        }
        graphs.remove(targetId);
    }

    public Optional<GraphConfig> get(String targetId) {
        return Optional.ofNullable(graphs.get(targetId));
    }

    public Collection<GraphConfig> all() {
        return graphs.values();
    }
}
