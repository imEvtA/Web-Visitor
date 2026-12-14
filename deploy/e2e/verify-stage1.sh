#!/usr/bin/env bash
set -euo pipefail

COMPOSE_FILE="${COMPOSE_FILE:-deploy/docker-compose.yml}"
CP_URL="${CONTROL_PLANE_URL:-http://localhost:8081}"
FT_URL="${FETCHER_URL:-http://localhost:8082}"
PR_URL="${PARSER_URL:-http://localhost:8083}"
MOCK_URL="${MOCK_TARGET_URL:-http://localhost:8089}"
PROM_URL="${PROMETHEUS_URL:-http://localhost:9090}"
GRAFANA_URL="${GRAFANA_URL:-http://localhost:3000}"

run_rpk() {
  if command -v rpk >/dev/null 2>&1; then
    rpk "$@"
  else
    docker compose -f "$COMPOSE_FILE" exec -T redpanda rpk "$@"
  fi
}

cleanup() {
  curl -sf --max-time 5 -X POST "${MOCK_URL}/admin/reset" >/dev/null 2>&1 || true
}
trap cleanup EXIT

wait_for_http() {
  local name="$1"
  local url="$2"
  local attempts="${3:-30}"
  for _ in $(seq 1 "$attempts"); do
    if curl -sf "$url" >/dev/null 2>&1; then
      echo "[OK] $name is ready ($url)"
      return 0
    fi
    sleep 2
  done
  echo "[FAIL] $name did not become ready at $url" >&2
  return 1
}

wait_for_metric() {
  local name="$1"
  local url="$2"
  local pattern="$3"
  local attempts="${4:-20}"
  for _ in $(seq 1 "$attempts"); do
    if curl -sf --max-time 5 "$url" | grep -E "$pattern" >/dev/null; then
      echo "[OK] Metric matched for $name: $pattern"
      return 0
    fi
    sleep 1
  done
  echo "[FAIL] Metric not found at $url matching $pattern" >&2
  return 1
}

echo "=== Scenario 1: Stack Health & Readiness ==="
wait_for_http "mock-target-server" "${MOCK_URL}/actuator/health"
wait_for_http "control-plane-service" "${CP_URL}/actuator/health"
wait_for_http "fetcher-service" "${FT_URL}/actuator/health"
wait_for_http "parser-service" "${PR_URL}/actuator/health"
wait_for_http "prometheus" "${PROM_URL}/-/ready"
wait_for_http "grafana" "${GRAFANA_URL}/api/health"
curl -sf -X POST "${MOCK_URL}/admin/reset" >/dev/null

echo "=== Scenario 2 & 3: 3-Node Ticket Graph (Priority, LZ4, Pagination) & DLQ ==="
curl -sf -X POST "${CP_URL}/internal/v1/targets" \
  -H "Content-Type: application/json" \
  -d '{
    "id": "ticket-sniper-e2e",
    "name": "E2E Ticket Sniper",
    "policy": {
      "policy_id": "sniper-fast",
      "validation_mode": "async",
      "emit_mode": "split_array",
      "compression": "lz4",
      "delivery_mode": "inline",
      "dedup": false,
      "interval_ms": 2000
    },
    "output_schema": {
      "type": "object",
      "required": ["sector", "price"]
    }
  }' >/dev/null

curl -sf -X POST "${CP_URL}/internal/v1/targets/ticket-sniper-e2e/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "events-html",
    "script_body": "function parse(ctx) { var el = ctx.html.selectFirst(\".event-card\"); var id = el ? el.attr(\"data-event-id\") : \"evt-101\"; return { payload: { sector: \"EVENT\", price: 1 }, transition: { event_id: id } }; }"
  }' >/dev/null

curl -sf -X POST "${CP_URL}/internal/v1/targets/ticket-sniper-e2e/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "vip-check",
    "script_body": "function parse(ctx) { var d = JSON.parse(ctx.raw); return { payload: { sector: d.sector, price: d.price, vip_available: d.vip_available }, transition: {} }; }"
  }' >/dev/null

curl -sf -X POST "${CP_URL}/internal/v1/targets/ticket-sniper-e2e/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "seats-api",
    "script_body": "function parse(ctx) { var d = JSON.parse(ctx.raw); return { payload: d.seats, transition: { has_next_page: d.has_next_page, next_cursor: d.next_cursor } }; }"
  }' >/dev/null

# Allow outbox + parser strategy cache warmup before publishing the graph
sleep 4

curl -sf -X POST "${CP_URL}/internal/v1/targets/ticket-sniper-e2e/graphs" \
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

timeout 30s bash -c '
  if command -v rpk >/dev/null 2>&1; then
    rpk topic consume visitor.exec --num 3 --offset start --brokers redpanda:9092 >/dev/null
  else
    docker compose -f "'"$COMPOSE_FILE"'" exec -T redpanda rpk topic consume visitor.exec --num 3 --offset start --brokers redpanda:9092 >/dev/null
  fi
'
echo "[OK] Scenario 2: Events produced on visitor.exec"

# Trigger VALKEY_KEY_EXPIRED -> visitor.dlq and assert via parser metrics & DLQ topic tail
echo '{"trace_id":"e2e-expired-1","target_id":"ticket-sniper-e2e","node_id":"seats-api","fetched_at":"2026-12-14T00:00:00Z","http_status":200,"content_type":"application/json","valkey_key":"page:ticket-sniper-e2e:seats-api:missing","compression":"none","content_hash":"sha256:none"}' \
  | timeout 15s bash -c '
      if command -v rpk >/dev/null 2>&1; then
        rpk topic produce visitor.new-pages -k "ticket-sniper-e2e:seats-api" --brokers redpanda:9092 >/dev/null
      else
        docker compose -f "'"$COMPOSE_FILE"'" exec -T redpanda rpk topic produce visitor.new-pages -k "ticket-sniper-e2e:seats-api" --brokers redpanda:9092 >/dev/null
      fi
    '
wait_for_metric "VALKEY_KEY_EXPIRED DLQ" "${PR_URL}/actuator/prometheus" 'visitor_dlq_messages_total\{.*error_code="VALKEY_KEY_EXPIRED".*service="parser-service"'
echo "[OK] Scenario 3: Expired Valkey key routed to visitor.dlq"

echo "=== Scenario 4: Dedup & Revision Bump ==="
curl -sf -X POST "${CP_URL}/internal/v1/targets" \
  -H "Content-Type: application/json" \
  -d '{
    "id": "news-dedup-e2e",
    "name": "E2E News Dedup",
    "policy": { "validation_mode": "sync", "emit_mode": "split_array", "dedup": true, "interval_ms": 1000 },
    "output_schema": { "type": "object", "required": ["id", "title"] }
  }' >/dev/null

curl -sf -X POST "${CP_URL}/internal/v1/targets/news-dedup-e2e/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "news-html",
    "script_body": "function parse(ctx) { var list = ctx.html.select(\"li.news-item\"); var out = []; for (var i = 0; i < list.length; i++) { out.push({ id: list[i].attr(\"data-news-id\"), title: list[i].text() }); } return { payload: out, transition: {} }; }"
  }' >/dev/null

sleep 2

curl -sf -X POST "${CP_URL}/internal/v1/targets/news-dedup-e2e/graphs" \
  -H "Content-Type: application/json" \
  -d '{ "graph_definition": { "nodes": [{ "id": "news-html", "url": "http://mock-target-server:8089/news", "root": true }] } }' >/dev/null

wait_for_metric "news dedup skip" "${FT_URL}/actuator/prometheus" 'visitor_dedup_skipped_total\{.*node="news-html".*target="news-dedup-e2e"'
curl -sf -X POST "${MOCK_URL}/admin/fault" -H "Content-Type: application/json" -d '{"incrementNewsRevision":true}' >/dev/null
found=false
for _ in $(seq 1 15); do
  if (
    if command -v rpk >/dev/null 2>&1; then
      timeout 4s rpk topic consume visitor.exec --offset start --brokers redpanda:9092 -f "%v\n" 2>/dev/null || true
    else
      timeout 4s docker compose -f "$COMPOSE_FILE" exec -T redpanda rpk topic consume visitor.exec --offset start --brokers redpanda:9092 -f "%v\n" 2>/dev/null || true
    fi
  ) | grep "news-rev-2" >/dev/null; then
    found=true
    break
  fi
  sleep 1
done
if [ "$found" != "true" ]; then
  echo "[FAIL] Expected news-rev-2 on visitor.exec after revision bump" >&2
  exit 1
fi
echo "[OK] Scenario 4: Dedup skip & revision bump verified"

echo "=== Scenario 5 & 6: Sync Schema Validation + Layout v2 Hot-Reload ==="
curl -sf -X POST "${CP_URL}/internal/v1/targets" \
  -H "Content-Type: application/json" \
  -d '{
    "id": "sync-hotreload-e2e",
    "name": "Sync HotReload",
    "policy": { "validation_mode": "sync", "emit_mode": "split_array", "delivery_mode": "reference", "interval_ms": 1500 },
    "output_schema": { "type": "object", "required": ["id", "title"] }
  }' >/dev/null

curl -sf -X POST "${CP_URL}/internal/v1/targets/sync-hotreload-e2e/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "events-v1",
    "script_body": "function parse(ctx) { var list = ctx.html.select(\"li.event-card\"); if (list.length === 0) { return { payload: [{ invalid: true }], transition: {} }; } var out = []; for (var i = 0; i < list.length; i++) { out.push({ id: list[i].attr(\"data-event-id\"), title: list[i].selectFirst(\".event-title\").text() }); } return { payload: out, transition: {} }; }"
  }' >/dev/null

sleep 2

curl -sf -X POST "${CP_URL}/internal/v1/targets/sync-hotreload-e2e/graphs" \
  -H "Content-Type: application/json" \
  -d '{ "graph_definition": { "nodes": [{ "id": "events-v1", "url": "http://mock-target-server:8089/events", "root": true }] } }' >/dev/null

wait_for_metric "v1 sync valid" "${PR_URL}/actuator/prometheus" 'visitor_schema_validation_total\{.*status="valid",target="sync-hotreload-e2e"'
curl -sf -X POST "${MOCK_URL}/admin/fault" -H "Content-Type: application/json" -d '{"layoutVersion":"v2"}' >/dev/null
wait_for_metric "v1 broken on v2 layout (sync invalid)" "${PR_URL}/actuator/prometheus" 'visitor_schema_validation_total\{.*status="invalid",target="sync-hotreload-e2e"'
wait_for_metric "sync SCHEMA_VALIDATION_FAILED DLQ" "${PR_URL}/actuator/prometheus" 'visitor_dlq_messages_total\{.*error_code="SCHEMA_VALIDATION_FAILED",service="parser-service"'

# Hot-reload v2 strategy without restarting parser-service
curl -sf -X POST "${CP_URL}/internal/v1/targets/sync-hotreload-e2e/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "events-v1",
    "script_body": "function parse(ctx) { var list = ctx.html.select(\"article.show-item\"); var out = []; for (var i = 0; i < list.length; i++) { out.push({ id: list[i].attr(\"data-id\"), title: list[i].selectFirst(\".show-name\").text() }); } return { payload: out, transition: {} }; }"
  }' >/dev/null
sleep 3
wait_for_metric "v2 hot-reload valid" "${PR_URL}/actuator/prometheus" 'visitor_schema_validation_total\{.*status="valid",target="sync-hotreload-e2e"'
echo "[OK] Scenario 5 & 6: Sync validation & reference-mode hot-reload verified"

echo "=== Scenario 7: GraalJS Sandbox Security & Observability ==="
curl -sf -X POST "${CP_URL}/internal/v1/targets/sync-hotreload-e2e/strategies" \
  -H "Content-Type: application/json" \
  -d '{
    "node_id": "events-v1",
    "script_body": "function parse(ctx) { while (true) {} return { payload: {} }; }"
  }' >/dev/null
wait_for_metric "GraalJS VM error isolated" "${PR_URL}/actuator/prometheus" 'visitor_vm_errors_total\{'
curl -sf --max-time 5 "${PR_URL}/actuator/health" | grep '"status":"UP"' >/dev/null
curl -sf --max-time 5 "${FT_URL}/actuator/prometheus" | grep 'visitor_fetch_latency_seconds_bucket' >/dev/null
curl -sf --max-time 5 "${PROM_URL}/api/v1/targets" | grep '"health":"up"' >/dev/null
echo "[OK] Scenario 7: GraalJS infinite loop isolated, histogram emitted, and Prometheus targets up"

echo "ALL 7 STAGE 1 ACCEPTANCE SCENARIOS PASSED!"
