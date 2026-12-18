package io.webvisitor.parser.orchestrator.domain;

/**
 * Thrown when Control Plane is temporarily unreachable or returns a transient 5xx/429 error.
 */
public class ControlPlaneUnavailableException extends RuntimeException {

    public ControlPlaneUnavailableException(String message) {
        super(message);
    }

    public ControlPlaneUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
