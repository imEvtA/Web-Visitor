package io.webvisitor.fetcher.traversal.application;

import io.webvisitor.fetcher.traversal.domain.GraphConfig;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class GraphCache {

    private final ConcurrentHashMap<String, GraphConfig> graphs = new ConcurrentHashMap<>();

    public void put(GraphConfig config) {
        graphs.put(config.targetId(), config);
    }

    public Optional<GraphConfig> get(String targetId) {
        return Optional.ofNullable(graphs.get(targetId));
    }

    public Collection<GraphConfig> all() {
        return graphs.values();
    }
}
