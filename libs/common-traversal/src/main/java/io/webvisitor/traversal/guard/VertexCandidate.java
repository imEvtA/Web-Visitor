package io.webvisitor.traversal.guard;

import io.webvisitor.traversal.model.SpecParsers;

import java.net.URI;
import java.util.Map;

/**
 * Candidate vertex descriptor passed to {@link VisitGuard} at pre-fetch, redirect, and response-head stages.
 */
public record VertexCandidate(
        String targetId,
        String runId,
        String nodeId,
        String parentNodeId,
        int depth,
        String method,
        URI resolvedUri,
        Map<String, String> headers,
        Map<String, Object> frameContext,
        Map<String, Object> sharedContext,
        Map<String, Object> parentTransitionData,
        ResponseMeta responseMeta
) {

    public VertexCandidate {
        if (depth < 0) {
            throw new IllegalArgumentException("VertexCandidate.depth must be >= 0, got: " + depth);
        }
        headers = headers != null ? Map.copyOf(headers) : Map.of();
        frameContext = SpecParsers.copyStringMapAllowNullValues(frameContext, "VertexCandidate.frameContext");
        sharedContext = SpecParsers.copyStringMapAllowNullValues(sharedContext, "VertexCandidate.sharedContext");
        parentTransitionData = SpecParsers.copyStringMapAllowNullValues(parentTransitionData, "VertexCandidate.parentTransitionData");
    }

    public record ResponseMeta(
            int httpStatus,
            String contentType,
            long contentLength,
            URI redirectedFromUri
    ) {
    }
}
