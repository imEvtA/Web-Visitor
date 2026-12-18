#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
COMPOSE_FILE="${COMPOSE_FILE:-${SCRIPT_DIR}/../docker-compose.yml}"
CP_URL="${CONTROL_PLANE_URL:-http://localhost:8081}"
FT_URL="${FETCHER_URL:-http://localhost:8082}"
PR_URL="${PARSER_URL:-http://localhost:8083}"
MOCK_URL="${MOCK_TARGET_URL:-http://localhost:8089}"
PROM_URL="${PROMETHEUS_URL:-http://localhost:9090}"
GRAFANA_URL="${GRAFANA_URL:-http://localhost:3000}"
GRAFANA_ADMIN_USER="${GRAFANA_ADMIN_USER:-admin}"
GRAFANA_ADMIN_PASSWORD="${GRAFANA_ADMIN_PASSWORD:-admin}"
REDPANDA_EXTERNAL_PORT="${REDPANDA_EXTERNAL_PORT:-19092}"

RUN_SUFFIX="${RUN_SUFFIX:-$(date +%s)}"
TICKET_TARGET="ticket-sniper-${RUN_SUFFIX}"
NEWS_TARGET="news-dedup-${RUN_SUFFIX}"
ASYNC_SINGLE_TARGET="async-single-${RUN_SUFFIX}"
SYNC_TARGET="sync-hotreload-${RUN_SUFFIX}"

CREATED_TARGETS=()

run_rpk() {
  if command -v rpk >/dev/null 2>&1; then
    rpk "$@" -X "brokers=localhost:${REDPANDA_EXTERNAL_PORT}"
  else
    docker compose -f "$COMPOSE_FILE" exec -T redpanda rpk "$@" -X "brokers=redpanda:9092"
  fi
}

run_rpk_timeout() {
  local duration="$1"
  shift
  if command -v rpk >/dev/null 2>&1; then
    timeout "$duration" rpk "$@" -X "brokers=localhost:${REDPANDA_EXTERNAL_PORT}"
  else
    docker compose -f "$COMPOSE_FILE" exec -T redpanda timeout "$duration" rpk "$@" -X "brokers=redpanda:9092"
  fi
}

pause_target() {
  local tid="$1"
  curl -sf --max-time 5 -X PATCH "${CP_URL}/internal/v1/targets/${tid}/status" \
    -H "Content-Type: application/json" \
    -d '{"status":"PAUSED"}' >/dev/null
}

cleanup() {
  for tid in "${CREATED_TARGETS[@]:-}"; do
    if [ -n "$tid" ]; then
      pause_target "$tid" >/dev/null 2>&1 || true
    fi
  done
  curl -sf --max-time 5 -X POST "${MOCK_URL}/admin/reset" >/dev/null 2>&1 || true
}
trap cleanup EXIT

wait_for_http() {
  local name="$1"
  local url="$2"
  local attempts="${3:-30}"
  for _ in $(seq 1 "$attempts"); do
    if curl -sf --max-time 5 "$url" >/dev/null 2>&1; then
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
  body="$(curl -sf --max-time 5 "$url")" || return 1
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
  for _ in $(seq 1 "$attempts"); do
    local current
    if current="$(get_metric_sum "$url" "$metric" "$@")"; then
      if awk -v cur="$current" -v thr="$threshold" 'BEGIN { exit !(cur > thr) }'; then
        echo "[OK] Metric matched for $name ($current > $threshold): $metric $*"
        return 0
      fi
    fi
    sleep 1
  done
  echo "[FAIL] Metric at $url matching $metric ($*) did not exceed $threshold" >&2
  return 1
}

wait_for_topic_pattern() {
  local name="$1"
  local topic="$2"
  local pattern="$3"
  local attempts="${4:-20}"
  for _ in $(seq 1 "$attempts"); do
    if (run_rpk_timeout 4s topic consume "$topic" --offset start:end -f "%v\n" 2>/dev/null || true) \
      | grep -E "$pattern" >/dev/null; then
      echo "[OK] Found expected payload on $topic ($name)"
      return 0
    fi
    sleep 1
  done
  echo "[FAIL] Pattern not found on topic $topic ($name): $pattern" >&2
  return 1
}

echo "=== Scenario 1: Stack Health, Readiness & Redpanda Topics ==="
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
curl -sf -X POST "${MOCK_URL}/admin/reset" >/dev/null

echo "=== Scenario 2 & 3: 3-Node Ticket Graph (Priority, LZ4, Pagination) & DLQ ==="
curl -sf -X POST "${CP_URL}/internal/v1/targets" \
  -H "Content-Type: application/json" \
  -d "{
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
    \"output_schema\": {
      \"type\": \"object\",
      \"required\": [\"sector\", \"price\"]
    }
  }" >/dev/null
CREATED_TARGETS+=("${TICKET_TARGET}")

curl -sf -X POST "${CP_URL}/internal/v1/targets/${TICKET_TARGET}/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "events-html",
    "script_body": "function parse(ctx) { var el = ctx.html.selectFirst(\".event-card\"); var id = el ? el.attr(\"data-event-id\") : \"evt-101\"; return { payload: { sector: \"EVENT\", price: 1 }, transition: { event_id: id } }; }"
  }' >/dev/null

curl -sf -X POST "${CP_URL}/internal/v1/targets/${TICKET_TARGET}/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "vip-check",
    "script_body": "function parse(ctx) { var d = JSON.parse(ctx.raw); return { payload: { sector: d.sector, price: d.price, vip_available: d.vip_available }, transition: {} }; }"
  }' >/dev/null

curl -sf -X POST "${CP_URL}/internal/v1/targets/${TICKET_TARGET}/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "seats-api",
    "script_body": "function parse(ctx) { var d = JSON.parse(ctx.raw); return { payload: d.seats, transition: { has_next_page: d.has_next_page, next_cursor: d.next_cursor } }; }"
  }' >/dev/null

# Allow outbox + parser strategy cache warmup before publishing the graph
sleep 4

curl -sf -X POST "${CP_URL}/internal/v1/targets/${TICKET_TARGET}/graphs" \
  -H "Content-Type: application/json" \
  -d '{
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
  }' >/dev/null

wait_for_topic_pattern "VIP branch output" "visitor.exec" "\"target_id\":\"${TICKET_TARGET}\".*\"sector\":\"VIP\"" 25
wait_for_topic_pattern "Paginated page-2 output (B1)" "visitor.exec" "\"target_id\":\"${TICKET_TARGET}\".*\"sector\":\"B1\"" 25
echo "[OK] Scenario 2: 3-node graph priority & pagination verified on visitor.exec"

# Trigger VALKEY_KEY_EXPIRED -> visitor.dlq and assert via parser metrics & DLQ topic content
EXPIRED_TRACE="e2e-expired-${RUN_SUFFIX}"
expired_dlq_before="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_dlq_messages_total' 'error_code="VALKEY_KEY_EXPIRED"' 'service="parser-service"')"
printf '%s\n' "{\"trace_id\":\"${EXPIRED_TRACE}\",\"target_id\":\"${TICKET_TARGET}\",\"node_id\":\"seats-api\",\"url\":\"http://mock-target-server:8089/api/events/evt-101/seats\",\"fetched_at\":\"2026-12-14T00:00:00Z\",\"http_status\":200,\"content_type\":\"application/json\",\"valkey_key\":\"page:${TICKET_TARGET}:seats-api:missing\",\"compression\":\"none\",\"content_hash\":\"sha256:none\"}" \
  | run_rpk_timeout 15s topic produce visitor.new-pages -k "${TICKET_TARGET}:seats-api" >/dev/null
wait_for_metric_gt "VALKEY_KEY_EXPIRED DLQ" "${PR_URL}/actuator/prometheus" "$expired_dlq_before" 25 'visitor_dlq_messages_total' 'error_code="VALKEY_KEY_EXPIRED"' 'service="parser-service"'
wait_for_topic_pattern "VALKEY_KEY_EXPIRED DLQ record" "visitor.dlq" "${EXPIRED_TRACE}.*VALKEY_KEY_EXPIRED" 15
pause_target "${TICKET_TARGET}"
echo "[OK] Scenario 3: Expired Valkey key routed to visitor.dlq"

echo "=== Scenario 4: Dedup & Revision Bump ==="
curl -sf -X POST "${CP_URL}/internal/v1/targets" \
  -H "Content-Type: application/json" \
  -d "{
    \"id\": \"${NEWS_TARGET}\",
    \"name\": \"E2E News Dedup\",
    \"policy\": { \"validation_mode\": \"sync\", \"emit_mode\": \"split_array\", \"dedup\": true, \"interval_ms\": 1000 },
    \"output_schema\": { \"type\": \"object\", \"required\": [\"id\", \"title\"] }
  }" >/dev/null
CREATED_TARGETS+=("${NEWS_TARGET}")

curl -sf -X POST "${CP_URL}/internal/v1/targets/${NEWS_TARGET}/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "news-html",
    "script_body": "function parse(ctx) { var list = ctx.html.select(\"li.news-item\"); var out = []; for (var i = 0; i < list.length; i++) { out.push({ id: list[i].attr(\"data-news-id\"), title: list[i].text() }); } return { payload: out, transition: {} }; }"
  }' >/dev/null

sleep 2

curl -sf -X POST "${CP_URL}/internal/v1/targets/${NEWS_TARGET}/graphs" \
  -H "Content-Type: application/json" \
  -d '{ "graph_definition": { "nodes": [{ "id": "news-html", "url": "http://mock-target-server:8089/news", "root": true }] } }' >/dev/null

wait_for_metric_gt "news dedup skip" "${FT_URL}/actuator/prometheus" 0 25 'visitor_dedup_skipped_total' 'node="news-html"' "target=\"${NEWS_TARGET}\""
curl -sf -X POST "${MOCK_URL}/admin/fault" -H "Content-Type: application/json" -d '{"incrementNewsRevision":true}' >/dev/null
wait_for_topic_pattern "news revision 2 after bump" "visitor.exec" "\"target_id\":\"${NEWS_TARGET}\".*news-rev-2" 20
pause_target "${NEWS_TARGET}"
echo "[OK] Scenario 4: Dedup skip & revision bump verified"

echo "=== Scenario 5 & 6: Async Single + Sync Schema Validation + Layout v2 Hot-Reload ==="
curl -sf -X POST "${CP_URL}/internal/v1/targets" \
  -H "Content-Type: application/json" \
  -d "{
    \"id\": \"${ASYNC_SINGLE_TARGET}\",
    \"name\": \"Async Single Emit\",
    \"policy\": { \"validation_mode\": \"async\", \"emit_mode\": \"single\", \"interval_ms\": 2000 },
    \"output_schema\": { \"type\": \"object\", \"required\": [\"count\"], \"properties\": { \"count\": { \"type\": \"integer\", \"minimum\": 1 } } }
  }" >/dev/null
CREATED_TARGETS+=("${ASYNC_SINGLE_TARGET}")

curl -sf -X POST "${CP_URL}/internal/v1/targets/${ASYNC_SINGLE_TARGET}/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "events-single",
    "script_body": "function parse(ctx) { var list = ctx.html.select(\"li.event-card\"); return { payload: { count: list.length }, transition: {} }; }"
  }' >/dev/null

sleep 2

curl -sf -X POST "${CP_URL}/internal/v1/targets/${ASYNC_SINGLE_TARGET}/graphs" \
  -H "Content-Type: application/json" \
  -d '{ "graph_definition": { "nodes": [{ "id": "events-single", "url": "http://mock-target-server:8089/events", "root": true }] } }' >/dev/null

wait_for_topic_pattern "async single PENDING_ASYNC" "visitor.exec" "\"target_id\":\"${ASYNC_SINGLE_TARGET}\".*\"validation_status\":\"PENDING_ASYNC\"" 20
wait_for_metric_gt "async single schema valid" "${PR_URL}/actuator/prometheus" 0 20 'visitor_schema_validation_total' 'status="valid"' "target=\"${ASYNC_SINGLE_TARGET}\""

curl -sf -X POST "${CP_URL}/internal/v1/targets" \
  -H "Content-Type: application/json" \
  -d "{
    \"id\": \"${SYNC_TARGET}\",
    \"name\": \"Sync HotReload\",
    \"policy\": { \"validation_mode\": \"sync\", \"emit_mode\": \"split_array\", \"delivery_mode\": \"reference\", \"interval_ms\": 1500 },
    \"output_schema\": { \"type\": \"object\", \"required\": [\"id\", \"title\"] }
  }" >/dev/null
CREATED_TARGETS+=("${SYNC_TARGET}")

curl -sf -X POST "${CP_URL}/internal/v1/targets/${SYNC_TARGET}/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "events-v1",
    "script_body": "function parse(ctx) { var list = ctx.html.select(\"li.event-card\"); if (list.length === 0) { return { payload: [{ invalid: true }], transition: {} }; } var out = []; for (var i = 0; i < list.length; i++) { out.push({ id: list[i].attr(\"data-event-id\"), title: list[i].selectFirst(\".event-title\").text() }); } return { payload: out, transition: {} }; }"
  }' >/dev/null

sleep 2

curl -sf -X POST "${CP_URL}/internal/v1/targets/${SYNC_TARGET}/graphs" \
  -H "Content-Type: application/json" \
  -d '{ "graph_definition": { "nodes": [{ "id": "events-v1", "url": "http://mock-target-server:8089/events", "root": true }] } }' >/dev/null

wait_for_metric_gt "v1 sync valid" "${PR_URL}/actuator/prometheus" 0 20 'visitor_schema_validation_total' 'status="valid"' "target=\"${SYNC_TARGET}\""
wait_for_topic_pattern "v1 sync VALID on visitor.exec" "visitor.exec" "\"target_id\":\"${SYNC_TARGET}\".*\"validation_status\":\"VALID\"" 20

schema_dlq_before="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_dlq_messages_total' 'error_code="SCHEMA_VALIDATION_FAILED"' 'service="parser-service"')"
async_invalid_before="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_schema_validation_total' 'status="invalid"' "target=\"${ASYNC_SINGLE_TARGET}\"")"
async_degraded_before="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_strategy_degraded_total' 'node="events-single"' "target=\"${ASYNC_SINGLE_TARGET}\"")"

curl -sf -X POST "${MOCK_URL}/admin/fault" -H "Content-Type: application/json" -d '{"layoutVersion":"v2"}' >/dev/null

wait_for_metric_gt "async single schema invalid on v2" "${PR_URL}/actuator/prometheus" "$async_invalid_before" 20 'visitor_schema_validation_total' 'status="invalid"' "target=\"${ASYNC_SINGLE_TARGET}\""
wait_for_metric_gt "async single strategy degraded on v2" "${PR_URL}/actuator/prometheus" "$async_degraded_before" 20 'visitor_strategy_degraded_total' 'node="events-single"' "target=\"${ASYNC_SINGLE_TARGET}\""
pause_target "${ASYNC_SINGLE_TARGET}"

wait_for_metric_gt "v1 broken on v2 layout (sync invalid)" "${PR_URL}/actuator/prometheus" 0 20 'visitor_schema_validation_total' 'status="invalid"' "target=\"${SYNC_TARGET}\""
wait_for_metric_gt "sync SCHEMA_VALIDATION_FAILED DLQ" "${PR_URL}/actuator/prometheus" "$schema_dlq_before" 20 'visitor_dlq_messages_total' 'error_code="SCHEMA_VALIDATION_FAILED"' 'service="parser-service"'

exec_snapshot="$(run_rpk_timeout 10s topic consume visitor.exec --offset start:end -f "%v\n")"
if printf '%s\n' "$exec_snapshot" | grep -E "\"target_id\":\"${SYNC_TARGET}\".*\"invalid\":true" >/dev/null; then
  echo "[FAIL] Invalid sync payload leaked to visitor.exec for ${SYNC_TARGET}" >&2
  exit 1
fi
v1_exec_valid_count="$(printf '%s\n' "$exec_snapshot" | grep -Ec "\"target_id\":\"${SYNC_TARGET}\".*\"validation_status\":\"VALID\"" || true)"
if [ "$v1_exec_valid_count" -lt 1 ]; then
  echo "[FAIL] Expected at least 1 VALID v1 record on visitor.exec for ${SYNC_TARGET}" >&2
  exit 1
fi

# Capture exact valid count BEFORE uploading v2 strategy so the check cannot false-positive on v1 counts
v1_valid_count="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_schema_validation_total' 'status="valid"' "target=\"${SYNC_TARGET}\"")"

# Hot-reload v2 strategy without restarting parser-service
curl -sf -X POST "${CP_URL}/internal/v1/targets/${SYNC_TARGET}/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "events-v1",
    "script_body": "function parse(ctx) { var list = ctx.html.select(\"article.show-item\"); var out = []; for (var i = 0; i < list.length; i++) { out.push({ id: list[i].attr(\"data-id\"), title: list[i].selectFirst(\".show-name\").text() }); } return { payload: out, transition: {} }; }"
  }' >/dev/null

wait_for_metric_gt "v2 hot-reload valid increase" "${PR_URL}/actuator/prometheus" "$v1_valid_count" 25 'visitor_schema_validation_total' 'status="valid"' "target=\"${SYNC_TARGET}\""
v2_exec_verified=false
for _ in $(seq 1 20); do
  current_exec_valid_count="$( (run_rpk_timeout 4s topic consume visitor.exec --offset start:end -f "%v\n" 2>/dev/null || true) | grep -Ec "\"target_id\":\"${SYNC_TARGET}\".*\"validation_status\":\"VALID\"" || true )"
  if [ "$current_exec_valid_count" -gt "$v1_exec_valid_count" ]; then
    v2_exec_verified=true
    break
  fi
  sleep 1
done
if [ "$v2_exec_verified" != "true" ]; then
  echo "[FAIL] Expected new VALID record on visitor.exec after v2 hot-reload for ${SYNC_TARGET}" >&2
  exit 1
fi
echo "[OK] Scenario 5 & 6: Async single, sync validation & reference-mode hot-reload verified"

echo "=== Scenario 7: GraalJS Sandbox Security & Observability ==="
vm_timeout_before="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_vm_errors_total' 'reason="(timeout|statement_limit)"')"
curl -sf -X POST "${CP_URL}/internal/v1/targets/${SYNC_TARGET}/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "events-v1",
    "script_body": "function parse(ctx) { while (true) {} return { payload: {} }; }"
  }' >/dev/null
wait_for_metric_gt "GraalJS infinite loop isolated" "${PR_URL}/actuator/prometheus" "$vm_timeout_before" 25 'visitor_vm_errors_total' 'reason="(timeout|statement_limit)"'

vm_escape_before="$(get_metric_sum "${PR_URL}/actuator/prometheus" 'visitor_vm_errors_total' 'reason="js_exception"')"
curl -sf -X POST "${CP_URL}/internal/v1/targets/${SYNC_TARGET}/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "events-v1",
    "script_body": "function parse(ctx) { Java.type(\"java.lang.System\").exit(1); return { payload: {} }; }"
  }' >/dev/null
wait_for_metric_gt "GraalJS host escape blocked" "${PR_URL}/actuator/prometheus" "$vm_escape_before" 25 'visitor_vm_errors_total' 'reason="js_exception"'

curl -sf --max-time 5 "${PR_URL}/actuator/health" | grep '"status":"UP"' >/dev/null
curl -sf --max-time 5 "${FT_URL}/actuator/prometheus" | grep 'visitor_fetch_latency_seconds_bucket' >/dev/null
curl -sf --max-time 5 "${PR_URL}/actuator/prometheus" | grep 'visitor_parse_duration_seconds_bucket' >/dev/null

for job in control-plane-service fetcher-service parser-service valkey-exporter; do
  up_found=false
  for _ in $(seq 1 20); do
    if curl -sf --max-time 5 --get --data-urlencode "query=up{job=\"${job}\"}" "${PROM_URL}/api/v1/query" \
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

curl -sf --max-time 5 -u "${GRAFANA_ADMIN_USER}:${GRAFANA_ADMIN_PASSWORD}" \
  "${GRAFANA_URL}/api/dashboards/uid/web-visitor-stage1" \
  | grep '"uid":"web-visitor-stage1"' >/dev/null
echo "[OK] Scenario 7: GraalJS sandbox, latency histograms, Prometheus targets & Grafana dashboard verified"

echo "ALL 7 STAGE 1 ACCEPTANCE SCENARIOS PASSED!"
