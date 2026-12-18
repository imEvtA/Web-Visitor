package io.webvisitor.parser.validator.domain;

/**
 * Port for reporting strategy degradation detected during async/sync output validation.
 */
public interface StrategyHealthPort {

    /**
     * Marks the given strategy version as degraded.
     *
     * @return {@code true} only on the first transition to degraded for that strategy version
     */
    boolean markDegraded(String targetId, String nodeId, int strategyVersion, String reason);

    boolean isDegraded(String targetId, String nodeId, int strategyVersion);
}
