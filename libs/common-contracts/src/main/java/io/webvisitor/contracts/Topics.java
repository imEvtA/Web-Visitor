package io.webvisitor.contracts;

/**
 * Redpanda (Kafka API) topic names used by Stage 1 services.
 */
public final class Topics {

    public static final String NEW_PAGES = "visitor.new-pages";
    public static final String PARSED_DATA = "visitor.parsed-data";
    public static final String EXEC = "visitor.exec";
    public static final String STRATEGY_UPDATES = "visitor.strategy-updates";
    public static final String GRAPH_UPDATES = "visitor.graph-updates";
    public static final String DLQ = "visitor.dlq";

    private Topics() {
    }
}
