package io.webvisitor.fetcher.classifier.domain;

import java.time.Duration;

public interface ValkeyDedupPort {

    boolean isDuplicate(String key, String contentHash);

    boolean isChangedAndUpdate(String key, String contentHash, Duration ttl);
}
