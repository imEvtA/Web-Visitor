package io.webvisitor.parser.orchestrator.adapter;

import io.webvisitor.parser.orchestrator.domain.ValkeyPageReaderPort;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
public class ValkeyPageReaderAdapter implements ValkeyPageReaderPort {

    private final RedisTemplate<String, byte[]> cacheValkeyTemplate;

    public ValkeyPageReaderAdapter(@Qualifier("cacheValkeyTemplate") RedisTemplate<String, byte[]> cacheValkeyTemplate) {
        this.cacheValkeyTemplate = cacheValkeyTemplate;
    }

    @Override
    public Optional<byte[]> readPage(String valkeyKey) {
        if (valkeyKey == null || valkeyKey.isBlank() || !valkeyKey.startsWith("page:")) {
            throw new IllegalArgumentException("valkeyKey must be non-blank and start with 'page:'");
        }
        return Optional.ofNullable(cacheValkeyTemplate.opsForValue().get(valkeyKey));
    }
}
