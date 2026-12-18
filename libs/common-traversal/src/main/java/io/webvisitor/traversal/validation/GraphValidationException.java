package io.webvisitor.traversal.validation;

/**
 * Thrown when a Stage 1 or Stage 1.5 {@code graph_definition} fails structural, semantic, or compatibility validation.
 */
public class GraphValidationException extends RuntimeException {

    public GraphValidationException(String message) {
        super(message);
    }

    public GraphValidationException(String message, Throwable cause) {
        super(message, cause);
    }
}
