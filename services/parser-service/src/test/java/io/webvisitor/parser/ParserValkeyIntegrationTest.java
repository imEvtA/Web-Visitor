package io.webvisitor.parser;

import io.webvisitor.parser.orchestrator.adapter.ValkeyPageReaderAdapter;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("integration")
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false"
})
@Testcontainers
class ParserValkeyIntegrationTest {

    @Container
    static final GenericContainer<?> VALKEY = new GenericContainer<>("valkey/valkey:8-alpine")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("valkey.cache.host", VALKEY::getHost);
        registry.add("valkey.cache.port", () -> VALKEY.getMappedPort(6379));
    }

    @Autowired
    private ValkeyPageReaderAdapter pageReaderAdapter;

    @Autowired
    @Qualifier("cacheValkeyTemplate")
    private RedisTemplate<String, byte[]> cacheValkeyTemplate;

    @Test
    void readsPageKeysWithoutDeletingOrModifyingTtlOrData() {
        String key = "page:t1:events:tr-it-1";
        byte[] payload = "<html><body><h1>Concert</h1></body></html>".getBytes(StandardCharsets.UTF_8);
        cacheValkeyTemplate.opsForValue().set(key, payload, Duration.ofSeconds(120));

        Long ttlBefore = cacheValkeyTemplate.getExpire(key, TimeUnit.SECONDS);
        assertTrue(ttlBefore != null && ttlBefore > 0 && ttlBefore <= 120);

        Optional<byte[]> firstRead = pageReaderAdapter.readPage(key);
        Optional<byte[]> secondRead = pageReaderAdapter.readPage(key);
        assertTrue(firstRead.isPresent());
        assertTrue(secondRead.isPresent());
        assertArrayEquals(payload, firstRead.get());
        assertArrayEquals(payload, secondRead.get());

        // Key and TTL remain intact after reads (rely on TTL, never delete)
        assertArrayEquals(payload, cacheValkeyTemplate.opsForValue().get(key));
        Long ttlAfter = cacheValkeyTemplate.getExpire(key, TimeUnit.SECONDS);
        assertTrue(ttlAfter != null && ttlAfter > 0 && ttlAfter <= 120);

        assertEquals(Optional.empty(), pageReaderAdapter.readPage("page:t1:events:missing"));
        assertThrows(IllegalArgumentException.class, () -> pageReaderAdapter.readPage(null));
        assertThrows(IllegalArgumentException.class, () -> pageReaderAdapter.readPage("   "));
        assertThrows(IllegalArgumentException.class, () -> pageReaderAdapter.readPage("fsm:t1:state"));
    }
}
