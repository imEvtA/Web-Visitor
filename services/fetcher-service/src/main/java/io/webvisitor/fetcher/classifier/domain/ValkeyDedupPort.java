package io.webvisitor.fetcher.classifier.domain;

import java.time.Duration;

public interface ValkeyDedupPort {

    boolean isChangedAndUpdate(String key, String contentHash, Duration ttl);
}
