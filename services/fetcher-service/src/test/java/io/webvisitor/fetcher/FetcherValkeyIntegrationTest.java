package io.webvisitor.fetcher;

import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.fetcher.classifier.adapter.ValkeyCacheAdapter;
import io.webvisitor.fetcher.classifier.adapter.ValkeyDedupAdapter;
import io.webvisitor.fetcher.traversal.adapter.ValkeyFsmStateAdapter;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("integration")
@SpringBootTest(properties = {
        "fetcher.scheduling.enabled=false",
        "spring.kafka.listener.auto-startup=false"
})
@Testcontainers
class FetcherValkeyIntegrationTest {

    @Container
    static final GenericContainer<?> VALKEY = new GenericContainer<>("valkey/valkey:8-alpine")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("valkey.cache.host", VALKEY::getHost);
        registry.add("valkey.cache.port", () -> VALKEY.getMappedPort(6379));
        registry.add("valkey.state.host", VALKEY::getHost);
        registry.add("valkey.state.port", () -> VALKEY.getMappedPort(6379));
    }

    @Autowired
    private ValkeyCacheAdapter cacheAdapter;

    @Autowired
    private ValkeyDedupAdapter dedupAdapter;

    @Autowired
    private ValkeyFsmStateAdapter fsmStateAdapter;

    @Autowired
    @Qualifier("cacheValkeyTemplate")
    private RedisTemplate<String, byte[]> cacheValkeyTemplate;

    @Test
    void verifiesWriteOnceLuaDedupAndFsmPriorityQueueAgainstValkey() {
        byte[] payload = "<html>ok</html>".getBytes(StandardCharsets.UTF_8);
        assertTrue(cacheAdapter.writeOnce("page:t1:n1:tr1", payload, Duration.ofSeconds(60)));
        assertFalse(cacheAdapter.writeOnce("page:t1:n1:tr1", "overwrite".getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(60)));
        assertArrayEquals(payload, cacheValkeyTemplate.opsForValue().get("page:t1:n1:tr1"));

        assertTrue(dedupAdapter.isChangedAndUpdate("dedup:t1:n1", "sha256:aaa", Duration.ofSeconds(60)));
        assertFalse(dedupAdapter.isChangedAndUpdate("dedup:t1:n1", "sha256:aaa", Duration.ofSeconds(60)));
        assertTrue(dedupAdapter.isChangedAndUpdate("dedup:t1:n1", "sha256:bbb", Duration.ofSeconds(60)));

        fsmStateAdapter.initRun("t1", "run-1", Map.of("event_id", "evt-101"), System.currentTimeMillis() + 5000, Duration.ofSeconds(60));
        FsmStatePort.FsmSnapshot snapshot = fsmStateAdapter.getFsmState("t1").orElseThrow();
        assertEquals("run-1", snapshot.runId());
        assertEquals("evt-101", snapshot.context().get("event_id"));

        fsmStateAdapter.setNodeColor("t1", "run-1", "events", NodeColor.GRAY, Duration.ofSeconds(60));
        assertEquals(NodeColor.GRAY, fsmStateAdapter.getNodeColor("t1", "run-1", "events"));
        assertEquals(NodeColor.WHITE, fsmStateAdapter.getNodeColor("t1", "run-1", "unknown"));
        assertTrue(fsmStateAdapter.hasActiveGrayNodes("t1", "run-1"));

        fsmStateAdapter.setNodeColor("t1", "run-1", "events", NodeColor.BLACK, Duration.ofSeconds(60));
        assertFalse(fsmStateAdapter.hasActiveGrayNodes("t1", "run-1"));

        fsmStateAdapter.enqueueNode("t1", "run-1", "seats", 10.0, Duration.ofSeconds(60));
        fsmStateAdapter.enqueueNode("t1", "run-1", "vip", 100.0, Duration.ofSeconds(60));
        assertFalse(fsmStateAdapter.isQueueEmpty("t1", "run-1"));
        assertEquals("vip", fsmStateAdapter.popHighestPriorityNode("t1", "run-1").orElseThrow());
        assertEquals("seats", fsmStateAdapter.popHighestPriorityNode("t1", "run-1").orElseThrow());
        assertTrue(fsmStateAdapter.popHighestPriorityNode("t1", "run-1").isEmpty());
        assertTrue(fsmStateAdapter.isQueueEmpty("t1", "run-1"));

        fsmStateAdapter.markRunCompleted("t1", "run-1", Duration.ofSeconds(60));
        assertEquals(FsmStatePort.RunStatus.COMPLETED, fsmStateAdapter.getFsmState("t1").orElseThrow().status());
    }
}
