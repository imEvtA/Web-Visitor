package io.webvisitor.fetcher.traversal.adapter;

import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.valkey.ValkeyKeys;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Valkey-backed FSM state store using {@code Hash} for colors/context and {@code ZSET} ({@code ZPOPMAX}) for priorities.
 */
@Component
public class ValkeyFsmStateAdapter implements FsmStatePort {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final StringRedisTemplate stateValkeyTemplate;
    private final ObjectMapper objectMapper;

    public ValkeyFsmStateAdapter(
            @Qualifier("stateValkeyTemplate") StringRedisTemplate stateValkeyTemplate,
            ObjectMapper objectMapper
    ) {
        this.stateValkeyTemplate = stateValkeyTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public void initRun(String targetId, String runId, Map<String, Object> context, long timeoutAtMs, Duration ttl) {
        String key = ValkeyKeys.fsmKey(targetId);
        long now = System.currentTimeMillis();
        String contextJson = objectMapper.writeValueAsString(context != null ? context : Map.of());
        stateValkeyTemplate.opsForHash().putAll(key, Map.of(
                "run_id", runId,
                "status", RunStatus.IN_PROGRESS.name(),
                "context_json", contextJson,
                "last_transition_at", String.valueOf(now),
                "timeout_at", String.valueOf(timeoutAtMs)
        ));
        stateValkeyTemplate.expire(key, ttl);
    }

    @Override
    public Optional<FsmSnapshot> getFsmState(String targetId) {
        String key = ValkeyKeys.fsmKey(targetId);
        Map<Object, Object> entries = stateValkeyTemplate.opsForHash().entries(key);
        if (entries.isEmpty() || entries.get("run_id") == null) {
            return Optional.empty();
        }
        String runId = String.valueOf(entries.get("run_id"));
        RunStatus status = parseStatus(entries.get("status"));
        String contextJson = entries.get("context_json") != null ? String.valueOf(entries.get("context_json")) : "{}";
        Map<String, Object> context = objectMapper.readValue(contextJson, MAP_TYPE);
        long lastTransitionAt = parseLong(entries.get("last_transition_at"), 0L);
        long timeoutAt = parseLong(entries.get("timeout_at"), 0L);
        return Optional.of(new FsmSnapshot(runId, status, context, lastTransitionAt, timeoutAt));
    }

    @Override
    public void updateContext(String targetId, Map<String, Object> context, long timeoutAtMs, Duration ttl) {
        String key = ValkeyKeys.fsmKey(targetId);
        long now = System.currentTimeMillis();
        String contextJson = objectMapper.writeValueAsString(context != null ? context : Map.of());
        stateValkeyTemplate.opsForHash().putAll(key, Map.of(
                "context_json", contextJson,
                "last_transition_at", String.valueOf(now),
                "timeout_at", String.valueOf(timeoutAtMs)
        ));
        stateValkeyTemplate.expire(key, ttl);
    }

    @Override
    public void markRunCompleted(String targetId, String runId, Duration ttl) {
        String key = ValkeyKeys.fsmKey(targetId);
        Object currentRunId = stateValkeyTemplate.opsForHash().get(key, "run_id");
        if (runId.equals(currentRunId)) {
            stateValkeyTemplate.opsForHash().putAll(key, Map.of(
                    "status", RunStatus.COMPLETED.name(),
                    "last_transition_at", String.valueOf(System.currentTimeMillis())
            ));
            stateValkeyTemplate.expire(key, ttl);
        }
    }

    @Override
    public void setNodeColor(String targetId, String runId, String nodeId, NodeColor color, Duration ttl) {
        String key = ValkeyKeys.fsmColorsKey(targetId, runId);
        stateValkeyTemplate.opsForHash().put(key, nodeId, color.name());
        stateValkeyTemplate.expire(key, ttl);
    }

    @Override
    public NodeColor getNodeColor(String targetId, String runId, String nodeId) {
        String key = ValkeyKeys.fsmColorsKey(targetId, runId);
        Object raw = stateValkeyTemplate.opsForHash().get(key, nodeId);
        if (raw == null) {
            return NodeColor.WHITE;
        }
        return NodeColor.valueOf(String.valueOf(raw));
    }

    @Override
    public boolean hasActiveGrayNodes(String targetId, String runId) {
        String key = ValkeyKeys.fsmColorsKey(targetId, runId);
        List<Object> values = stateValkeyTemplate.opsForHash().values(key);
        return values.stream().anyMatch(v -> NodeColor.GRAY.name().equals(String.valueOf(v)));
    }

    @Override
    public void enqueueNode(String targetId, String runId, String nodeId, double priority, Duration ttl) {
        String key = ValkeyKeys.fsmQueueKey(targetId, runId);
        stateValkeyTemplate.opsForZSet().add(key, nodeId, priority);
        stateValkeyTemplate.expire(key, ttl);
    }

    @Override
    public Optional<String> popHighestPriorityNode(String targetId, String runId) {
        String key = ValkeyKeys.fsmQueueKey(targetId, runId);
        ZSetOperations.TypedTuple<String> popped = stateValkeyTemplate.opsForZSet().popMax(key);
        if (popped == null || popped.getValue() == null) {
            return Optional.empty();
        }
        return Optional.of(popped.getValue());
    }

    @Override
    public boolean isQueueEmpty(String targetId, String runId) {
        String key = ValkeyKeys.fsmQueueKey(targetId, runId);
        Long size = stateValkeyTemplate.opsForZSet().zCard(key);
        return size == null || size == 0L;
    }

    private static RunStatus parseStatus(Object raw) {
        if (raw == null) {
            return RunStatus.IN_PROGRESS;
        }
        try {
            return RunStatus.valueOf(String.valueOf(raw));
        } catch (IllegalArgumentException ex) {
            return RunStatus.IN_PROGRESS;
        }
    }

    private static long parseLong(Object val, long fallback) {
        if (val == null) {
            return fallback;
        }
        try {
            return Long.parseLong(String.valueOf(val));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}
