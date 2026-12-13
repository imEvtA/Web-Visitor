package io.webvisitor.fetcher;

import io.webvisitor.fetcher.traversal.application.GraphTraversalService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest(properties = {
        "fetcher.scheduling.enabled=false",
        "spring.kafka.listener.auto-startup=false"
})
class FetcherApplicationContextTest {

    @Autowired
    private GraphTraversalService graphTraversalService;

    @Autowired
    @Qualifier("cacheValkeyTemplate")
    private RedisTemplate<String, byte[]> cacheValkeyTemplate;

    @Autowired
    @Qualifier("stateValkeyTemplate")
    private StringRedisTemplate stateValkeyTemplate;

    @Test
    void contextLoadsWithoutRedisRepositoryBeanCollision() {
        assertNotNull(graphTraversalService);
        assertNotNull(cacheValkeyTemplate);
        assertNotNull(stateValkeyTemplate);
    }
}
