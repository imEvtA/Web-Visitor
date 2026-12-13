package io.webvisitor.fetcher.http.domain;

public interface HttpClientPort {

    FetchResponse execute(FetchRequest request);
}
