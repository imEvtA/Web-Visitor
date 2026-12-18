package io.webvisitor.fetcher.http.domain;

import io.webvisitor.traversal.guard.VisitDecision;

import java.net.URI;

public record FetchResponse(
        int statusCode,
        String contentType,
        byte[] body,
        long latencyMs,
        String networkError,
        URI finalUri,
        URI redirectedFromUri,
        VisitDecision guardDecision
) {
    public FetchResponse(
            int statusCode,
            String contentType,
            byte[] body,
            long latencyMs,
            String networkError
    ) {
        this(statusCode, contentType, body, latencyMs, networkError, null, null, null);
    }
}
