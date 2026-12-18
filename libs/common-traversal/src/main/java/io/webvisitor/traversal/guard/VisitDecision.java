package io.webvisitor.traversal.guard;

import io.webvisitor.traversal.model.SpecParsers;

import java.util.Objects;

/**
 * Result of evaluating a {@link VisitGuard} comparator on a candidate vertex or response.
 */
public record VisitDecision(Action action, ReasonCode reasonCode, String reason) {

    public enum Action {
        VISIT,
        SKIP,
        ABORT_RUN
    }

    public enum ReasonCode {
        ORIGIN_MISMATCH, PRIVATE_NETWORK, SCHEME_DENIED, REDIRECT_DENIED,
        PATH_DENIED, STATIC_ASSET, QUERY_TRAP, URL_TOO_LONG,
        CONTENT_TYPE_DENIED, HTTP_STATUS_DENIED, CONTENT_TOO_LARGE,
        CONDITION_FALSE, CUSTOM_JS, NAMED_GUARD, GUARD_ERROR
    }

    private static final VisitDecision VISIT_INSTANCE = new VisitDecision(Action.VISIT, null, null);

    public VisitDecision {
        Objects.requireNonNull(action, "VisitDecision action must not be null");
        if (action == Action.VISIT) {
            if (reasonCode != null) {
                throw new IllegalArgumentException("VisitDecision with action=VISIT must have null reasonCode");
            }
        } else {
            Objects.requireNonNull(reasonCode, "VisitDecision reasonCode must not be null when action=" + action);
            SpecParsers.requireNonBlankString(reason, "VisitDecision reason");
        }
    }

    public static VisitDecision visit() {
        return VISIT_INSTANCE;
    }

    public static VisitDecision skip(ReasonCode reasonCode, String reason) {
        return new VisitDecision(Action.SKIP, reasonCode, reason);
    }

    public static VisitDecision skip(String reason) {
        return new VisitDecision(Action.SKIP, ReasonCode.CONDITION_FALSE, reason);
    }

    public static VisitDecision abortRun(ReasonCode reasonCode, String reason) {
        return new VisitDecision(Action.ABORT_RUN, reasonCode, reason);
    }

    public static VisitDecision abortRun(String reason) {
        return new VisitDecision(Action.ABORT_RUN, ReasonCode.GUARD_ERROR, reason);
    }
}
