package io.webvisitor.fetcher.traversal.guard;

import io.webvisitor.traversal.guard.VisitGuard;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry of named Java {@link VisitGuard} comparators for embedded / SDK use.
 */
@Component
public class VisitGuardRegistry {

    private final ConcurrentHashMap<String, VisitGuard> guards = new ConcurrentHashMap<>();

    public void register(String name, VisitGuard guard) {
        if (name == null || name.isBlank() || guard == null) {
            throw new IllegalArgumentException("VisitGuard name and instance must not be null or blank");
        }
        guards.put(name, guard);
    }

    public Optional<VisitGuard> find(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(guards.get(name));
    }

    public void clear() {
        guards.clear();
    }
}
