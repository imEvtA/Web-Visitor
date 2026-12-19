package io.webvisitor.fetcher.traversal.adapter;

import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.fetcher.traversal.domain.TraversalTask;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ValkeyFsmStateAdapterTest {

    @Test
    @SuppressWarnings("unchecked")
    void claimNextTaskReturnsEmptyOnEmptyArrayAndUsesEmptyTableInLua() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValkeyFsmStateAdapter adapter = new ValkeyFsmStateAdapter(redisTemplate, new ObjectMapper());
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of());

        Optional<TraversalTask> result = adapter.claimNextTask(
                "target-1", "run-1", List.of("node-a"), Map.of("node-a", 2), 2, Map.of(), 999999L, Duration.ofSeconds(60)
        );

        assertTrue(result.isEmpty());
        ArgumentCaptor<RedisScript<List>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisTemplate).execute(scriptCaptor.capture(), anyList(), any(Object[].class));
        String lua = scriptCaptor.getValue().getScriptAsString();
        assertFalse(lua.contains("return nil"), "CLAIM_NEXT_TASK_SCRIPT must not return Lua nil");
        assertTrue(lua.contains("return {}"), "CLAIM_NEXT_TASK_SCRIPT must return empty table {}");
    }

    @Test
    @SuppressWarnings("unchecked")
    void claimParsedTaskDeserializesUsesEmptyTableAndFailsFastOnMalformedResult() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ObjectMapper mapper = new ObjectMapper();
        ValkeyFsmStateAdapter adapter = new ValkeyFsmStateAdapter(redisTemplate, mapper);
        TraversalTask sample = new TraversalTask(
                "task-1", "run-1", "node-a", null, null, 0, 1.0, 0L, 1, false, false, "node-a", Map.of("k", "v"), null
        );
        String taskJson = mapper.writeValueAsString(sample);

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of("1", taskJson));

        Optional<TraversalTask> result = adapter.claimParsedTask(
                "target-1", "run-1", "task-1", "node-a", 999999L, Duration.ofSeconds(60)
        );
        assertTrue(result.isPresent());
        assertEquals("task-1", result.get().taskId());
        assertEquals("node-a", result.get().nodeId());
        assertEquals(Map.of("k", "v"), result.get().frameContext());

        ArgumentCaptor<RedisScript<List>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisTemplate).execute(scriptCaptor.capture(), anyList(), any(Object[].class));
        String lua = scriptCaptor.getValue().getScriptAsString();
        assertFalse(lua.contains("return nil"), "CLAIM_PARSED_TASK_SCRIPT must not return Lua nil");
        assertTrue(lua.contains("return {}"), "CLAIM_PARSED_TASK_SCRIPT must return empty table {}");

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(Collections.singletonList(null));
        assertThrows(
                IllegalStateException.class,
                () -> adapter.claimParsedTask("target-1", "run-1", "task-1", "node-a", 999999L, Duration.ofSeconds(60))
        );
    }

    @Test
    void tryStartRunSnapshotUsesUnifiedFields() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValkeyFsmStateAdapter adapter = new ValkeyFsmStateAdapter(redisTemplate, new ObjectMapper());
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of("1", "old-run"));

        FsmStatePort.StartRunResult started = adapter.tryStartRun(
                "target-1", "run-2", 1000L, 500L, 15000L, Duration.ofSeconds(60)
        );
        assertTrue(started.started());
        assertEquals("old-run", started.supersededRunId());
    }
}
