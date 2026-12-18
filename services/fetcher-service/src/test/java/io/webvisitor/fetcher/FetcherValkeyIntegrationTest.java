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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    @Autowired
    @Qualifier("stateValkeyTemplate")
    private StringRedisTemplate stateValkeyTemplate;

    @Test
    void verifiesWriteOnceLuaDedupAndFsmPriorityQueueAgainstValkey() {
        byte[] payload = "<html>ok</html>".getBytes(StandardCharsets.UTF_8);
        assertTrue(cacheAdapter.writeOnce("page:t1:n1:tr1", payload, Duration.ofSeconds(60)));
        assertFalse(cacheAdapter.writeOnce("page:t1:n1:tr1", "overwrite".getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(60)));
        assertArrayEquals(payload, cacheValkeyTemplate.opsForValue().get("page:t1:n1:tr1"));

        assertFalse(dedupAdapter.isDuplicate("dedup:t1:n1", "sha256:aaa"));
        assertTrue(dedupAdapter.isChangedAndUpdate("dedup:t1:n1", "sha256:aaa", Duration.ofSeconds(60)));
        assertTrue(dedupAdapter.isDuplicate("dedup:t1:n1", "sha256:aaa"));
        assertFalse(dedupAdapter.isChangedAndUpdate("dedup:t1:n1", "sha256:aaa", Duration.ofSeconds(60)));
        assertFalse(dedupAdapter.isDuplicate("dedup:t1:n1", "sha256:bbb"));
        assertTrue(dedupAdapter.isChangedAndUpdate("dedup:t1:n1", "sha256:bbb", Duration.ofSeconds(60)));

        long now = System.currentTimeMillis();
        assertTrue(fsmStateAdapter.tryStartRun("t1", "run-1", Map.of("event_id", "evt-101"), now, 5000, now + 5000, Duration.ofSeconds(60)));
        assertFalse(fsmStateAdapter.tryStartRun("t1", "run-2", Map.of(), now + 100, 5000, now + 5100, Duration.ofSeconds(60)));
        FsmStatePort.FsmSnapshot snapshot = fsmStateAdapter.getFsmState("t1").orElseThrow();
        assertEquals("run-1", snapshot.runId());
        assertEquals("evt-101", snapshot.context().get("event_id"));

        assertTrue(fsmStateAdapter.updateContext("t1", "run-1", Map.of("event_id", "evt-102"), now + 6000, Duration.ofSeconds(60)));
        assertFalse(fsmStateAdapter.updateContext("t1", "wrong-run", Map.of("event_id", "bad"), now + 6000, Duration.ofSeconds(60)));
        assertEquals("evt-102", fsmStateAdapter.getFsmState("t1").orElseThrow().context().get("event_id"));

        fsmStateAdapter.registerTrace("t1", "run-1", "trace-1", "events", Duration.ofSeconds(60));
        assertFalse(fsmStateAdapter.consumeTrace("t1", "run-1", "trace-1", "wrong-node"));
        assertTrue(fsmStateAdapter.consumeTrace("t1", "run-1", "trace-1", "events"));
        assertFalse(fsmStateAdapter.consumeTrace("t1", "run-1", "trace-1", "events"));

        fsmStateAdapter.setNodeColor("t1", "run-1", "events", NodeColor.GRAY, Duration.ofSeconds(60));
        assertEquals(NodeColor.GRAY, fsmStateAdapter.getNodeColor("t1", "run-1", "events"));
        assertEquals(NodeColor.WHITE, fsmStateAdapter.getNodeColor("t1", "run-1", "unknown"));
        assertTrue(fsmStateAdapter.hasActiveGrayNodes("t1", "run-1"));
        assertFalse(fsmStateAdapter.completeIfIdle("t1", "run-1", now, Duration.ofSeconds(60)));

        fsmStateAdapter.setNodeColor("t1", "run-1", "events", NodeColor.BLACK, Duration.ofSeconds(60));
        assertFalse(fsmStateAdapter.hasActiveGrayNodes("t1", "run-1"));

        fsmStateAdapter.enqueueNode("t1", "run-1", "events", 200.0, Duration.ofSeconds(60));
        fsmStateAdapter.enqueueNode("t1", "run-1", "seats", 10.0, Duration.ofSeconds(60));
        fsmStateAdapter.enqueueNode("t1", "run-1", "vip", 100.0, Duration.ofSeconds(60));
        assertFalse(fsmStateAdapter.isQueueEmpty("t1", "run-1"));
        assertFalse(fsmStateAdapter.completeIfIdle("t1", "run-1", now, Duration.ofSeconds(60)));

        // claimNextNode skips non-revisit BLACK ("events") and claims highest-priority WHITE ("vip")
        FsmStatePort.ClaimedNode claimedVip = fsmStateAdapter
                .claimNextNode("t1", "run-1", "trace-vip", Set.of("seats"), Duration.ofSeconds(60))
                .orElseThrow();
        assertEquals("vip", claimedVip.nodeId());
        assertEquals("evt-102", claimedVip.context().get("event_id"));
        assertEquals(NodeColor.GRAY, fsmStateAdapter.getNodeColor("t1", "run-1", "vip"));
        assertFalse(fsmStateAdapter.completeIfIdle("t1", "run-1", now, Duration.ofSeconds(60)));

        assertTrue(fsmStateAdapter.consumeTrace("t1", "run-1", "trace-vip", "vip"));
        fsmStateAdapter.setNodeColor("t1", "run-1", "vip", NodeColor.BLACK, Duration.ofSeconds(60));

        // Revisit-allowed BLACK node ("seats") is claimed when in revisitAllowedNodeIds
        fsmStateAdapter.setNodeColor("t1", "run-1", "seats", NodeColor.BLACK, Duration.ofSeconds(60));
        FsmStatePort.ClaimedNode claimedSeats = fsmStateAdapter
                .claimNextNode("t1", "run-1", "trace-seats", Set.of("seats"), Duration.ofSeconds(60))
                .orElseThrow();
        assertEquals("seats", claimedSeats.nodeId());
        assertTrue(fsmStateAdapter.consumeTrace("t1", "run-1", "trace-seats", "seats"));
        fsmStateAdapter.setNodeColor("t1", "run-1", "seats", NodeColor.BLACK, Duration.ofSeconds(60));

        assertTrue(fsmStateAdapter.claimNextNode("t1", "run-1", "trace-none", Set.of(), Duration.ofSeconds(60)).isEmpty());
        assertTrue(fsmStateAdapter.isQueueEmpty("t1", "run-1"));

        assertTrue(fsmStateAdapter.completeIfIdle("t1", "run-1", now + 1000, Duration.ofSeconds(60)));
        assertEquals(FsmStatePort.RunStatus.COMPLETED, fsmStateAdapter.getFsmState("t1").orElseThrow().status());
        assertFalse(fsmStateAdapter.updateContext("t1", "run-1", Map.of("x", 1), now + 7000, Duration.ofSeconds(60)));
        assertFalse(fsmStateAdapter.completeIfIdle("t1", "run-1", now + 2000, Duration.ofSeconds(60)));

        // Corrupted/null context_json fails fast with IllegalStateException
        stateValkeyTemplate.opsForHash().put("fsm:t1", "context_json", "null");
        assertThrows(IllegalStateException.class, () -> fsmStateAdapter.getFsmState("t1"));
    }
}
