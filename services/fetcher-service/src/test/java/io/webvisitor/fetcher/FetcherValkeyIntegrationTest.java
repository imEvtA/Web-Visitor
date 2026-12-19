package io.webvisitor.fetcher;

import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.fetcher.classifier.adapter.ValkeyCacheAdapter;
import io.webvisitor.fetcher.classifier.adapter.ValkeyDedupAdapter;
import io.webvisitor.fetcher.traversal.adapter.ValkeyFsmStateAdapter;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.fetcher.traversal.domain.TraversalTask;
import io.webvisitor.traversal.model.FrontierMode;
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
import java.util.List;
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

    @Autowired
    @Qualifier("stateValkeyTemplate")
    private StringRedisTemplate stateValkeyTemplate;

    @Test
    void verifiesWriteOnceLuaDedupAndUnifiedFsmAgainstValkey() {
        Duration ttl = Duration.ofSeconds(60);
        byte[] payload = "<html>ok</html>".getBytes(StandardCharsets.UTF_8);
        assertTrue(cacheAdapter.writeOnce("page:t1:n1:tr1", payload, ttl));
        assertFalse(cacheAdapter.writeOnce("page:t1:n1:tr1", "overwrite".getBytes(StandardCharsets.UTF_8), ttl));
        assertArrayEquals(payload, cacheValkeyTemplate.opsForValue().get("page:t1:n1:tr1"));

        assertFalse(dedupAdapter.isDuplicate("dedup:t1:n1", "sha256:aaa"));
        assertTrue(dedupAdapter.isChangedAndUpdate("dedup:t1:n1", "sha256:aaa", ttl));
        assertTrue(dedupAdapter.isDuplicate("dedup:t1:n1", "sha256:aaa"));
        assertFalse(dedupAdapter.isChangedAndUpdate("dedup:t1:n1", "sha256:aaa", ttl));
        assertFalse(dedupAdapter.isDuplicate("dedup:t1:n1", "sha256:bbb"));
        assertTrue(dedupAdapter.isChangedAndUpdate("dedup:t1:n1", "sha256:bbb", ttl));

        long now = System.currentTimeMillis();
        List<String> nodes = List.of("events", "vip", "seats");
        assertTrue(fsmStateAdapter.tryStartRun("t1", "run-1", now, 5000, now + 5000, ttl).started());
        assertFalse(fsmStateAdapter.tryStartRun("t1", "run-2", now + 100, 5000, now + 5100, ttl).started());
        FsmStatePort.FsmSnapshot snapshot = fsmStateAdapter.getFsmState("t1").orElseThrow();
        assertEquals("run-1", snapshot.runId());
        assertEquals(FsmStatePort.RunStatus.IN_PROGRESS, snapshot.status());

        assertTrue(fsmStateAdapter.putShared("t1", "run-1", "event_id", "evt-101", ttl));
        assertEquals("evt-101", fsmStateAdapter.getSharedContext("t1", "run-1").get("event_id"));

        TraversalTask seatsTask = new TraversalTask("task-seats", "run-1", "seats", null, null, 0, 10.0, 0L, 1, false, true, "seats", Map.of(), null);
        TraversalTask vipTask = new TraversalTask("task-vip", "run-1", "vip", null, null, 0, 100.0, 0L, 1, false, false, "vip", Map.of(), null);
        assertTrue(fsmStateAdapter.enqueueTask("t1", seatsTask, FrontierMode.PRIORITY, 100, ttl));
        assertTrue(fsmStateAdapter.enqueueTask("t1", vipTask, FrontierMode.PRIORITY, 100, ttl));
        assertFalse(fsmStateAdapter.isRunQueueEmpty("t1", "run-1", nodes));
        assertFalse(fsmStateAdapter.completeIfIdle("t1", "run-1", nodes, now, ttl));

        TraversalTask claimedVip = fsmStateAdapter.claimNextTask(
                "t1", "run-1", nodes, Map.of("vip", 1, "seats", 1), 2, Map.of(), now + 5000, ttl
        ).orElseThrow();
        assertEquals("vip", claimedVip.nodeId());
        assertEquals(NodeColor.GRAY, fsmStateAdapter.getNodeColor("t1", "run-1", "vip"));
        assertFalse(fsmStateAdapter.completeIfIdle("t1", "run-1", nodes, now, ttl));

        // claimParsedTask keeps task in inflight until releaseInflightTask
        TraversalTask parsedVip = fsmStateAdapter.claimParsedTask(
                "t1", "run-1", claimedVip.taskId(), "vip", now + 10_000, ttl
        ).orElseThrow();
        assertEquals("vip", parsedVip.nodeId());
        assertFalse(fsmStateAdapter.completeIfIdle("t1", "run-1", nodes, now, ttl));
        assertTrue(fsmStateAdapter.claimParsedTask("t1", "run-1", claimedVip.taskId(), "vip", now + 10_000, ttl).isEmpty());

        fsmStateAdapter.releaseInflightTask("t1", "run-1", claimedVip.taskId(), "vip", true, true, ttl);
        assertEquals(NodeColor.BLACK, fsmStateAdapter.getNodeColor("t1", "run-1", "vip"));

        TraversalTask claimedSeats = fsmStateAdapter.claimNextTask(
                "t1", "run-1", nodes, Map.of("vip", 1, "seats", 1), 2, Map.of(), now + 5000, ttl
        ).orElseThrow();
        assertEquals("seats", claimedSeats.nodeId());
        fsmStateAdapter.releaseInflightTask("t1", "run-1", claimedSeats.taskId(), "seats", true, true, ttl);

        assertTrue(fsmStateAdapter.claimNextTask(
                "t1", "run-1", nodes, Map.of("vip", 1, "seats", 1), 2, Map.of(), now + 5000, ttl
        ).isEmpty());
        assertTrue(fsmStateAdapter.isRunQueueEmpty("t1", "run-1", nodes));
        assertTrue(fsmStateAdapter.completeIfIdle("t1", "run-1", nodes, now + 1000, ttl));
        assertEquals(FsmStatePort.RunStatus.COMPLETED, fsmStateAdapter.getFsmState("t1").orElseThrow().status());
        assertFalse(fsmStateAdapter.completeIfIdle("t1", "run-1", nodes, now + 2000, ttl));
    }
}
