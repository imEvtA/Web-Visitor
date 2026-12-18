package io.webvisitor.fetcher.classifier.adapter;

import io.webvisitor.fetcher.classifier.domain.ValkeyCachePort;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Write-Once Valkey adapter using {@code SET ... NX EX}. Never deletes keys manually.
 */
@Component
public class ValkeyCacheAdapter implements ValkeyCachePort {

    private final RedisTemplate<String, byte[]> cacheValkeyTemplate;

    public ValkeyCacheAdapter(@Qualifier("cacheValkeyTemplate") RedisTemplate<String, byte[]> cacheValkeyTemplate) {
        this.cacheValkeyTemplate = cacheValkeyTemplate;
    }

    @Override
    public boolean writeOnce(String key, byte[] payload, Duration ttl) {
        if (ttl == null || ttl.toSeconds() <= 0) {
            throw new IllegalArgumentException("TTL must be >= 1 second, got: " + ttl);
        }
        Boolean ack = cacheValkeyTemplate.opsForValue().setIfAbsent(key, payload, ttl);
        return Boolean.TRUE.equals(ack);
    }
}
