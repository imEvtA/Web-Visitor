package io.webvisitor.parser;

import io.webvisitor.parser.orchestrator.application.ParserOrchestratorService;
import io.webvisitor.parser.vm.domain.ScriptRunnerPort;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;

import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false"
})
class ParserApplicationContextTest {

    @Autowired
    private ParserOrchestratorService orchestratorService;

    @Autowired
    private ScriptRunnerPort scriptRunner;

    @Autowired
    @Qualifier("cacheValkeyTemplate")
    private RedisTemplate<String, byte[]> cacheValkeyTemplate;

    @Test
    void contextLoadsCleanlyWithReadOnlyCacheValkeyAndGraalJs() {
        assertNotNull(orchestratorService);
        assertNotNull(scriptRunner);
        assertNotNull(cacheValkeyTemplate);
    }
}
