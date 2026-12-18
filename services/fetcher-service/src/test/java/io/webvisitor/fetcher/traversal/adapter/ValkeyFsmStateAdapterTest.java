package io.webvisitor.fetcher.traversal.adapter;

import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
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
import java.util.Set;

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
    void claimNextNodeReturnsEmptyOnEmptyArrayAndUsesEmptyTableInLua() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValkeyFsmStateAdapter adapter = new ValkeyFsmStateAdapter(redisTemplate, new ObjectMapper());
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of());

        Optional<FsmStatePort.ClaimedNode> result = adapter.claimNextNode(
                "target-1", "run-1", "trace-1", Set.of(), Duration.ofSeconds(60)
        );

        assertTrue(result.isEmpty());
        ArgumentCaptor<RedisScript<List>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisTemplate).execute(scriptCaptor.capture(), anyList(), any(Object[].class));
        String lua = scriptCaptor.getValue().getScriptAsString();
        assertFalse(lua.contains("return nil"), "CLAIM_NEXT_NODE_SCRIPT must not return Lua nil");
        assertTrue(lua.contains("return {}"), "CLAIM_NEXT_NODE_SCRIPT must return empty table {}");
    }

    @Test
    @SuppressWarnings("unchecked")
    void claimNextNodeReturnsClaimedNodeOnValidResult() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValkeyFsmStateAdapter adapter = new ValkeyFsmStateAdapter(redisTemplate, new ObjectMapper());
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of("node-a", "{\"k\":\"v\"}"));

        Optional<FsmStatePort.ClaimedNode> result = adapter.claimNextNode(
                "target-1", "run-1", "trace-1", Set.of(), Duration.ofSeconds(60)
        );

        assertTrue(result.isPresent());
        assertEquals("node-a", result.get().nodeId());
        assertEquals(Map.of("k", "v"), result.get().context());
    }

    @Test
    @SuppressWarnings("unchecked")
    void claimNextNodeFailsFastOnMalformedSingletonNullResult() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValkeyFsmStateAdapter adapter = new ValkeyFsmStateAdapter(redisTemplate, new ObjectMapper());
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(Collections.singletonList(null));

        assertThrows(
                IllegalStateException.class,
                () -> adapter.claimNextNode("target-1", "run-1", "trace-1", Set.of(), Duration.ofSeconds(60))
        );
    }
}
