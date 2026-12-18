package io.webvisitor.traversal.guard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Programmable or declarative comparator deciding whether a vertex candidate should be visited.
 */
@FunctionalInterface
public interface VisitGuard {

    VisitDecision evaluate(VertexCandidate candidate);

    static VisitGuard ofPredicate(String name, Predicate<VertexCandidate> predicate) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Guard name must not be blank");
        }
        Objects.requireNonNull(predicate, "Guard predicate must not be null");
        return candidate -> predicate.test(candidate)
                ? VisitDecision.visit()
                : VisitDecision.skip(VisitDecision.ReasonCode.NAMED_GUARD, "Guard '" + name + "' predicate returned false");
    }

    static VisitGuard allOf(VisitGuard... guards) {
        List<VisitGuard> copy = copyGuards(guards, "allOf");
        return candidate -> {
            for (VisitGuard guard : copy) {
                VisitDecision decision = guard.evaluate(candidate);
                if (decision.action() != VisitDecision.Action.VISIT) {
                    return decision;
                }
            }
            return VisitDecision.visit();
        };
    }

    static VisitGuard anyOf(VisitGuard... guards) {
        List<VisitGuard> copy = copyGuards(guards, "anyOf");
        return candidate -> {
            VisitDecision lastSkip = VisitDecision.skip(VisitDecision.ReasonCode.CONDITION_FALSE, "All anyOf guards skipped");
            for (VisitGuard guard : copy) {
                VisitDecision decision = guard.evaluate(candidate);
                if (decision.action() == VisitDecision.Action.ABORT_RUN) {
                    return decision;
                }
                if (decision.action() == VisitDecision.Action.VISIT) {
                    return VisitDecision.visit();
                }
                lastSkip = decision;
            }
            return lastSkip;
        };
    }

    static VisitGuard not(String name, VisitGuard guard) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Guard name must not be blank");
        }
        Objects.requireNonNull(guard, "guard must not be null");
        return candidate -> {
            VisitDecision decision = guard.evaluate(candidate);
            if (decision.action() == VisitDecision.Action.ABORT_RUN) {
                return decision;
            }
            return decision.action() == VisitDecision.Action.VISIT
                    ? VisitDecision.skip(VisitDecision.ReasonCode.CONDITION_FALSE, "Negated guard '" + name + "' matched")
                    : VisitDecision.visit();
        };
    }

    private static List<VisitGuard> copyGuards(VisitGuard[] guards, String opName) {
        if (guards == null || guards.length == 0) {
            throw new IllegalArgumentException(opName + " requires at least one guard");
        }
        List<VisitGuard> copy = new ArrayList<>(guards.length);
        for (VisitGuard guard : guards) {
            if (guard == null) {
                throw new IllegalArgumentException(opName + " must not contain null guards");
            }
            copy.add(guard);
        }
        return Collections.unmodifiableList(copy);
    }
}
