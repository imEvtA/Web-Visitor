package io.webvisitor.fetcher.classifier.domain;

import java.time.Duration;

public interface ValkeyCachePort {

    boolean writeOnce(String key, byte[] payload, Duration ttl);
}
