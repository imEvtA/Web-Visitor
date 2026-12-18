package io.webvisitor.fetcher.traversal.adapter;

import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.valkey.ValkeyKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Valkey-backed FSM state store using atomic Lua scripts for CAS on {@code run_id} and TTL safety,
 * {@code Hash} for colors/traces/context, and {@code ZSET} ({@code ZPOPMAX}) for priorities.
 */
@Component
public class ValkeyFsmStateAdapter implements FsmStatePort {

    private static final Logger log = LoggerFactory.getLogger(ValkeyFsmStateAdapter.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static final DefaultRedisScript<Long> TRY_START_RUN_SCRIPT = new DefaultRedisScript<>(
            "local runId = redis.call('HGET', KEYS[1], 'run_id') " +
                    "local now = tonumber(ARGV[4]) " +
                    "local interval = tonumber(ARGV[7]) " +
                    "if runId then " +
                    "  local status = redis.call('HGET', KEYS[1], 'status') " +
                    "  if status == 'COMPLETED' then " +
                    "    local last = tonumber(redis.call('HGET', KEYS[1], 'last_transition_at')) or 0 " +
                    "    if (now - last) < interval then return 0 end " +
                    "  else " +
                    "    local timeoutAt = tonumber(redis.call('HGET', KEYS[1], 'timeout_at')) or 0 " +
                    "    if now < timeoutAt then return 0 end " +
                    "  end " +
                    "end " +
                    "redis.call('DEL', KEYS[1]) " +
                    "redis.call('HSET', KEYS[1], 'run_id', ARGV[1], 'status', ARGV[2], " +
                    "'context_json', ARGV[3], 'last_transition_at', ARGV[4], 'timeout_at', ARGV[5]) " +
                    "redis.call('EXPIRE', KEYS[1], tonumber(ARGV[6])) " +
                    "return 1",
            Long.class
    );

    private static final DefaultRedisScript<Long> UPDATE_CONTEXT_CAS_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], 'run_id') ~= ARGV[1] " +
                    "or redis.call('HGET', KEYS[1], 'status') ~= 'IN_PROGRESS' then return 0 end " +
                    "redis.call('HSET', KEYS[1], 'context_json', ARGV[2], 'last_transition_at', ARGV[3], 'timeout_at', ARGV[4]) " +
                    "redis.call('EXPIRE', KEYS[1], tonumber(ARGV[5])) " +
                    "return 1",
            Long.class
    );

    private static final DefaultRedisScript<Long> MARK_COMPLETED_CAS_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], 'run_id') ~= ARGV[1] " +
                    "or redis.call('HGET', KEYS[1], 'status') ~= 'IN_PROGRESS' then return 0 end " +
                    "redis.call('HSET', KEYS[1], 'status', 'COMPLETED', 'last_transition_at', ARGV[2]) " +
                    "redis.call('EXPIRE', KEYS[1], tonumber(ARGV[3])) " +
                    "return 1",
            Long.class
    );

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> CLAIM_NEXT_NODE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], 'run_id') ~= ARGV[1] " +
                    "or redis.call('HGET', KEYS[1], 'status') ~= 'IN_PROGRESS' then return nil end " +
                    "local revisit = {} " +
                    "for i = 4, #ARGV do revisit[ARGV[i]] = true end " +
                    "local ttl = tonumber(ARGV[3]) " +
                    "while true do " +
                    "  local popped = redis.call('ZPOPMAX', KEYS[2], 1) " +
                    "  if not popped or #popped == 0 then return nil end " +
                    "  local nodeId = popped[1] " +
                    "  local color = redis.call('HGET', KEYS[3], nodeId) " +
                    "  if color ~= 'GRAY' and (color ~= 'BLACK' or revisit[nodeId]) then " +
                    "    redis.call('HSET', KEYS[3], nodeId, 'GRAY') " +
                    "    redis.call('EXPIRE', KEYS[3], ttl) " +
                    "    redis.call('HSET', KEYS[4], ARGV[2], nodeId) " +
                    "    redis.call('EXPIRE', KEYS[4], ttl) " +
                    "    local ctx = redis.call('HGET', KEYS[1], 'context_json') or '{}' " +
                    "    return {nodeId, ctx} " +
                    "  end " +
                    "end",
            List.class
    );

    private static final DefaultRedisScript<Long> COMPLETE_IF_IDLE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], 'run_id') ~= ARGV[1] " +
                    "or redis.call('HGET', KEYS[1], 'status') ~= 'IN_PROGRESS' then return 0 end " +
                    "if redis.call('ZCARD', KEYS[2]) ~= 0 then return 0 end " +
                    "local colors = redis.call('HVALS', KEYS[3]) " +
                    "for i = 1, #colors do " +
                    "  if colors[i] == 'GRAY' then return 0 end " +
                    "end " +
                    "redis.call('HSET', KEYS[1], 'status', 'COMPLETED', 'last_transition_at', ARGV[2]) " +
                    "redis.call('EXPIRE', KEYS[1], tonumber(ARGV[3])) " +
                    "return 1",
            Long.class
    );

    private static final DefaultRedisScript<Long> HSET_EXPIRE_SCRIPT = new DefaultRedisScript<>(
            "redis.call('HSET', KEYS[1], ARGV[1], ARGV[2]) " +
                    "redis.call('EXPIRE', KEYS[1], tonumber(ARGV[3])) " +
                    "return 1",
            Long.class
    );

    private static final DefaultRedisScript<Long> ZADD_EXPIRE_SCRIPT = new DefaultRedisScript<>(
            "redis.call('ZADD', KEYS[1], tonumber(ARGV[1]), ARGV[2]) " +
                    "redis.call('EXPIRE', KEYS[1], tonumber(ARGV[3])) " +
                    "return 1",
            Long.class
    );

    private static final DefaultRedisScript<Long> CONSUME_TRACE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], ARGV[1]) == ARGV[2] then " +
                    "  redis.call('HDEL', KEYS[1], ARGV[1]) " +
                    "  return 1 " +
                    "end " +
                    "return 0",
            Long.class
    );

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
    public boolean tryStartRun(
            String targetId,
            String runId,
            Map<String, Object> context,
            long nowMs,
            long intervalMs,
            long timeoutAtMs,
            Duration ttl
    ) {
        long ttlSeconds = requirePositiveTtlSeconds(ttl);
        String key = ValkeyKeys.fsmKey(targetId);
        String contextJson = objectMapper.writeValueAsString(context != null ? context : Map.of());
        Long result = stateValkeyTemplate.execute(
                TRY_START_RUN_SCRIPT,
                List.of(key),
                runId,
                RunStatus.IN_PROGRESS.name(),
                contextJson,
                String.valueOf(nowMs),
                String.valueOf(timeoutAtMs),
                String.valueOf(ttlSeconds),
                String.valueOf(intervalMs)
        );
        return Long.valueOf(1L).equals(result);
    }

    @Override
    public Optional<FsmSnapshot> getFsmState(String targetId) {
        String key = ValkeyKeys.fsmKey(targetId);
        Map<Object, Object> entries = stateValkeyTemplate.opsForHash().entries(key);
        if (entries.isEmpty() || entries.get("run_id") == null) {
            return Optional.empty();
        }
        String runId = String.valueOf(entries.get("run_id"));
        RunStatus status = parseStatus(targetId, runId, entries.get("status"));
        String contextJson = entries.get("context_json") != null ? String.valueOf(entries.get("context_json")) : "{}";
        Map<String, Object> context = parseContextJson(targetId, runId, contextJson);
        long lastTransitionAt = parseLong(targetId, runId, "last_transition_at", entries.get("last_transition_at"));
        long timeoutAt = parseLong(targetId, runId, "timeout_at", entries.get("timeout_at"));
        return Optional.of(new FsmSnapshot(runId, status, context, lastTransitionAt, timeoutAt));
    }

    @Override
    public boolean updateContext(String targetId, String runId, Map<String, Object> context, long timeoutAtMs, Duration ttl) {
        long ttlSeconds = requirePositiveTtlSeconds(ttl);
        String key = ValkeyKeys.fsmKey(targetId);
        long now = System.currentTimeMillis();
        String contextJson = objectMapper.writeValueAsString(context != null ? context : Map.of());
        Long result = stateValkeyTemplate.execute(
                UPDATE_CONTEXT_CAS_SCRIPT,
                List.of(key),
                runId,
                contextJson,
                String.valueOf(now),
                String.valueOf(timeoutAtMs),
                String.valueOf(ttlSeconds)
        );
        return Long.valueOf(1L).equals(result);
    }

    @Override
    public void markRunCompleted(String targetId, String runId, Duration ttl) {
        long ttlSeconds = requirePositiveTtlSeconds(ttl);
        String key = ValkeyKeys.fsmKey(targetId);
        stateValkeyTemplate.execute(
                MARK_COMPLETED_CAS_SCRIPT,
                List.of(key),
                runId,
                String.valueOf(System.currentTimeMillis()),
                String.valueOf(ttlSeconds)
        );
    }

    @Override
    public Optional<ClaimedNode> claimNextNode(
            String targetId,
            String runId,
            String traceId,
            Set<String> revisitAllowedNodeIds,
            Duration ttl
    ) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be null or blank");
        }
        if (traceId == null || traceId.isBlank()) {
            throw new IllegalArgumentException("traceId must not be null or blank");
        }
        long ttlSeconds = requirePositiveTtlSeconds(ttl);
        List<String> keys = List.of(
                ValkeyKeys.fsmKey(targetId),
                ValkeyKeys.fsmQueueKey(targetId, runId),
                ValkeyKeys.fsmColorsKey(targetId, runId),
                ValkeyKeys.fsmTracesKey(targetId, runId)
        );
        List<String> args = new ArrayList<>();
        args.add(runId);
        args.add(traceId);
        args.add(String.valueOf(ttlSeconds));
        if (revisitAllowedNodeIds != null) {
            for (String nodeId : revisitAllowedNodeIds) {
                if (nodeId != null && !nodeId.isBlank()) {
                    args.add(nodeId);
                }
            }
        }
        List<?> result = stateValkeyTemplate.execute(CLAIM_NEXT_NODE_SCRIPT, keys, args.toArray());
        if (result == null || result.isEmpty()) {
            return Optional.empty();
        }
        if (result.size() < 2 || result.get(0) == null) {
            throw new IllegalStateException(
                    "Unexpected claimNextNode script result for target '" + targetId + "' run '" + runId + "': " + result
            );
        }
        String nodeId = String.valueOf(result.get(0));
        String contextJson = result.get(1) != null ? String.valueOf(result.get(1)) : "{}";
        Map<String, Object> context = parseContextJson(targetId, runId, contextJson);
        return Optional.of(new ClaimedNode(nodeId, context));
    }

    @Override
    public boolean completeIfIdle(String targetId, String runId, long nowMs, Duration ttl) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId must not be null or blank");
        }
        long ttlSeconds = requirePositiveTtlSeconds(ttl);
        List<String> keys = List.of(
                ValkeyKeys.fsmKey(targetId),
                ValkeyKeys.fsmQueueKey(targetId, runId),
                ValkeyKeys.fsmColorsKey(targetId, runId)
        );
        Long result = stateValkeyTemplate.execute(
                COMPLETE_IF_IDLE_SCRIPT,
                keys,
                runId,
                String.valueOf(nowMs),
                String.valueOf(ttlSeconds)
        );
        return Long.valueOf(1L).equals(result);
    }

    @Override
    public void setNodeColor(String targetId, String runId, String nodeId, NodeColor color, Duration ttl) {
        long ttlSeconds = requirePositiveTtlSeconds(ttl);
        String key = ValkeyKeys.fsmColorsKey(targetId, runId);
        stateValkeyTemplate.execute(
                HSET_EXPIRE_SCRIPT,
                List.of(key),
                nodeId,
                color.name(),
                String.valueOf(ttlSeconds)
        );
    }

    @Override
    public NodeColor getNodeColor(String targetId, String runId, String nodeId) {
        String key = ValkeyKeys.fsmColorsKey(targetId, runId);
        Object raw = stateValkeyTemplate.opsForHash().get(key, nodeId);
        if (raw == null) {
            return NodeColor.WHITE;
        }
        try {
            return NodeColor.valueOf(String.valueOf(raw));
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "Corrupted node color '" + raw + "' in Valkey for target '" + targetId
                            + "' run '" + runId + "' node '" + nodeId + "'",
                    ex
            );
        }
    }

    @Override
    public boolean hasActiveGrayNodes(String targetId, String runId) {
        String key = ValkeyKeys.fsmColorsKey(targetId, runId);
        List<Object> values = stateValkeyTemplate.opsForHash().values(key);
        return values.stream().anyMatch(v -> NodeColor.GRAY.name().equals(String.valueOf(v)));
    }

    @Override
    public void enqueueNode(String targetId, String runId, String nodeId, double priority, Duration ttl) {
        long ttlSeconds = requirePositiveTtlSeconds(ttl);
        String key = ValkeyKeys.fsmQueueKey(targetId, runId);
        stateValkeyTemplate.execute(
                ZADD_EXPIRE_SCRIPT,
                List.of(key),
                String.valueOf(priority),
                nodeId,
                String.valueOf(ttlSeconds)
        );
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

    @Override
    public void registerTrace(String targetId, String runId, String traceId, String nodeId, Duration ttl) {
        long ttlSeconds = requirePositiveTtlSeconds(ttl);
        String key = ValkeyKeys.fsmTracesKey(targetId, runId);
        stateValkeyTemplate.execute(
                HSET_EXPIRE_SCRIPT,
                List.of(key),
                traceId,
                nodeId,
                String.valueOf(ttlSeconds)
        );
    }

    @Override
    public boolean consumeTrace(String targetId, String runId, String traceId, String nodeId) {
        if (traceId == null || traceId.isBlank()) {
            throw new IllegalArgumentException("traceId must not be null or blank");
        }
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId must not be null or blank");
        }
        String key = ValkeyKeys.fsmTracesKey(targetId, runId);
        Long result = stateValkeyTemplate.execute(CONSUME_TRACE_SCRIPT, List.of(key), traceId, nodeId);
        return Long.valueOf(1L).equals(result);
    }

    private Map<String, Object> parseContextJson(String targetId, String runId, String contextJson) {
        Map<String, Object> context;
        try {
            context = objectMapper.readValue(contextJson, MAP_TYPE);
        } catch (JacksonException ex) {
            throw new IllegalStateException(
                    "Corrupted context_json in Valkey for target '" + targetId + "' run '" + runId + "'", ex
            );
        }
        if (context == null) {
            throw new IllegalStateException(
                    "Null context_json in Valkey for target '" + targetId + "' run '" + runId + "'"
            );
        }
        return context;
    }

    private static long requirePositiveTtlSeconds(Duration ttl) {
        if (ttl == null || ttl.toSeconds() <= 0) {
            throw new IllegalArgumentException("TTL must be >= 1 second, got: " + ttl);
        }
        return ttl.toSeconds();
    }

    private static RunStatus parseStatus(String targetId, String runId, Object raw) {
        if (raw == null) {
            throw new IllegalStateException(
                    "Missing status field in Valkey FSM for target '" + targetId + "' run '" + runId + "'"
            );
        }
        try {
            return RunStatus.valueOf(String.valueOf(raw));
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "Corrupted status '" + raw + "' in Valkey FSM for target '" + targetId + "' run '" + runId + "'",
                    ex
            );
        }
    }

    private static long parseLong(String targetId, String runId, String field, Object val) {
        if (val == null) {
            throw new IllegalStateException(
                    "Missing '" + field + "' in Valkey FSM for target '" + targetId + "' run '" + runId + "'"
            );
        }
        try {
            return Long.parseLong(String.valueOf(val));
        } catch (NumberFormatException ex) {
            throw new IllegalStateException(
                    "Corrupted '" + field + "' value '" + val + "' in Valkey FSM for target '" + targetId + "' run '" + runId + "'",
                    ex
            );
        }
    }
}
