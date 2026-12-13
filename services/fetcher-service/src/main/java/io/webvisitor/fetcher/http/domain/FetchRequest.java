package io.webvisitor.fetcher.http.domain;

import java.util.Map;

public record FetchRequest(
        String targetId,
        String nodeId,
        String traceId,
        String url,
        String method,
        Map<String, String> headers,
        long timeoutMs
) {
}
