package io.webvisitor.fetcher.classifier.adapter;

import io.webvisitor.fetcher.classifier.domain.ValkeyDedupPort;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Atomic Lua-script deduplication check on {@code stateValkey}.
 */
@Component
public class ValkeyDedupAdapter implements ValkeyDedupPort {

    private static final DefaultRedisScript<Long> DEDUP_SCRIPT = new DefaultRedisScript<>(
            "local prev = redis.call('GET', KEYS[1]) " +
                    "if prev == ARGV[1] then return 0 end " +
                    "redis.call('SET', KEYS[1], ARGV[1], 'EX', tonumber(ARGV[2])) " +
                    "return 1",
            Long.class
    );

    private final StringRedisTemplate stateValkeyTemplate;

    public ValkeyDedupAdapter(@Qualifier("stateValkeyTemplate") StringRedisTemplate stateValkeyTemplate) {
        this.stateValkeyTemplate = stateValkeyTemplate;
    }

    @Override
    public boolean isDuplicate(String key, String contentHash) {
        Objects.requireNonNull(contentHash, "contentHash must not be null");
        String prev = stateValkeyTemplate.opsForValue().get(key);
        return contentHash.equals(prev);
    }

    @Override
    public boolean isChangedAndUpdate(String key, String contentHash, Duration ttl) {
        Objects.requireNonNull(contentHash, "contentHash must not be null");
        if (ttl == null || ttl.toSeconds() <= 0) {
            throw new IllegalArgumentException("TTL must be >= 1 second, got: " + ttl);
        }
        long ttlSeconds = ttl.toSeconds();
        Long result = stateValkeyTemplate.execute(DEDUP_SCRIPT, List.of(key), contentHash, String.valueOf(ttlSeconds));
        return Long.valueOf(1L).equals(result);
    }
}
