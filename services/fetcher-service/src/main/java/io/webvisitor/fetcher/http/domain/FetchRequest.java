package io.webvisitor.fetcher.http.domain;

import io.webvisitor.traversal.guard.VisitDecision;

import java.net.URI;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;

public record FetchRequest(
        String targetId,
        String nodeId,
        String traceId,
        String url,
        String method,
        Map<String, String> headers,
        long timeoutMs,
        String body,
        BiFunction<URI, URI, VisitDecision> redirectGuard,
        Function<ResponseHead, VisitDecision> responseHeadGuard,
        boolean blockPrivateNetworks
) {
    public FetchRequest(
            String targetId,
            String nodeId,
            String traceId,
            String url,
            String method,
            Map<String, String> headers,
            long timeoutMs
    ) {
        this(targetId, nodeId, traceId, url, method, headers, timeoutMs, null, null, null, false);
    }

    public record ResponseHead(int httpStatus, String contentType, long contentLength, URI finalUri, URI redirectedFromUri) {
    }
}
