#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
COMPOSE_FILE="${COMPOSE_FILE:-${SCRIPT_DIR}/../docker-compose.yml}"
ENV_FILE="${ENV_FILE:-}"

DC_ARGS=(-f "$COMPOSE_FILE")
if [ -n "$ENV_FILE" ]; then
  DC_ARGS=(--env-file "$ENV_FILE" "${DC_ARGS[@]}")
fi

dc() {
  docker compose "${DC_ARGS[@]}" "$@"
}

# Auto-detect whether host localhost ports are reachable (e.g. not intercepted by VPN)
if curl -sf --max-time 3 "http://127.0.0.1:${CONTROL_PLANE_PORT:-8081}/actuator/health" >/dev/null 2>&1; then
  MODE="host"
  CP_URL="${CONTROL_PLANE_URL:-http://127.0.0.1:8081}"
  FT_URL="${FETCHER_URL:-http://127.0.0.1:8082}"
  PR_URL="${PARSER_URL:-http://127.0.0.1:8083}"
  MOCK_URL="${MOCK_TARGET_URL:-http://127.0.0.1:8089}"
  PROM_URL="${PROMETHEUS_URL:-http://127.0.0.1:9090}"
  GRAFANA_URL="${GRAFANA_URL:-http://127.0.0.1:3000}"
  echo "[INFO] E2E mode: host localhost ports"
else
  MODE="internal"
  CP_URL="http://control-plane-service:8081"
  FT_URL="http://fetcher-service:8082"
  PR_URL="http://parser-service:8083"
  MOCK_URL="http://mock-target-server:8089"
  PROM_URL="http://prometheus:9090"
  GRAFANA_URL="http://grafana:3000"
  echo "[INFO] E2E mode: internal Docker Compose network (host localhost unreachable)"
fi

GRAFANA_ADMIN_USER="${GRAFANA_ADMIN_USER:-admin}"
GRAFANA_ADMIN_PASSWORD="${GRAFANA_ADMIN_PASSWORD:-admin}"
REDPANDA_EXTERNAL_PORT="${REDPANDA_EXTERNAL_PORT:-19092}"

RUN_SUFFIX="${RUN_SUFFIX:-$(date +%s)}"
TICKET_TARGET="ticket-sniper-${RUN_SUFFIX}"
NEWS_TARGET="news-dedup-${RUN_SUFFIX}"
ASYNC_SINGLE_TARGET="async-single-${RUN_SUFFIX}"
SYNC_TARGET="sync-hotreload-${RUN_SUFFIX}"

T_S15_NAV="s15-nav-${RUN_SUFFIX}"
T_S15_A="s15-a-${RUN_SUFFIX}"
T_S15_BFS="s15-bfs-${RUN_SUFFIX}"
T_S15_REXT="s15-rext-${RUN_SUFFIX}"
T_S15_RINT="s15-rint-${RUN_SUFFIX}"
T_S15_BLOB="s15-blob-${RUN_SUFFIX}"
T_S15_SSRF="s15-ssrf-${RUN_SUFFIX}"
CREATED_TARGETS=()

icurl() {
  if [ "$MODE" = "host" ]; then
    curl "$@"
  else
    dc exec -T control-plane-service curl "$@"
  fi
}

post_json() {
  local url="$1"
  local body="$2"
  local out
  out="$(icurl -sS -w $'\n%{http_code}' -X POST "$url" -H "Content-Type: application/json" -d "$body")"
  local code
  code="$(printf '%s\n' "$out" | tail -n1)"
  if [ "$code" -lt 200 ] || [ "$code" -ge 300 ]; then
    echo "[HTTP $code] POST $url -> $(printf '%s\n' "$out" | sed '$d')" >&2
    return 1
  fi
}

run_rpk() {
  if [ "$MODE" = "host" ] && command -v rpk >/dev/null 2>&1; then
    rpk "$@" -X "brokers=localhost:${REDPANDA_EXTERNAL_PORT}"
  else
    dc exec -T redpanda rpk "$@" -X "brokers=redpanda:9092"
  fi
}

run_rpk_timeout() {
  local duration="$1"
  shift
  if [ "$MODE" = "host" ] && command -v rpk >/dev/null 2>&1; then
    timeout "$duration" rpk "$@" -X "brokers=localhost:${REDPANDA_EXTERNAL_PORT}"
  else
    dc exec -T redpanda timeout "$duration" rpk "$@" -X "brokers=redpanda:9092"
  fi
}

valkey_cmd() {
  dc exec -T valkey valkey-cli "$@"
}

pause_target() {
  local tid="$1"
  icurl -sf --max-time 5 -X PATCH "${CP_URL}/internal/v1/targets/${tid}/status" \
    -H "Content-Type: application/json" \
    -d '{"status":"PAUSED"}' >/dev/null
}

cleanup() {
  for tid in "${CREATED_TARGETS[@]:-}"; do
    if [ -n "$tid" ]; then
      pause_target "$tid" >/dev/null 2>&1 || true
    fi
  done
  icurl -sf --max-time 5 -X POST "${MOCK_URL}/admin/reset" >/dev/null 2>&1 || true
}
trap cleanup EXIT

wait_for_http() {
  local name="$1"
  local url="$2"
  local attempts="${3:-30}"
  for _ in $(seq 1 "$attempts"); do
    if icurl -sf --max-time 5 "$url" >/dev/null 2>&1; then
      echo "[OK] $name is ready ($url)"
      return 0
    fi
    sleep 2
  done
  echo "[FAIL] $name did not become ready at $url" >&2
  return 1
}

get_metric_sum() {
  local url="$1"
  local metric="$2"
  shift 2
  local body
  body="$(icurl -sf --max-time 5 "$url")" || return 1
  local joined_matchers
  joined_matchers="$(IFS=$'\x1f'; printf '%s' "$*")"
  printf '%s\n' "$body" | MATCHERS="$joined_matchers" awk -v metric="$metric" '
    BEGIN {
      raw = ENVIRON["MATCHERS"]
      n = (raw == "" ? 0 : split(raw, req, "\x1f"))
    }
    !/^#/ && $0 ~ ("^" metric "([{]|[[:space:]])") {
      ok = 1
      for (i = 1; i <= n; i++) {
        if ($0 !~ ("([{,][[:space:]]*)" req[i] "([,}])")) {
          ok = 0
          break
        }
      }
      if (ok) {
        sum += $NF
      }
    }
    END { printf "%.6f\n", sum + 0 }
  '
}

wait_for_metric_gt() {
  local name="$1"
  local url="$2"
  local threshold="$3"
  local attempts="$4"
  local metric="$5"
  shift 5
  local current=""
  for _ in $(seq 1 "$attempts"); do
    if current="$(get_metric_sum "$url" "$metric" "$@")"; then
      if awk -v cur="$current" -v thr="$threshold" 'BEGIN { exit !(cur > thr) }'; then
        echo "[OK] Metric matched for $name ($current > $threshold): $metric $*"
        return 0
      fi
    fi
    sleep 1
  done
  echo "[FAIL] Metric at $url matching $metric ($*) did not exceed $threshold (last=${current:-err})" >&2
  return 1
}

wait_for_metric_ge() {
  local name="$1"
  local url="$2"
  local threshold="$3"
  local attempts="$4"
  local metric="$5"
  shift 5
  local current=""
  for _ in $(seq 1 "$attempts"); do
    if current="$(get_metric_sum "$url" "$metric" "$@")"; then
      if awk -v cur="$current" -v thr="$threshold" 'BEGIN { exit !(cur >= thr) }'; then
        echo "[OK] Metric matched for $name ($current >= $threshold): $metric $*"
        return 0
      fi
    fi
    sleep 1
  done
  echo "[FAIL] Metric at $url matching $metric ($*) did not reach $threshold (last=${current:-err})" >&2
  return 1
}

wait_for_fsm_status() {
  local tid="$1"
  local expected="$2"
  local attempts="${3:-25}"
  local val=""
  for _ in $(seq 1 "$attempts"); do
    val="$(valkey_cmd HGET "fsm:${tid}" status | tr -d '\r\n')"
    if [ "$val" = "$expected" ]; then
      echo "[OK] FSM status for ${tid} == ${expected}"
      return 0
    fi
    sleep 1
  done
  echo "[FAIL] FSM status for ${tid} expected ${expected}, got '${val}'" >&2
  return 1
}

wait_for_topic_pattern() {
  local name="$1"
  local topic="$2"
  local pattern="$3"
  local attempts="${4:-20}"
  for _ in $(seq 1 "$attempts"); do
    if (run_rpk_timeout 4s topic consume "$topic" --offset start -f "%v\n" 2>/dev/null || true) \
      | grep -E "$pattern" >/dev/null; then
      echo "[OK] Found expected payload on $topic ($name)"
      return 0
    fi
    sleep 1
  done
  echo "[FAIL] Pattern not found on topic $topic ($name): $pattern" >&2
  return 1
}

echo "=== [1/14] Stack Health, Readiness & Redpanda Topics ==="
wait_for_http "mock-target-server" "${MOCK_URL}/actuator/health"
wait_for_http "control-plane-service" "${CP_URL}/actuator/health"
wait_for_http "fetcher-service" "${FT_URL}/actuator/health"
wait_for_http "parser-service" "${PR_URL}/actuator/health"
wait_for_http "prometheus" "${PROM_URL}/-/ready"
wait_for_http "grafana" "${GRAFANA_URL}/api/health"

for topic in visitor.new-pages visitor.parsed-data visitor.exec visitor.strategy-updates visitor.graph-updates visitor.dlq; do
  run_rpk topic describe "$topic" >/dev/null
  echo "[OK] Topic exists: $topic"
done
icurl -sf -X POST "${MOCK_URL}/admin/reset" >/dev/null

# Run S1.5-C FIRST so it exercises a truly cold-start GraalJS navigator engine inside fetcher-service!
echo "=== [2/14] S1.5-C: Cold-Start GraalJS Navigator + shared_context + completeRun ==="
post_json "${CP_URL}/internal/v1/targets" "{
  \"id\": \"${T_S15_NAV}\",
  \"name\": \"S1.5-C JS Navigator\",
  \"policy\": { \"validation_mode\": \"async\", \"emit_mode\": \"single\", \"interval_ms\": 60000, \"max_concurrency\": 2 },
  \"output_schema\": { \"type\": \"object\", \"required\": [\"id\"] }
}"
CREATED_TARGETS+=("${T_S15_NAV}")
post_json "${CP_URL}/internal/v1/targets/${T_S15_NAV}/strategies" \
  '{ "node_id": "root", "script_body": "function parse(ctx) { var d = JSON.parse(ctx.raw); return { payload: { id: d.id }, transition: { children: d.children } }; }" }'
post_json "${CP_URL}/internal/v1/targets/${T_S15_NAV}/strategies" \
  '{ "node_id": "tree_node", "script_body": "function parse(ctx) { var d = JSON.parse(ctx.raw); return { payload: { id: d.id }, transition: { children: d.children } }; }" }'
sleep 3
post_json "${CP_URL}/internal/v1/targets/${T_S15_NAV}/graphs" '{
  "graph_definition": {
    "max_concurrency": 2,
    "navigator": {
      "mode": "REPLACE",
      "script_body": "function navigate(ctx, tools) { if (ctx.nodeId === \"root\") { tools.setShared(\"picked\", ctx.transitionData.children[0]); tools.enqueue(\"tree_node\", { id: ctx.transitionData.children[0] }); } else { tools.completeRun(\"FOUND_FIRST_CHILD\"); } }"
    },
    "nodes": [
      { "id": "root", "url": "http://mock-target-server:8089/tree/root", "root": true },
      { "id": "tree_node", "url": "http://mock-target-server:8089/tree/{id}" }
    ]
  }
}'
wait_for_fsm_status "${T_S15_NAV}" "COMPLETED" 25
exec_nav="$(run_rpk_timeout 6s topic consume visitor.exec --offset start -f "%v\n" 2>/dev/null || true)"
for ok_id in root a; do
  if ! printf '%s\n' "$exec_nav" | grep -E "\"target_id\":\"${T_S15_NAV}\".*\"id\":\"${ok_id}\"" >/dev/null; then
    echo "[FAIL] S1.5-C missing ${ok_id} on visitor.exec" >&2
    exit 1
  fi
done
if printf '%s\n' "$exec_nav" | grep -E "\"target_id\":\"${T_S15_NAV}\".*\"id\":\"b\"" >/dev/null; then
  echo "[FAIL] S1.5-C child 'b' should NOT have been visited" >&2
  exit 1
fi
pause_target "${T_S15_NAV}"
echo "[OK] S1.5-C PASSED (cold-start navigator): root & a emitted, b skipped, FSM COMPLETED"

echo "=== [3/14] Stage 1 Scenario 2: 3-Node Ticket Graph (Desugared Transitions, Priority, LZ4, Pagination) ==="
post_json "${CP_URL}/internal/v1/targets" "{
  \"id\": \"${TICKET_TARGET}\",
  \"name\": \"E2E Ticket Sniper\",
  \"policy\": {
    \"policy_id\": \"sniper-fast\",
    \"validation_mode\": \"async\",
    \"emit_mode\": \"split_array\",
    \"compression\": \"lz4\",
    \"delivery_mode\": \"inline\",
    \"dedup\": false,
    \"interval_ms\": 2000
  },
  \"output_schema\": { \"type\": \"object\", \"required\": [\"sector\", \"price\"] }
}"
CREATED_TARGETS+=("${TICKET_TARGET}")
post_json "${CP_URL}/internal/v1/targets/${TICKET_TARGET}/strategies" \
  '{ "node_id": "events-html", "script_body": "function parse(ctx) { var el = ctx.html.selectFirst(\".event-card\"); var id = el ? el.attr(\"data-event-id\") : \"evt-101\"; return { payload: { sector: \"EVENT\", price: 1 }, transition: { event_id: id } }; }" }'
post_json "${CP_URL}/internal/v1/targets/${TICKET_TARGET}/strategies" \
  '{ "node_id": "vip-check", "script_body": "function parse(ctx) { var d = JSON.parse(ctx.raw); return { payload: { sector: d.sector, price: d.price, vip_available: d.vip_available }, transition: {} }; }" }'
post_json "${CP_URL}/internal/v1/targets/${TICKET_TARGET}/strategies" \
  '{ "node_id": "seats-api", "script_body": "function parse(ctx) { var d = JSON.parse(ctx.raw); return { payload: d.seats, transition: { has_next_page: d.has_next_page, next_cursor: d.next_cursor } }; }" }'
sleep 3
post_json "${CP_URL}/internal/v1/targets/${TICKET_TARGET}/graphs" '{
  "graph_definition": {
    "nodes": [
      { "id": "events-html", "url": "http://mock-target-server:8089/events", "root": true, "priority": 1 },
      { "id": "vip-check", "url": "http://mock-target-server:8089/api/events/{event_id}/vip-reserve-check", "priority": 100 },
      { "id": "seats-api", "url": "http://mock-target-server:8089/api/events/{event_id}/seats?cursor={next_cursor}", "priority": 10 }
    ],
    "transitions": [
      { "from": "events-html", "to": "vip-check", "priority": 100 },
      { "from": "events-html", "to": "seats-api", "priority": 10 },
      { "from": "seats-api", "to": "seats-api", "when_key": "has_next_page", "when_equals": true, "priority": 50, "allow_revisit": true }
    ]
  }
}'
wait_for_topic_pattern "VIP branch output" "visitor.exec" "\"target_id\":\"${TICKET_TARGET}\".*\"sector\":\"VIP\"" 25
wait_for_topic_pattern "Paginated page-2 output (B1)" "visitor.exec" "\"target_id\":\"${TICKET_TARGET}\".*\"sector\":\"B1\"" 25
echo "[OK] Stage 1 Scenario 2 PASSED"

echo "=== [4/14] Stage 1 Scenario 3: Expired Valkey Key -> visitor.dlq ==="
EXPIRED_TRACE="e2e-expired-${RUN_SUFFIX}"
expired_dlq_before="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_dlq_messages_total' 'error_code="VALKEY_KEY_EXPIRED"' 'service="parser-service"')"
printf '%s\n' "{\"trace_id\":\"${EXPIRED_TRACE}\",\"target_id\":\"${TICKET_TARGET}\",\"node_id\":\"seats-api\",\"url\":\"http://mock-target-server:8089/api/events/evt-101/seats\",\"fetched_at\":\"2026-12-14T00:00:00Z\",\"http_status\":200,\"content_type\":\"application/json\",\"valkey_key\":\"page:${TICKET_TARGET}:seats-api:missing\",\"compression\":\"none\",\"content_hash\":\"sha256:none\"}" \
  | run_rpk_timeout 15s topic produce visitor.new-pages -k "${TICKET_TARGET}:seats-api" >/dev/null
wait_for_metric_gt "VALKEY_KEY_EXPIRED DLQ" "${PR_URL}/actuator/prometheus" "$expired_dlq_before" 25 'visitor_dlq_messages_total' 'error_code="VALKEY_KEY_EXPIRED"' 'service="parser-service"'
wait_for_topic_pattern "VALKEY_KEY_EXPIRED DLQ record" "visitor.dlq" "${EXPIRED_TRACE}.*VALKEY_KEY_EXPIRED" 15
pause_target "${TICKET_TARGET}"
echo "[OK] Stage 1 Scenario 3 PASSED"

echo "=== [5/14] Stage 1 Scenario 4: Dedup & Revision Bump ==="
post_json "${CP_URL}/internal/v1/targets" "{
  \"id\": \"${NEWS_TARGET}\",
  \"name\": \"E2E News Dedup\",
  \"policy\": { \"validation_mode\": \"sync\", \"emit_mode\": \"split_array\", \"dedup\": true, \"interval_ms\": 1000 },
  \"output_schema\": { \"type\": \"object\", \"required\": [\"id\", \"title\"] }
}"
CREATED_TARGETS+=("${NEWS_TARGET}")
post_json "${CP_URL}/internal/v1/targets/${NEWS_TARGET}/strategies" \
  '{ "node_id": "news-html", "script_body": "function parse(ctx) { var list = ctx.html.select(\"li.news-item\"); var out = []; for (var i = 0; i < list.length; i++) { out.push({ id: list[i].attr(\"data-news-id\"), title: list[i].text() }); } return { payload: out, transition: {} }; }" }'
sleep 2
post_json "${CP_URL}/internal/v1/targets/${NEWS_TARGET}/graphs" \
  '{ "graph_definition": { "nodes": [{ "id": "news-html", "url": "http://mock-target-server:8089/news", "root": true }] } }'
wait_for_metric_gt "news dedup skip" "${FT_URL}/actuator/prometheus" 0 25 'visitor_dedup_skipped_total' 'node="news-html"' "target=\"${NEWS_TARGET}\""
post_json "${MOCK_URL}/admin/fault" '{"incrementNewsRevision":true}'
wait_for_topic_pattern "news revision 2 after bump" "visitor.exec" "\"target_id\":\"${NEWS_TARGET}\".*news-rev-2" 20
pause_target "${NEWS_TARGET}"
echo "[OK] Stage 1 Scenario 4 PASSED"

echo "=== [6/14] Stage 1 Scenario 5 & 6: Async Single + Sync Validation + Hot-Reload ==="
post_json "${CP_URL}/internal/v1/targets" "{
  \"id\": \"${ASYNC_SINGLE_TARGET}\",
  \"name\": \"Async Single Emit\",
  \"policy\": { \"validation_mode\": \"async\", \"emit_mode\": \"single\", \"interval_ms\": 2000 },
  \"output_schema\": { \"type\": \"object\", \"required\": [\"count\"], \"properties\": { \"count\": { \"type\": \"integer\", \"minimum\": 1 } } }
}"
CREATED_TARGETS+=("${ASYNC_SINGLE_TARGET}")
post_json "${CP_URL}/internal/v1/targets/${ASYNC_SINGLE_TARGET}/strategies" \
  '{ "node_id": "events-single", "script_body": "function parse(ctx) { var list = ctx.html.select(\"li.event-card\"); return { payload: { count: list.length }, transition: {} }; }" }'
sleep 2
post_json "${CP_URL}/internal/v1/targets/${ASYNC_SINGLE_TARGET}/graphs" \
  '{ "graph_definition": { "nodes": [{ "id": "events-single", "url": "http://mock-target-server:8089/events", "root": true }] } }'
wait_for_topic_pattern "async single PENDING_ASYNC" "visitor.exec" "\"target_id\":\"${ASYNC_SINGLE_TARGET}\".*\"validation_status\":\"PENDING_ASYNC\"" 20
wait_for_metric_gt "async single schema valid" "${PR_URL}/actuator/prometheus" 0 20 'visitor_schema_validation_total' 'status="valid"' "target=\"${ASYNC_SINGLE_TARGET}\""

post_json "${CP_URL}/internal/v1/targets" "{
  \"id\": \"${SYNC_TARGET}\",
  \"name\": \"Sync HotReload\",
  \"policy\": { \"validation_mode\": \"sync\", \"emit_mode\": \"split_array\", \"delivery_mode\": \"reference\", \"interval_ms\": 1500 },
  \"output_schema\": { \"type\": \"object\", \"required\": [\"id\", \"title\"] }
}"
CREATED_TARGETS+=("${SYNC_TARGET}")
post_json "${CP_URL}/internal/v1/targets/${SYNC_TARGET}/strategies" \
  '{ "node_id": "events-v1", "script_body": "function parse(ctx) { var list = ctx.html.select(\"li.event-card\"); if (list.length === 0) { return { payload: [{ invalid: true }], transition: {} }; } var out = []; for (var i = 0; i < list.length; i++) { out.push({ id: list[i].attr(\"data-event-id\"), title: list[i].selectFirst(\".event-title\").text() }); } return { payload: out, transition: {} }; }" }'
sleep 2
post_json "${CP_URL}/internal/v1/targets/${SYNC_TARGET}/graphs" \
  '{ "graph_definition": { "nodes": [{ "id": "events-v1", "url": "http://mock-target-server:8089/events", "root": true }] } }'
wait_for_metric_gt "v1 sync valid" "${PR_URL}/actuator/prometheus" 0 20 'visitor_schema_validation_total' 'status="valid"' "target=\"${SYNC_TARGET}\""
wait_for_topic_pattern "v1 sync VALID on visitor.exec" "visitor.exec" "\"target_id\":\"${SYNC_TARGET}\".*\"validation_status\":\"VALID\"" 20

schema_dlq_before="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_dlq_messages_total' 'error_code="SCHEMA_VALIDATION_FAILED"' 'service="parser-service"')"
async_invalid_before="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_schema_validation_total' 'status="invalid"' "target=\"${ASYNC_SINGLE_TARGET}\"")"
async_degraded_before="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_strategy_degraded_total' 'node="events-single"' "target=\"${ASYNC_SINGLE_TARGET}\"")"
post_json "${MOCK_URL}/admin/fault" '{"layoutVersion":"v2"}'
wait_for_metric_gt "async single schema invalid on v2" "${PR_URL}/actuator/prometheus" "$async_invalid_before" 20 'visitor_schema_validation_total' 'status="invalid"' "target=\"${ASYNC_SINGLE_TARGET}\""
wait_for_metric_gt "async single strategy degraded on v2" "${PR_URL}/actuator/prometheus" "$async_degraded_before" 20 'visitor_strategy_degraded_total' 'node="events-single"' "target=\"${ASYNC_SINGLE_TARGET}\""
pause_target "${ASYNC_SINGLE_TARGET}"

wait_for_metric_gt "v1 broken on v2 layout (sync invalid)" "${PR_URL}/actuator/prometheus" 0 20 'visitor_schema_validation_total' 'status="invalid"' "target=\"${SYNC_TARGET}\""
wait_for_metric_gt "sync SCHEMA_VALIDATION_FAILED DLQ" "${PR_URL}/actuator/prometheus" "$schema_dlq_before" 20 'visitor_dlq_messages_total' 'error_code="SCHEMA_VALIDATION_FAILED"' 'service="parser-service"'

exec_snapshot="$(run_rpk_timeout 5s topic consume visitor.exec --offset start -f "%v\n" 2>/dev/null || true)"
if printf '%s\n' "$exec_snapshot" | grep -E "\"target_id\":\"${SYNC_TARGET}\".*\"invalid\":true" >/dev/null; then
  echo "[FAIL] Invalid sync payload leaked to visitor.exec for ${SYNC_TARGET}" >&2
  exit 1
fi
v1_exec_valid_count="$(printf '%s\n' "$exec_snapshot" | grep -Ec "\"target_id\":\"${SYNC_TARGET}\".*\"validation_status\":\"VALID\"" || true)"
if [ "$v1_exec_valid_count" -lt 1 ]; then
  echo "[FAIL] Expected at least 1 VALID v1 record on visitor.exec for ${SYNC_TARGET}" >&2
  exit 1
fi
v1_valid_count="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_schema_validation_total' 'status="valid"' "target=\"${SYNC_TARGET}\"")"
post_json "${CP_URL}/internal/v1/targets/${SYNC_TARGET}/strategies" \
  '{ "node_id": "events-v1", "script_body": "function parse(ctx) { var list = ctx.html.select(\"article.show-item\"); var out = []; for (var i = 0; i < list.length; i++) { out.push({ id: list[i].attr(\"data-id\"), title: list[i].selectFirst(\".show-name\").text() }); } return { payload: out, transition: {} }; }" }'
wait_for_metric_gt "v2 hot-reload valid increase" "${PR_URL}/actuator/prometheus" "$v1_valid_count" 25 'visitor_schema_validation_total' 'status="valid"' "target=\"${SYNC_TARGET}\""
echo "[OK] Stage 1 Scenario 5 & 6 PASSED"

echo "=== [7/14] Stage 1 Scenario 7: Parser GraalJS Sandbox & Observability ==="
vm_timeout_before="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_vm_errors_total' 'reason="(timeout|statement_limit)"')"
post_json "${CP_URL}/internal/v1/targets/${SYNC_TARGET}/strategies" \
  '{ "node_id": "events-v1", "script_body": "function parse(ctx) { while (true) {} return { payload: {} }; }" }'
wait_for_metric_gt "GraalJS infinite loop isolated" "${PR_URL}/actuator/prometheus" "$vm_timeout_before" 25 'visitor_vm_errors_total' 'reason="(timeout|statement_limit)"'
vm_escape_before="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_vm_errors_total' 'reason="js_exception"')"
post_json "${CP_URL}/internal/v1/targets/${SYNC_TARGET}/strategies" \
  '{ "node_id": "events-v1", "script_body": "function parse(ctx) { Java.type(\"java.lang.System\").exit(1); return { payload: {} }; }" }'
wait_for_metric_gt "GraalJS host escape blocked" "${PR_URL}/actuator/prometheus" "$vm_escape_before" 25 'visitor_vm_errors_total' 'reason="js_exception"'
pause_target "${SYNC_TARGET}"

icurl -sf --max-time 5 "${PR_URL}/actuator/health" | grep '"status":"UP"' >/dev/null
icurl -sf --max-time 5 "${FT_URL}/actuator/prometheus" | grep 'visitor_fetch_latency_seconds_bucket' >/dev/null
icurl -sf --max-time 5 "${PR_URL}/actuator/prometheus" | grep 'visitor_parse_duration_seconds_bucket' >/dev/null
for job in control-plane-service fetcher-service parser-service valkey-exporter; do
  up_found=false
  for _ in $(seq 1 20); do
    if icurl -sf --max-time 5 --get --data-urlencode "query=up{job=\"${job}\"}" "${PROM_URL}/api/v1/query" \
      | grep -E '"value":\[[0-9.]+,"1"\]' >/dev/null; then
      up_found=true
      break
    fi
    sleep 2
  done
  if [ "$up_found" != "true" ]; then
    echo "[FAIL] Prometheus target not UP: ${job}" >&2
    exit 1
  fi
  echo "[OK] Prometheus target UP: ${job}"
done
icurl -sf --max-time 5 -u "${GRAFANA_ADMIN_USER}:${GRAFANA_ADMIN_PASSWORD}" \
  "${GRAFANA_URL}/api/dashboards/uid/web-visitor-stage1" | grep '"uid":"web-visitor-stage1"' >/dev/null
echo "[OK] Stage 1 Scenario 7 PASSED"

echo "=== [8/14] S1.5-A: PAGINATE + FAN_OUT + max_concurrency=4 + PER_REQUEST + STATIC_ASSET + TerminalRule ==="
post_json "${CP_URL}/internal/v1/targets" "{
  \"id\": \"${T_S15_A}\",
  \"name\": \"S1.5-A Catalog FanOut\",
  \"policy\": { \"validation_mode\": \"async\", \"emit_mode\": \"single\", \"interval_ms\": 60000, \"max_concurrency\": 4 },
  \"output_schema\": { \"type\": \"object\", \"required\": [\"id\"] }
}"
CREATED_TARGETS+=("${T_S15_A}")
post_json "${CP_URL}/internal/v1/targets/${T_S15_A}/strategies" \
  '{ "node_id": "catalog", "script_body": "function parse(ctx) { var d = JSON.parse(ctx.raw); return { payload: { id: \"page-\" + d.page }, transition: { has_more: d.has_more, items: d.items } }; }" }'
post_json "${CP_URL}/internal/v1/targets/${T_S15_A}/strategies" \
  '{ "node_id": "detail", "script_body": "function parse(ctx) { var d = JSON.parse(ctx.raw); return { payload: { id: d.id, title: d.title, page_type: d.page_type }, transition: { items: [{ id: \"999\", href: \"/items/999\" }] } }; }" }'
sleep 3
post_json "${CP_URL}/internal/v1/targets/${T_S15_A}/graphs" '{
  "graph_definition": {
    "frontier_mode": "BFS",
    "visited_policy": "PER_REQUEST",
    "max_concurrency": 4,
    "bounds": { "max_depth": 3, "max_tasks_per_run": 50, "max_fan_out_per_task": 10 },
    "guards": [
      { "type": "origin_scope", "same_origin_as_root": true, "block_private_networks": false },
      { "type": "endpoint_address", "denied_extensions": [".png"] }
    ],
    "terminal_rules": [ { "type": "url_path_regex", "pattern": ".*/items/\\d+$" } ],
    "nodes": [
      { "id": "catalog", "url": "http://mock-target-server:8089/catalog?page={page}", "root": true, "default_vars": { "page": 1 } },
      { "id": "detail", "url": "{href}" }
    ],
    "combinators": [
      { "type": "PAGINATE", "from": "catalog", "mode": "PAGE_NUMBER", "page_var": "page", "has_more_key": "has_more", "max_pages": 3, "allow_revisit": true },
      { "type": "FAN_OUT", "from": "catalog", "to": "detail", "items_key": "items", "item_field_map": { "href": "href", "id": "id" }, "allow_revisit": true }
    ]
  }
}'
wait_for_fsm_status "${T_S15_A}" "COMPLETED" 30
wait_for_metric_ge "S1.5-A static asset skip >= 3" "${FT_URL}/actuator/prometheus" 3 15 'visitor_traversal_guard_skipped_total' "target=\"${T_S15_A}\"" 'guard="pre_fetch"' 'reason="STATIC_ASSET"'
exec_a="$(run_rpk_timeout 6s topic consume visitor.exec --offset start -f "%v\n" 2>/dev/null || true)"
for expected_id in 1 2 4 5 7 8; do
  if ! printf '%s\n' "$exec_a" | grep -E "\"target_id\":\"${T_S15_A}\".*\"id\":\"${expected_id}\"" >/dev/null; then
    echo "[FAIL] S1.5-A missing id=${expected_id} on visitor.exec" >&2
    exit 1
  fi
done
if printf '%s\n' "$exec_a" | grep -E "\"target_id\":\"${T_S15_A}\".*\"id\":\"999\"" >/dev/null; then
  echo "[FAIL] S1.5-A TerminalRule failed: item 999 appeared on visitor.exec" >&2
  exit 1
fi
pause_target "${T_S15_A}"
echo "[OK] S1.5-A PASSED"

echo "=== [9/14] S1.5-B1: BFS Tree max_depth=1 ==="
post_json "${CP_URL}/internal/v1/targets" "{
  \"id\": \"${T_S15_BFS}\",
  \"name\": \"S1.5-B1 Tree BFS\",
  \"policy\": { \"validation_mode\": \"async\", \"emit_mode\": \"single\", \"interval_ms\": 60000, \"max_concurrency\": 2 },
  \"output_schema\": { \"type\": \"object\", \"required\": [\"id\"] }
}"
CREATED_TARGETS+=("${T_S15_BFS}")
post_json "${CP_URL}/internal/v1/targets/${T_S15_BFS}/strategies" \
  '{ "node_id": "tree", "script_body": "function parse(ctx) { var d = JSON.parse(ctx.raw); var arr = []; for (var i = 0; i < d.children.length; i++) { arr.push({ cid: d.children[i] }); } return { payload: { id: d.id }, transition: { children: arr } }; }" }'
sleep 2
post_json "${CP_URL}/internal/v1/targets/${T_S15_BFS}/graphs" '{
  "graph_definition": {
    "frontier_mode": "BFS",
    "visited_policy": "PER_REQUEST",
    "max_concurrency": 2,
    "bounds": { "max_depth": 1, "max_tasks_per_run": 20, "max_fan_out_per_task": 10 },
    "nodes": [ { "id": "tree", "url": "http://mock-target-server:8089/tree/{id}", "root": true, "default_vars": { "id": "root" } } ],
    "combinators": [ { "type": "FAN_OUT", "from": "tree", "to": "tree", "items_key": "children", "item_field_map": { "id": "cid" }, "allow_revisit": true } ]
  }
}'
wait_for_fsm_status "${T_S15_BFS}" "COMPLETED" 25
exec_bfs="$(run_rpk_timeout 6s topic consume visitor.exec --offset start -f "%v\n" 2>/dev/null || true)"
for ok_id in root a b; do
  printf '%s\n' "$exec_bfs" | grep -E "\"target_id\":\"${T_S15_BFS}\".*\"id\":\"${ok_id}\"" >/dev/null || { echo "[FAIL] S1.5-B1 missing ${ok_id}" >&2; exit 1; }
done
for bad_id in a1 a2 b1; do
  if printf '%s\n' "$exec_bfs" | grep -E "\"target_id\":\"${T_S15_BFS}\".*\"id\":\"${bad_id}\"" >/dev/null; then
    echo "[FAIL] S1.5-B1 leaked ${bad_id}" >&2; exit 1
  fi
done
pause_target "${T_S15_BFS}"
echo "[OK] S1.5-B1 PASSED"

echo "=== [10/14] S1.5-B2: External Redirect Block ==="
post_json "${CP_URL}/internal/v1/targets" "{
  \"id\": \"${T_S15_REXT}\",
  \"name\": \"S1.5-B2 Redirect External\",
  \"policy\": { \"validation_mode\": \"async\", \"emit_mode\": \"single\", \"interval_ms\": 60000 },
  \"output_schema\": { \"type\": \"object\" }
}"
CREATED_TARGETS+=("${T_S15_REXT}")
post_json "${CP_URL}/internal/v1/targets/${T_S15_REXT}/strategies" \
  '{ "node_id": "redir", "script_body": "function parse(ctx) { return { payload: { raw: ctx.raw }, transition: {} }; }" }'
sleep 2
post_json "${CP_URL}/internal/v1/targets/${T_S15_REXT}/graphs" '{
  "graph_definition": {
    "guards": [ { "type": "origin_scope", "same_origin_as_root": true, "block_private_networks": false } ],
    "nodes": [ { "id": "redir", "url": "http://mock-target-server:8089/redirect/external", "root": true } ]
  }
}'
wait_for_metric_ge "S1.5-B2 redirect denied >= 1" "${FT_URL}/actuator/prometheus" 1 20 'visitor_traversal_guard_skipped_total' "target=\"${T_S15_REXT}\"" 'reason="REDIRECT_DENIED"'
pause_target "${T_S15_REXT}"
echo "[OK] S1.5-B2 PASSED"

echo "=== [11/14] S1.5-B3: Internal Redirect Allowed (terminal + eager_slot_release) ==="
post_json "${CP_URL}/internal/v1/targets" "{
  \"id\": \"${T_S15_RINT}\",
  \"name\": \"S1.5-B3 Redirect Internal\",
  \"policy\": { \"validation_mode\": \"async\", \"emit_mode\": \"single\", \"interval_ms\": 60000 },
  \"output_schema\": { \"type\": \"object\", \"required\": [\"id\"] }
}"
CREATED_TARGETS+=("${T_S15_RINT}")
post_json "${CP_URL}/internal/v1/targets/${T_S15_RINT}/strategies" \
  '{ "node_id": "redir", "script_body": "function parse(ctx) { var d = JSON.parse(ctx.raw); return { payload: { id: d.id }, transition: {} }; }" }'
sleep 2
post_json "${CP_URL}/internal/v1/targets/${T_S15_RINT}/graphs" '{
  "graph_definition": {
    "guards": [ { "type": "origin_scope", "same_origin_as_root": true, "block_private_networks": false } ],
    "nodes": [ { "id": "redir", "url": "http://mock-target-server:8089/redirect/internal", "root": true, "terminal": true, "eager_slot_release": true } ]
  }
}'
wait_for_topic_pattern "S1.5-B3 redirected-1" "visitor.exec" "\"target_id\":\"${T_S15_RINT}\".*\"id\":\"redirected-1\"" 20
pause_target "${T_S15_RINT}"
echo "[OK] S1.5-B3 PASSED"

echo "=== [12/14] S1.5-B4: RESPONSE_HEAD Size & Content-Type Block ==="
post_json "${CP_URL}/internal/v1/targets" "{
  \"id\": \"${T_S15_BLOB}\",
  \"name\": \"S1.5-B4 Large Blob\",
  \"policy\": { \"validation_mode\": \"async\", \"emit_mode\": \"single\", \"interval_ms\": 60000 },
  \"output_schema\": { \"type\": \"object\" }
}"
CREATED_TARGETS+=("${T_S15_BLOB}")
post_json "${CP_URL}/internal/v1/targets/${T_S15_BLOB}/strategies" \
  '{ "node_id": "blob", "script_body": "function parse(ctx) { return { payload: { ok: true }, transition: {} }; }" }'
sleep 2
post_json "${CP_URL}/internal/v1/targets/${T_S15_BLOB}/graphs" '{
  "graph_definition": {
    "guards": [
      { "type": "origin_scope", "same_origin_as_root": true, "block_private_networks": false },
      { "type": "page_characteristics", "allowed_content_types": ["application/json"], "max_content_bytes": 16384 }
    ],
    "nodes": [ { "id": "blob", "url": "http://mock-target-server:8089/large-blob", "root": true } ]
  }
}'
wait_for_metric_ge "S1.5-B4 response_head skip >= 1" "${FT_URL}/actuator/prometheus" 1 20 'visitor_traversal_guard_skipped_total' "target=\"${T_S15_BLOB}\"" 'guard="response_head"'
pause_target "${T_S15_BLOB}"
echo "[OK] S1.5-B4 PASSED"

echo "=== [13/14] S1.5-B5: SSRF Private Network Abort ==="
post_json "${CP_URL}/internal/v1/targets" "{
  \"id\": \"${T_S15_SSRF}\",
  \"name\": \"S1.5-B5 SSRF Abort\",
  \"policy\": { \"validation_mode\": \"async\", \"emit_mode\": \"single\", \"interval_ms\": 60000 },
  \"output_schema\": { \"type\": \"object\" }
}"
CREATED_TARGETS+=("${T_S15_SSRF}")
post_json "${CP_URL}/internal/v1/targets/${T_S15_SSRF}/strategies" \
  '{ "node_id": "events", "script_body": "function parse(ctx) { return { payload: { ok: true }, transition: {} }; }" }'
sleep 2
post_json "${CP_URL}/internal/v1/targets/${T_S15_SSRF}/graphs" '{
  "graph_definition": {
    "guards": [ { "type": "origin_scope", "same_origin_as_root": true, "block_private_networks": true } ],
    "nodes": [ { "id": "events", "url": "http://mock-target-server:8089/events", "root": true } ]
  }
}'
wait_for_metric_ge "S1.5-B5 SSRF abort >= 1" "${FT_URL}/actuator/prometheus" 1 20 'visitor_traversal_aborted_total' "target=\"${T_S15_SSRF}\"" 'reason="PRIVATE_NETWORK"'
wait_for_fsm_status "${T_S15_SSRF}" "ABORTED" 15
pause_target "${T_S15_SSRF}"
echo "[OK] S1.5-B5 PASSED"

echo "=== [14/14] Summary ==="
echo "ALL 14 STAGE 1 + STAGE 1.5 E2E SCENARIOS PASSED!"
