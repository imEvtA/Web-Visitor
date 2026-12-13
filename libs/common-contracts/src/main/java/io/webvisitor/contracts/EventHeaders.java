package io.webvisitor.contracts;

/**
 * Standard Kafka header keys and contract version constants.
 */
public final class EventHeaders {

    public static final String TRACE_ID = "trace_id";
    public static final String SCHEMA_VERSION = "schema_version";
    public static final String CURRENT_SCHEMA_VERSION = "1";

    private EventHeaders() {
    }
}
