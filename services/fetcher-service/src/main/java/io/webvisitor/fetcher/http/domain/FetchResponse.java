package io.webvisitor.fetcher.http.domain;

public record FetchResponse(
        int statusCode,
        String contentType,
        byte[] body,
        long latencyMs,
        String networkError
) {
}
