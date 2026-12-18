package io.webvisitor.fetcher.traversal.adapter;

import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.fetcher.traversal.domain.FsmStatePort;
import io.webvisitor.fetcher.traversal.domain.TraversalTask;
import io.webvisitor.traversal.model.FrontierMode;
import io.webvisitor.valkey.ValkeyKeys;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Valkey-backed FSM state store supporting both Stage 1 flat-context operations and Stage 1.5
 * stackframe tasks, partitioned per-node queues, FIFO tie-breaking, atomic {@code ZREM == 1}
 * slot release, sidecar {@code fsm:task_visit_keys}, shared hash, and indexed frontier pruning.
 */
@Component
public class ValkeyFsmStateAdapter implements FsmStatePort {

    private static final int POST_COMPLETION_TTL_SECONDS = 60;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static final DefaultRedisScript<Long> TRY_START_RUN_SCRIPT = new DefaultRedisScript<>(
            "local runId = redis.call('HGET', KEYS[1], 'run_id') " +
                    "local now = tonumber(ARGV[4]) " +
                    "local interval = tonumber(ARGV[7]) " +
                    "if runId then " +
                    "  local status = redis.call('HGET', KEYS[1], 'status') " +
                    "  if status == 'COMPLETED' or status == 'ABORTED' then " +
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

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> TRY_START_RUN_V2_SCRIPT = new DefaultRedisScript<>(
            "local oldRunId = redis.call('HGET', KEYS[1], 'run_id') " +
                    "local now = tonumber(ARGV[2]) " +
                    "local interval = tonumber(ARGV[5]) " +
                    "if oldRunId then " +
                    "  local status = redis.call('HGET', KEYS[1], 'status') " +
                    "  if status == 'COMPLETED' or status == 'ABORTED' then " +
                    "    local last = tonumber(redis.call('HGET', KEYS[1], 'last_transition_at')) or 0 " +
                    "    if (now - last) < interval then return {'0', ''} end " +
                    "  else " +
                    "    local timeoutAt = tonumber(redis.call('HGET', KEYS[1], 'timeout_at')) or 0 " +
                    "    if now < timeoutAt then return {'0', ''} end " +
                    "  end " +
                    "end " +
                    "redis.call('DEL', KEYS[1]) " +
                    "redis.call('HSET', KEYS[1], 'run_id', ARGV[1], 'status', 'IN_PROGRESS', " +
                    "'context_json', '{}', 'seq_counter', '0', 'task_count', '0', 'in_flight_count', '0', " +
                    "'last_transition_at', ARGV[2], 'timeout_at', ARGV[3]) " +
                    "redis.call('EXPIRE', KEYS[1], tonumber(ARGV[4])) " +
                    "return {'1', oldRunId or ''}",
            List.class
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
                    "or redis.call('HGET', KEYS[1], 'status') ~= 'IN_PROGRESS' then return {} end " +
                    "local revisit = {} " +
                    "for i = 4, #ARGV do revisit[ARGV[i]] = true end " +
                    "local ttl = tonumber(ARGV[3]) " +
                    "while true do " +
                    "  local popped = redis.call('ZPOPMAX', KEYS[2], 1) " +
                    "  if not popped or #popped == 0 then return {} end " +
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

    // KEYS: [1]=fsm, [2]=tasks, [3]=taskVisitKeys, [4]=nodeQueue, [5]=childrenSet (optional empty key if root)
    // ARGV: [1]=runId, [2]=taskId, [3]=visitKey, [4]=taskJson, [5]=frontierMode, [6]=priority, [7]=maxTasks, [8]=ttl, [9]=hasParent
    private static final DefaultRedisScript<Long> ENQUEUE_TASK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], 'run_id') ~= ARGV[1] " +
                    "or redis.call('HGET', KEYS[1], 'status') ~= 'IN_PROGRESS' then return 0 end " +
                    "local maxTasks = tonumber(ARGV[7]) " +
                    "local curTasks = tonumber(redis.call('HGET', KEYS[1], 'task_count') or '0') " +
                    "if curTasks >= maxTasks then return 0 end " +
                    "local seq = redis.call('HINCRBY', KEYS[1], 'seq_counter', 1) - 1 " +
                    "redis.call('HINCRBY', KEYS[1], 'task_count', 1) " +
                    "local ttl = tonumber(ARGV[8]) " +
                    "local inv = string.format('%016x:%s', 281474976710655 - seq, ARGV[2]) " +
                    "local score = tonumber(ARGV[6]) " +
                    "if ARGV[5] == 'BFS' then score = -seq " +
                    "elseif ARGV[5] == 'DFS' then score = seq end " +
                    "redis.call('HSET', KEYS[2], ARGV[2], ARGV[4]) " +
                    "redis.call('EXPIRE', KEYS[2], ttl) " +
                    "redis.call('HSET', KEYS[3], ARGV[2], ARGV[3]) " +
                    "redis.call('EXPIRE', KEYS[3], ttl) " +
                    "redis.call('ZADD', KEYS[4], score, inv) " +
                    "redis.call('EXPIRE', KEYS[4], ttl) " +
                    "if ARGV[9] == '1' then " +
                    "  redis.call('SADD', KEYS[5], ARGV[2]) " +
                    "  redis.call('EXPIRE', KEYS[5], ttl) " +
                    "end " +
                    "redis.call('EXPIRE', KEYS[1], ttl) " +
                    "return 1",
            Long.class
    );

    // KEYS: [1]=fsm, [2]=tasks, [3]=taskVisitKeys, [4]=colors, [5]=visits,
    //       [6]=inflight, [7]=inflightNodes, [8]=visitInflight, [9..]=nodeQueues
    // ARGV: [1]=runId, [2]=globalMaxConc, [3]=deadlineMs, [4]=ttl, [5]=nodeCount,
    //       then triplets: nodeId, nodeMaxConc, nodeMaxVisits (-1 if unlimited)
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> CLAIM_NEXT_TASK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], 'run_id') ~= ARGV[1] " +
                    "or redis.call('HGET', KEYS[1], 'status') ~= 'IN_PROGRESS' then return {} end " +
                    "local globalMax = tonumber(ARGV[2]) " +
                    "local inFlight = tonumber(redis.call('HGET', KEYS[1], 'in_flight_count') or '0') " +
                    "if inFlight >= globalMax then return {} end " +
                    "local deadline = tonumber(ARGV[3]) " +
                    "local ttl = tonumber(ARGV[4]) " +
                    "local nodeCount = tonumber(ARGV[5]) " +
                    "local bestNodeIdx = -1 " +
                    "local bestNodeId = nil " +
                    "local bestMember = nil " +
                    "local bestScore = nil " +
                    "local bestTaskId = nil " +
                    "local bestRawVisit = nil " +
                    "for i = 1, nodeCount do " +
                    "  local base = 6 + (i - 1) * 3 " +
                    "  local nodeId = ARGV[base] " +
                    "  local nodeMaxConc = tonumber(ARGV[base + 1]) " +
                    "  local nodeMaxVisits = tonumber(ARGV[base + 2]) " +
                    "  local curNodeInflight = tonumber(redis.call('HGET', KEYS[7], nodeId) or '0') " +
                    "  local curNodeVisits = tonumber(redis.call('HGET', KEYS[5], nodeId) or '0') " +
                    "  if curNodeInflight < nodeMaxConc and (nodeMaxVisits < 0 or curNodeVisits < nodeMaxVisits) then " +
                    "    local qKey = KEYS[8 + i] " +
                    "    local top = redis.call('ZREVRANGE', qKey, 0, 0, 'WITHSCORES') " +
                    "    if top and #top >= 2 then " +
                    "      local member = top[1] " +
                    "      local score = tonumber(top[2]) " +
                    "      local colon = string.find(member, ':', 1, true) " +
                    "      local taskId = colon and string.sub(member, colon + 1) or member " +
                    "      if bestNodeIdx == -1 or score > bestScore or (score == bestScore and member > bestMember) then " +
                    "        bestNodeIdx = i " +
                    "        bestNodeId = nodeId " +
                    "        bestMember = member " +
                    "        bestScore = score " +
                    "        bestTaskId = taskId " +
                    "        bestRawVisit = redis.call('HGET', KEYS[3], taskId) or ('0|' .. nodeId) " +
                    "      end " +
                    "    end " +
                    "  end " +
                    "end " +
                    "if bestNodeIdx == -1 then return {} end " +
                    "local qKey = KEYS[8 + bestNodeIdx] " +
                    "redis.call('ZREM', qKey, bestMember) " +
                    "local taskJson = redis.call('HGET', KEYS[2], bestTaskId) " +
                    "if not taskJson then " +
                    "  redis.call('HDEL', KEYS[3], bestTaskId) " +
                    "  return {'__SKIPPED__', ''} " +
                    "end " +
                    "local sep1 = string.find(bestRawVisit, '|', 1, true) " +
                    "local allowRevisit = sep1 and string.sub(bestRawVisit, 1, sep1 - 1) or '0' " +
                    "local rest = sep1 and string.sub(bestRawVisit, sep1 + 1) or bestRawVisit " +
                    "local sep2 = string.find(rest, '|', 1, true) " +
                    "local bestVisitKey = sep2 and string.sub(rest, sep2 + 1) or rest " +
                    "local curColor = redis.call('HGET', KEYS[4], bestVisitKey) " +
                    "if allowRevisit ~= '1' and (curColor == 'GRAY' or curColor == 'GRAY_WAS_BLACK' or curColor == 'BLACK') then " +
                    "  redis.call('HDEL', KEYS[2], bestTaskId) " +
                    "  redis.call('HDEL', KEYS[3], bestTaskId) " +
                    "  return {'__SKIPPED__', ''} " +
                    "end " +
                    "local nextColor = (curColor == 'BLACK' or curColor == 'GRAY_WAS_BLACK') and 'GRAY_WAS_BLACK' or 'GRAY' " +
                    "redis.call('HSET', KEYS[4], bestVisitKey, nextColor) " +
                    "redis.call('EXPIRE', KEYS[4], ttl) " +
                    "redis.call('HINCRBY', KEYS[8], bestVisitKey, 1) " +
                    "redis.call('EXPIRE', KEYS[8], ttl) " +
                    "redis.call('HINCRBY', KEYS[7], bestNodeId, 1) " +
                    "redis.call('EXPIRE', KEYS[7], ttl) " +
                    "redis.call('HINCRBY', KEYS[5], bestNodeId, 1) " +
                    "redis.call('EXPIRE', KEYS[5], ttl) " +
                    "redis.call('HINCRBY', KEYS[1], 'in_flight_count', 1) " +
                    "redis.call('ZADD', KEYS[6], deadline, bestTaskId) " +
                    "redis.call('EXPIRE', KEYS[6], ttl) " +
                    "return {bestTaskId, taskJson}",
            List.class
    );

    // KEYS: [1]=fsm, [2]=tasks, [3]=taskVisitKeys, [4]=colors, [5]=inflight, [6]=inflightNodes, [7]=visitInflight
    // ARGV: [1]=runId, [2]=taskId, [3]=nodeId, [4]=markVisitedBlack('1'/'0'), [5]=deleteTask('1'/'0'), [6]=ttl
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> RELEASE_INFLIGHT_TASK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], 'run_id') ~= ARGV[1] then return {} end " +
                    "local removed = redis.call('ZREM', KEYS[5], ARGV[2]) " +
                    "if removed ~= 1 then return {} end " +
                    "local ttl = tonumber(ARGV[6]) " +
                    "local rawVisit = redis.call('HGET', KEYS[3], ARGV[2]) or ('0|' .. ARGV[3] .. '|' .. ARGV[3]) " +
                    "local sep1 = string.find(rawVisit, '|', 1, true) " +
                    "local rest = sep1 and string.sub(rawVisit, sep1 + 1) or rawVisit " +
                    "local sep2 = string.find(rest, '|', 1, true) " +
                    "local realNodeId = sep2 and string.sub(rest, 1, sep2 - 1) or ARGV[3] " +
                    "local visitKey = sep2 and string.sub(rest, sep2 + 1) or rest " +
                    "local inf = tonumber(redis.call('HINCRBY', KEYS[1], 'in_flight_count', -1)) " +
                    "if inf < 0 then redis.call('HSET', KEYS[1], 'in_flight_count', '0') end " +
                    "local nInf = tonumber(redis.call('HINCRBY', KEYS[6], realNodeId, -1)) " +
                    "if nInf <= 0 then redis.call('HDEL', KEYS[6], realNodeId) end " +
                    "local vInf = tonumber(redis.call('HINCRBY', KEYS[7], visitKey, -1)) " +
                    "local prevColor = redis.call('HGET', KEYS[4], visitKey) " +
                    "if vInf <= 0 then " +
                    "  redis.call('HDEL', KEYS[7], visitKey) " +
                    "  if ARGV[4] == '1' or prevColor == 'GRAY_WAS_BLACK' or prevColor == 'BLACK' then " +
                    "    redis.call('HSET', KEYS[4], visitKey, 'BLACK') " +
                    "    redis.call('EXPIRE', KEYS[4], ttl) " +
                    "  else " +
                    "    if prevColor == 'GRAY' then " +
                    "      redis.call('HDEL', KEYS[4], visitKey) " +
                    "    end " +
                    "  end " +
                    "elseif ARGV[4] == '1' then " +
                    "  redis.call('HSET', KEYS[4], visitKey, 'GRAY_WAS_BLACK') " +
                    "  redis.call('EXPIRE', KEYS[4], ttl) " +
                    "end " +
                    "local taskJson = redis.call('HGET', KEYS[2], ARGV[2]) or '' " +
                    "if ARGV[5] == '1' then " +
                    "  redis.call('HDEL', KEYS[2], ARGV[2]) " +
                    "  redis.call('HDEL', KEYS[3], ARGV[2]) " +
                    "end " +
                    "return {'1', taskJson}",
            List.class
    );

    // KEYS: [1]=fsm, [2]=shared
    // ARGV: [1]=runId, [2]=key, [3]=jsonValue, [4]=maxKeys, [5]=maxBytes, [6]=ttl
    private static final DefaultRedisScript<Long> PUT_SHARED_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], 'run_id') ~= ARGV[1] " +
                    "or redis.call('HGET', KEYS[1], 'status') ~= 'IN_PROGRESS' then return 0 end " +
                    "local exists = redis.call('HEXISTS', KEYS[2], ARGV[2]) " +
                    "local curCount = redis.call('HLEN', KEYS[2]) " +
                    "if exists == 0 and curCount >= tonumber(ARGV[4]) then return -1 end " +
                    "local prevVal = redis.call('HGET', KEYS[2], ARGV[2]) or '' " +
                    "local all = redis.call('HGETALL', KEYS[2]) " +
                    "local totalBytes = 0 " +
                    "for i = 1, #all do totalBytes = totalBytes + string.len(all[i]) end " +
                    "local newTotal = totalBytes - string.len(prevVal) + string.len(ARGV[3]) " +
                    "if exists == 0 then newTotal = newTotal + string.len(ARGV[2]) end " +
                    "if newTotal > tonumber(ARGV[5]) then return -2 end " +
                    "redis.call('HSET', KEYS[2], ARGV[2], ARGV[3]) " +
                    "redis.call('EXPIRE', KEYS[2], tonumber(ARGV[6])) " +
                    "return 1",
            Long.class
    );

    // KEYS: [1]=fsm, [2]=inflight, [3]=tasks, [4]=taskVisitKeys, [5]=childrenSet (dummy if not siblingsOnly), [6..]=targetQueues
    // ARGV: [1]=runId, [2]=siblingsOnly('1'/'0'), [3]=nowMs, [4]=statusTtl, [5]=queueCount
    private static final DefaultRedisScript<Long> PRUNE_FRONTIER_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], 'run_id') ~= ARGV[1] " +
                    "or redis.call('HGET', KEYS[1], 'status') ~= 'IN_PROGRESS' then return 0 end " +
                    "local siblingsOnly = ARGV[2] == '1' " +
                    "local sibSet = {} " +
                    "if siblingsOnly then " +
                    "  local mems = redis.call('SMEMBERS', KEYS[5]) " +
                    "  for i = 1, #mems do sibSet[mems[i]] = true end " +
                    "  if #mems == 0 then return 0 end " +
                    "end " +
                    "local qCount = tonumber(ARGV[5]) " +
                    "local pruned = 0 " +
                    "for i = 1, qCount do " +
                    "  local qKey = KEYS[5 + i] " +
                    "  local members = redis.call('ZRANGE', qKey, 0, -1) " +
                    "  for j = 1, #members do " +
                    "    local member = members[j] " +
                    "    local colon = string.find(member, ':', 1, true) " +
                    "    local taskId = colon and string.sub(member, colon + 1) or member " +
                    "    if not redis.call('ZSCORE', KEYS[2], taskId) then " +
                    "      if (not siblingsOnly) or sibSet[taskId] then " +
                    "        if redis.call('ZREM', qKey, member) == 1 then " +
                    "          redis.call('HDEL', KEYS[3], taskId) " +
                    "          redis.call('HDEL', KEYS[4], taskId) " +
                    "          if siblingsOnly then redis.call('SREM', KEYS[5], taskId) end " +
                    "          pruned = pruned + 1 " +
                    "        end " +
                    "      end " +
                    "    end " +
                    "  end " +
                    "end " +
                    "return pruned",
            Long.class
    );

    // KEYS: [1]=fsm, [2]=inflight, [3..]=nodeQueues
    // ARGV: [1]=runId, [2]=nowMs, [3]=statusTtl, [4]=nodeCount
    private static final DefaultRedisScript<Long> COMPLETE_IF_IDLE_V2_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], 'run_id') ~= ARGV[1] " +
                    "or redis.call('HGET', KEYS[1], 'status') ~= 'IN_PROGRESS' then return 0 end " +
                    "if redis.call('ZCARD', KEYS[2]) ~= 0 then return 0 end " +
                    "local nodeCount = tonumber(ARGV[4]) " +
                    "for i = 1, nodeCount do " +
                    "  if redis.call('ZCARD', KEYS[2 + i]) ~= 0 then return 0 end " +
                    "end " +
                    "redis.call('HSET', KEYS[1], 'status', 'COMPLETED', 'in_flight_count', '0', 'last_transition_at', ARGV[2]) " +
                    "redis.call('EXPIRE', KEYS[1], tonumber(ARGV[3])) " +
                    "return 1",
            Long.class
    );

    // KEYS: [1]=fsm
    // ARGV: [1]=runId, [2]=finalStatus, [3]=nowMs, [4]=statusTtl
    private static final DefaultRedisScript<Long> FINISH_RUN_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], 'run_id') ~= ARGV[1] then return 0 end " +
                    "local st = redis.call('HGET', KEYS[1], 'status') " +
                    "if st ~= 'IN_PROGRESS' then return 0 end " +
                    "redis.call('HSET', KEYS[1], 'status', ARGV[2], 'last_transition_at', ARGV[3]) " +
                    "redis.call('EXPIRE', KEYS[1], tonumber(ARGV[4])) " +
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
    public StartRunResult tryStartRunV2(
            String targetId,
            String runId,
            long nowMs,
            long intervalMs,
            long timeoutAtMs,
            Duration stateTtl
    ) {
        long ttlSeconds = requirePositiveTtlSeconds(stateTtl);
        String key = ValkeyKeys.fsmKey(targetId);
        List<?> result = stateValkeyTemplate.execute(
                TRY_START_RUN_V2_SCRIPT,
                List.of(key),
                runId,
                String.valueOf(nowMs),
                String.valueOf(timeoutAtMs),
                String.valueOf(ttlSeconds),
                String.valueOf(intervalMs)
        );
        if (result == null || result.size() < 2) {
            return new StartRunResult(false, null);
        }
        boolean started = "1".equals(String.valueOf(result.get(0)));
        String oldRun = result.get(1) != null && !String.valueOf(result.get(1)).isBlank()
                ? String.valueOf(result.get(1))
                : null;
        return new StartRunResult(started, oldRun);
    }

    @Override
    public boolean enqueueTask(
            String targetId,
            TraversalTask task,
            FrontierMode frontierMode,
            int maxTasksPerRun,
            Duration runTtl
    ) {
        long ttlSeconds = requirePositiveTtlSeconds(runTtl);
        String taskJson = objectMapper.writeValueAsString(task);
        byte[] frameBytes = objectMapper.writeValueAsBytes(task.frameContext());
        if (frameBytes.length > TraversalTask.MAX_FRAME_CONTEXT_BYTES) {
            throw new IllegalArgumentException(
                    "TraversalTask frameContext exceeds " + TraversalTask.MAX_FRAME_CONTEXT_BYTES
                            + " bytes (got " + frameBytes.length + ")"
            );
        }
        boolean hasParent = task.parentTaskId() != null && !task.parentTaskId().isBlank();
        String childrenKey = hasParent
                ? ValkeyKeys.fsmChildrenKey(targetId, task.runId(), task.parentTaskId())
                : ValkeyKeys.fsmChildrenKey(targetId, task.runId(), "root");
        List<String> keys = List.of(
                ValkeyKeys.fsmKey(targetId),
                ValkeyKeys.fsmTasksKey(targetId, task.runId()),
                ValkeyKeys.fsmTaskVisitKeysKey(targetId, task.runId()),
                ValkeyKeys.fsmNodeQueueKey(targetId, task.runId(), task.nodeId()),
                childrenKey
        );
        Long res = stateValkeyTemplate.execute(
                ENQUEUE_TASK_SCRIPT,
                keys,
                task.runId(),
                task.taskId(),
                (task.allowRevisit() ? "1|" : "0|") + task.nodeId() + "|" + (task.visitKey() != null ? task.visitKey() : task.nodeId()),
                taskJson,
                (frontierMode != null ? frontierMode : FrontierMode.PRIORITY).name(),
                String.valueOf(task.priority()),
                String.valueOf(maxTasksPerRun),
                String.valueOf(ttlSeconds),
                hasParent ? "1" : "0"
        );
        return Long.valueOf(1L).equals(res);
    }

    @Override
    public Optional<TraversalTask> claimNextTask(
            String targetId,
            String runId,
            List<String> nodeIds,
            Map<String, Integer> nodeMaxConcurrency,
            int globalMaxConcurrency,
            Map<String, Integer> nodeMaxVisits,
            long deadlineEpochMs,
            Duration runTtl
    ) {
        if (nodeIds == null || nodeIds.isEmpty()) {
            return Optional.empty();
        }
        long ttlSeconds = requirePositiveTtlSeconds(runTtl);
        List<String> keys = new ArrayList<>(8 + nodeIds.size());
        keys.add(ValkeyKeys.fsmKey(targetId));
        keys.add(ValkeyKeys.fsmTasksKey(targetId, runId));
        keys.add(ValkeyKeys.fsmTaskVisitKeysKey(targetId, runId));
        keys.add(ValkeyKeys.fsmColorsKey(targetId, runId));
        keys.add(ValkeyKeys.fsmVisitsKey(targetId, runId));
        keys.add(ValkeyKeys.fsmInflightKey(targetId, runId));
        keys.add(ValkeyKeys.fsmInflightNodesKey(targetId, runId));
        keys.add(ValkeyKeys.fsmVisitInflightKey(targetId, runId));
        for (String nodeId : nodeIds) {
            keys.add(ValkeyKeys.fsmNodeQueueKey(targetId, runId, nodeId));
        }

        List<String> args = new ArrayList<>(5 + nodeIds.size() * 3);
        args.add(runId);
        args.add(String.valueOf(globalMaxConcurrency));
        args.add(String.valueOf(deadlineEpochMs));
        args.add(String.valueOf(ttlSeconds));
        args.add(String.valueOf(nodeIds.size()));
        for (String nodeId : nodeIds) {
            args.add(nodeId);
            args.add(String.valueOf(nodeMaxConcurrency.getOrDefault(nodeId, globalMaxConcurrency)));
            Integer maxV = nodeMaxVisits.get(nodeId);
            args.add(String.valueOf(maxV != null ? maxV : -1));
        }

        for (int attempt = 0; attempt < 16; attempt++) {
            List<?> result = stateValkeyTemplate.execute(CLAIM_NEXT_TASK_SCRIPT, keys, args.toArray());
            if (result == null || result.isEmpty()) {
                return Optional.empty();
            }
            if (result.size() < 2 || result.get(0) == null) {
                throw new IllegalStateException(
                        "Unexpected claimNextTask result for target '" + targetId + "' run '" + runId + "': " + result
                );
            }
            String taskId = String.valueOf(result.get(0));
            if ("__SKIPPED__".equals(taskId)) {
                continue;
            }
            String taskJson = String.valueOf(result.get(1));
            return Optional.of(parseTaskJson(targetId, runId, taskId, taskJson));
        }
        return Optional.empty();
    }

    @Override
    public Optional<TraversalTask> releaseInflightTask(
            String targetId,
            String runId,
            String taskId,
            String nodeId,
            boolean markVisitedBlack,
            boolean deleteTask,
            Duration runTtl
    ) {
        long ttlSeconds = requirePositiveTtlSeconds(runTtl);
        List<String> keys = List.of(
                ValkeyKeys.fsmKey(targetId),
                ValkeyKeys.fsmTasksKey(targetId, runId),
                ValkeyKeys.fsmTaskVisitKeysKey(targetId, runId),
                ValkeyKeys.fsmColorsKey(targetId, runId),
                ValkeyKeys.fsmInflightKey(targetId, runId),
                ValkeyKeys.fsmInflightNodesKey(targetId, runId),
                ValkeyKeys.fsmVisitInflightKey(targetId, runId)
        );
        List<?> result = stateValkeyTemplate.execute(
                RELEASE_INFLIGHT_TASK_SCRIPT,
                keys,
                runId,
                taskId,
                nodeId,
                markVisitedBlack ? "1" : "0",
                deleteTask ? "1" : "0",
                String.valueOf(ttlSeconds)
        );
        if (result == null || result.isEmpty()) {
            return Optional.empty();
        }
        if (result.size() >= 2 && result.get(1) != null && !String.valueOf(result.get(1)).isBlank()) {
            return Optional.of(parseTaskJson(targetId, runId, taskId, String.valueOf(result.get(1))));
        }
        return Optional.empty();
    }

    @Override
    public List<String> reapTimedOutTasks(
            String targetId,
            String runId,
            long nowMs,
            int maxBatch,
            Duration runTtl
    ) {
        String inflightKey = ValkeyKeys.fsmInflightKey(targetId, runId);
        Set<String> expired = stateValkeyTemplate.opsForZSet()
                .rangeByScore(inflightKey, Double.NEGATIVE_INFINITY, nowMs, 0, Math.max(1, maxBatch));
        if (expired == null || expired.isEmpty()) {
            return List.of();
        }
        List<String> reaped = new ArrayList<>();
        for (String taskId : expired) {
            List<String> keys = List.of(
                    ValkeyKeys.fsmKey(targetId),
                    ValkeyKeys.fsmTasksKey(targetId, runId),
                    ValkeyKeys.fsmTaskVisitKeysKey(targetId, runId),
                    ValkeyKeys.fsmColorsKey(targetId, runId),
                    ValkeyKeys.fsmInflightKey(targetId, runId),
                    ValkeyKeys.fsmInflightNodesKey(targetId, runId),
                    ValkeyKeys.fsmVisitInflightKey(targetId, runId)
            );
            List<?> res = stateValkeyTemplate.execute(
                    RELEASE_INFLIGHT_TASK_SCRIPT, keys, runId, taskId, "unknown", "0", "1",
                    String.valueOf(requirePositiveTtlSeconds(runTtl))
            );
            if (res != null && !res.isEmpty() && "1".equals(String.valueOf(res.get(0)))) {
                reaped.add(taskId);
            }
        }
        return reaped;
    }

    @Override
    public boolean putShared(String targetId, String runId, String key, Object value, Duration runTtl) {
        long ttlSeconds = requirePositiveTtlSeconds(runTtl);
        String jsonVal = objectMapper.writeValueAsString(value);
        List<String> keys = List.of(
                ValkeyKeys.fsmKey(targetId),
                ValkeyKeys.fsmSharedKey(targetId, runId)
        );
        Long res = stateValkeyTemplate.execute(
                PUT_SHARED_SCRIPT,
                keys,
                runId,
                key,
                jsonVal,
                String.valueOf(TraversalTask.MAX_SHARED_CONTEXT_KEYS),
                String.valueOf(TraversalTask.MAX_SHARED_CONTEXT_BYTES),
                String.valueOf(ttlSeconds)
        );
        return Long.valueOf(1L).equals(res);
    }

    @Override
    public Map<String, Object> getSharedContext(String targetId, String runId) {
        String key = ValkeyKeys.fsmSharedKey(targetId, runId);
        Map<Object, Object> entries = stateValkeyTemplate.opsForHash().entries(key);
        if (entries == null || entries.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>(entries.size());
        for (Map.Entry<Object, Object> entry : entries.entrySet()) {
            String k = String.valueOf(entry.getKey());
            String rawJson = String.valueOf(entry.getValue());
            try {
                out.put(k, objectMapper.readValue(rawJson, Object.class));
            } catch (JacksonException ex) {
                out.put(k, rawJson);
            }
        }
        return out;
    }

    @Override
    public Optional<TraversalTask> getTask(String targetId, String runId, String taskId) {
        Object raw = stateValkeyTemplate.opsForHash().get(ValkeyKeys.fsmTasksKey(targetId, runId), taskId);
        if (raw == null) {
            return Optional.empty();
        }
        return Optional.of(parseTaskJson(targetId, runId, taskId, String.valueOf(raw)));
    }

    @Override
    public RunStats getRunStats(String targetId, String runId, String nodeId, List<String> allNodeIds) {
        String fsmKey = ValkeyKeys.fsmKey(targetId);
        Map<Object, Object> state = stateValkeyTemplate.opsForHash().entries(fsmKey);
        int taskCount = state.get("task_count") != null ? Integer.parseInt(String.valueOf(state.get("task_count"))) : 0;
        int inFlight = state.get("in_flight_count") != null ? Integer.parseInt(String.valueOf(state.get("in_flight_count"))) : 0;
        Object rawVisits = stateValkeyTemplate.opsForHash().get(ValkeyKeys.fsmVisitsKey(targetId, runId), nodeId);
        int nodeVisits = rawVisits != null ? Integer.parseInt(String.valueOf(rawVisits)) : 0;
        long queueSize = 0;
        for (String nid : allNodeIds) {
            Long card = stateValkeyTemplate.opsForZSet().zCard(ValkeyKeys.fsmNodeQueueKey(targetId, runId, nid));
            queueSize += card != null ? card : 0L;
        }
        return new RunStats(taskCount, nodeVisits, queueSize, inFlight);
    }

    @Override
    public int pruneFrontier(
            String targetId,
            String runId,
            String parentTaskId,
            boolean siblingsOnly,
            String targetNodeId,
            Integer minDepth,
            List<String> allNodeIds,
            long nowMs,
            Duration statusTtl
    ) {
        if (!siblingsOnly && targetNodeId == null && minDepth == null) {
            throw new IllegalArgumentException("pruneFrontier requires siblingsOnly, targetNodeId, or minDepth");
        }
        long pruned = 0;
        if (minDepth == null) {
            if (siblingsOnly && (parentTaskId == null || parentTaskId.isBlank())) {
                return 0;
            }
            List<String> scanNodes = targetNodeId != null ? List.of(targetNodeId) : allNodeIds;
            List<String> keys = new ArrayList<>(5 + scanNodes.size());
            keys.add(ValkeyKeys.fsmKey(targetId));
            keys.add(ValkeyKeys.fsmInflightKey(targetId, runId));
            keys.add(ValkeyKeys.fsmTasksKey(targetId, runId));
            keys.add(ValkeyKeys.fsmTaskVisitKeysKey(targetId, runId));
            keys.add(siblingsOnly && parentTaskId != null
                    ? ValkeyKeys.fsmChildrenKey(targetId, runId, parentTaskId)
                    : ValkeyKeys.fsmChildrenKey(targetId, runId, "none"));
            for (String nodeId : scanNodes) {
                keys.add(ValkeyKeys.fsmNodeQueueKey(targetId, runId, nodeId));
            }
            Long res = stateValkeyTemplate.execute(
                    PRUNE_FRONTIER_SCRIPT,
                    keys,
                    runId,
                    siblingsOnly ? "1" : "0",
                    String.valueOf(nowMs),
                    String.valueOf(Math.min(requirePositiveTtlSeconds(statusTtl), POST_COMPLETION_TTL_SECONDS)),
                    String.valueOf(scanNodes.size())
            );
            pruned = res != null ? res : 0L;
        } else {
            // minDepth requires inspecting task JSON depth (safe under run_id/IN_PROGRESS guard)
            Optional<FsmSnapshot> snap = getFsmState(targetId);
            if (snap.isEmpty() || !runId.equals(snap.get().runId()) || snap.get().status() != RunStatus.IN_PROGRESS) {
                return 0;
            }
            Set<String> siblingIds = siblingsOnly && parentTaskId != null
                    ? stateValkeyTemplate.opsForSet().members(ValkeyKeys.fsmChildrenKey(targetId, runId, parentTaskId))
                    : Set.of();
            if (siblingsOnly && (siblingIds == null || siblingIds.isEmpty())) {
                return 0;
            }
            String inflightKey = ValkeyKeys.fsmInflightKey(targetId, runId);
            String tasksKey = ValkeyKeys.fsmTasksKey(targetId, runId);
            String visitKeysKey = ValkeyKeys.fsmTaskVisitKeysKey(targetId, runId);
            List<String> scanNodes = targetNodeId != null ? List.of(targetNodeId) : allNodeIds;
            for (String nodeId : scanNodes) {
                String qKey = ValkeyKeys.fsmNodeQueueKey(targetId, runId, nodeId);
                Set<String> members = stateValkeyTemplate.opsForZSet().range(qKey, 0, -1);
                if (members == null || members.isEmpty()) continue;
                for (String member : members) {
                    String taskId = TraversalTask.extractTaskIdFromMember(member);
                    if (stateValkeyTemplate.opsForZSet().score(inflightKey, taskId) != null) continue;
                    if (siblingsOnly && !siblingIds.contains(taskId)) continue;
                    Optional<TraversalTask> taskOpt = getTask(targetId, runId, taskId);
                    if (taskOpt.isEmpty() || taskOpt.get().depth() < minDepth) continue;
                    if (Long.valueOf(1L).equals(stateValkeyTemplate.opsForZSet().remove(qKey, member))) {
                        stateValkeyTemplate.opsForHash().delete(tasksKey, taskId);
                        stateValkeyTemplate.opsForHash().delete(visitKeysKey, taskId);
                        String pId = taskOpt.get().parentTaskId();
                        if (pId != null) {
                            stateValkeyTemplate.opsForSet().remove(
                                    ValkeyKeys.fsmChildrenKey(targetId, runId, pId), taskId
                            );
                        }
                        pruned++;
                    }
                }
            }
        }
        completeIfIdleV2(targetId, runId, allNodeIds, nowMs, statusTtl);
        return (int) pruned;
    }

    @Override
    public boolean isRunQueueEmpty(String targetId, String runId, List<String> allNodeIds) {
        for (String nid : allNodeIds) {
            Long size = stateValkeyTemplate.opsForZSet().zCard(ValkeyKeys.fsmNodeQueueKey(targetId, runId, nid));
            if (size != null && size > 0L) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean completeIfIdleV2(
            String targetId,
            String runId,
            List<String> allNodeIds,
            long nowMs,
            Duration statusTtl
    ) {
        long ttlSeconds = Math.min(requirePositiveTtlSeconds(statusTtl), POST_COMPLETION_TTL_SECONDS);
        List<String> keys = new ArrayList<>(2 + allNodeIds.size());
        keys.add(ValkeyKeys.fsmKey(targetId));
        keys.add(ValkeyKeys.fsmInflightKey(targetId, runId));
        for (String nodeId : allNodeIds) {
            keys.add(ValkeyKeys.fsmNodeQueueKey(targetId, runId, nodeId));
        }
        Long res = stateValkeyTemplate.execute(
                COMPLETE_IF_IDLE_V2_SCRIPT,
                keys,
                runId,
                String.valueOf(nowMs),
                String.valueOf(ttlSeconds),
                String.valueOf(allNodeIds.size())
        );
        return Long.valueOf(1L).equals(res);
    }

    @Override
    public boolean finishRun(
            String targetId,
            String runId,
            RunStatus finalStatus,
            List<String> allNodeIds,
            long nowMs,
            Duration statusTtl
    ) {
        long ttlSeconds = Math.min(requirePositiveTtlSeconds(statusTtl), POST_COMPLETION_TTL_SECONDS);
        Long res = stateValkeyTemplate.execute(
                FINISH_RUN_SCRIPT,
                List.of(ValkeyKeys.fsmKey(targetId)),
                runId,
                finalStatus.name(),
                String.valueOf(nowMs),
                String.valueOf(ttlSeconds)
        );
        cleanupRunKeys(targetId, runId, allNodeIds);
        return Long.valueOf(1L).equals(res);
    }

    @Override
    public void cleanupRunKeys(String targetId, String runId, List<String> allNodeIds) {
        List<String> keys = new ArrayList<>();
        keys.add(ValkeyKeys.fsmSharedKey(targetId, runId));
        keys.add(ValkeyKeys.fsmTasksKey(targetId, runId));
        keys.add(ValkeyKeys.fsmTaskVisitKeysKey(targetId, runId));
        keys.add(ValkeyKeys.fsmColorsKey(targetId, runId));
        keys.add(ValkeyKeys.fsmVisitsKey(targetId, runId));
        keys.add(ValkeyKeys.fsmInflightKey(targetId, runId));
        keys.add(ValkeyKeys.fsmInflightNodesKey(targetId, runId));
        keys.add(ValkeyKeys.fsmVisitInflightKey(targetId, runId));
        keys.add(ValkeyKeys.fsmQueueKey(targetId, runId));
        keys.add(ValkeyKeys.fsmTracesKey(targetId, runId));
        if (allNodeIds != null) {
            for (String nodeId : allNodeIds) {
                keys.add(ValkeyKeys.fsmNodeQueueKey(targetId, runId, nodeId));
            }
        }
        stateValkeyTemplate.unlink(keys);
    }

    // ==================== Stage 1 Legacy Methods (100% preserved) ====================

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
        String str = String.valueOf(raw);
        if ("GRAY_WAS_BLACK".equals(str)) {
            return NodeColor.GRAY;
        }
        try {
            return NodeColor.valueOf(str);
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

    private TraversalTask parseTaskJson(String targetId, String runId, String taskId, String taskJson) {
        try {
            return objectMapper.readValue(taskJson, TraversalTask.class);
        } catch (JacksonException ex) {
            throw new IllegalStateException(
                    "Corrupted TraversalTask JSON for target '" + targetId + "' run '" + runId + "' task '" + taskId + "'",
                    ex
            );
        }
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
