package io.webvisitor.fetcher;

import io.webvisitor.fetcher.traversal.application.GraphTraversalService;
import io.webvisitor.fetcher.traversal.navigator.GraalJsNavigatorRunner;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(properties = {
        "fetcher.scheduling.enabled=false",
        "spring.kafka.listener.auto-startup=false"
})
class FetcherApplicationContextTest {

    @Autowired
    private GraphTraversalService graphTraversalService;

    @Autowired
    private GraalJsNavigatorRunner navigatorRunner;

    @Autowired
    @Qualifier("cacheValkeyTemplate")
    private RedisTemplate<String, byte[]> cacheValkeyTemplate;

    @Autowired
    @Qualifier("stateValkeyTemplate")
    private StringRedisTemplate stateValkeyTemplate;

    @Test
    void contextLoadsWithoutRedisRepositoryBeanCollisionAndRunsColdNavigatorWithConfiguredTimeout() {
        assertNotNull(graphTraversalService);
        assertNotNull(navigatorRunner);
        assertNotNull(cacheValkeyTemplate);
        assertNotNull(stateValkeyTemplate);

        GraalJsNavigatorRunner.NavigatorResult res = navigatorRunner.navigate(
                "function navigate(ctx, tools) { tools.setShared('picked', ctx.transitionData.children[0]); tools.enqueue('tree_node', { id: ctx.transitionData.children[0] }); }",
                Map.of("nodeId", "root", "transitionData", Map.of("children", List.of("a", "b")))
        );
        assertTrue(res.success(), "Cold-start navigate() must succeed with application.yml timeout: " + res.errorMessage());
        assertEquals(2, res.commands().size());
    }
}
