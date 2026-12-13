# Roadmap — Web-Visitor

Поэтапный план реализации ядра `web-visitor` с приоритезацией микросервисов.

---

## Stage 1 — Core MVP (ручной цикл: Fetch -> Parse -> Exec)

**Цель:** рабочий zero-cost конвейер на ручных конфигах, способный выполнять базовые сценарии снайпера и трекера контента с минимальной задержкой и без участия LLM.

### Входит в скоуп:
- **Control Plane (`control-plane-service`):**
  - `Target Registry` (ручное создание/обновление конфигов) + `Policy Validator`.
  - `Strategy Manager` (хранение, версионирование и выдача JS-стратегий).
- **Fetcher (`fetcher-service`):**
  - `Graph Traversal Service` (базовый FSM/DAG + таймер-триггеры и таймаут-переходы).
  - `HTTP / Network Engine` (`java.net.http.HttpClient` + Virtual Threads).
  - Базовый `Response Classifier` + опциональная дедупликация по хэшу.
  - Write-Once Claim-Check кэш сырых ответов в `Valkey`.
- **Parser (`parser-service`):**
  - `Parser Orchestrator` + локальный кэш стратегий.
  - `Isolated Script VM Runner` (`GraalJS` с лимитами CPU/RAM/времени).
  - `Output Validator & Metrics Collector` (валидация динамической `output_schema`, режимы `Async/Optimistic` и `Sync/Strict`, базовые метрики Micrometer -> Prometheus).
- **Инфраструктура:** `Docker Compose` (Redpanda, PostgreSQL, Valkey, Prometheus, Grafana).

### Осознанно НЕ входит в Stage 1:
- `Healing Plane` (LLM Agent, Sandbox, Preprocessor, MinIO).
- Автоматическая разведка (`Endpoint Discovery`), `Playwright`, `WAF Bypass`, `Auth & Session Manager`, `Dynamic Rate Limiter`.
- `Non-LLM ML Fallback`, Web UI, публичный API Gateway / SDK.

---

## Stage 2 — Self-Healing & Resilience (автономность и антибот)

**Цель:** превращение конвейера в полноценный самовосстанавливающийся движок с автоматической разведкой, обходом защит и адаптивным ограничением нагрузки.

### Входит в скоуп:
- **Healing Plane (`healing-plane-service`):**
  - `Healing Trigger / Debouncer` (`Valkey` lock `SET NX EX`).
  - `HTML / Context Preprocessor` (умное сжатие HTML с поддержкой генерации RegExp/JSON/DOM-стратегий).
  - `LLM Agent Service` (`Spring AI`, API-ключи, skills + tool calls, лимит итераций).
  - `Sandbox / Verification Service` (`GraalJS` + накопление и хранение `test_pages` в `MinIO`).
  - `Strategy Publisher` (опции `immediate`/`canary` и `auto`/`manual_approval`).
- **Control Plane & Fetcher:**
  - `Endpoint Discovery & Graph Builder` (`Playwright` + `Spring AI`, Scoped Discovery).
  - `Auth & Session Manager` (поддержание живых сессий и обновление кук/токенов).
  - `Dynamic Rate Limiter` (per-domain AIMD на базе `Valkey`).
  - `Anti-Bot Manager` + `WAF / Anti-Bot Bypass Service` (`Playwright` / опциональный TLS sidecar).

---

## Stage 3 — Advanced & Low Priority

**Цель:** расширение покрытия сложных сайтов, глубокая обратная связь и удобный интерфейс для конечных пользователей и разработчиков.

### Входит в скоуп:
- `JS Renderer Service` (выделенный пул `Playwright` для узлов с `requires_js: true`).
- `Non-LLM ML Fallback Service` *(второстепенный приоритет — детальная проработка в самом конце)*.
- Приём внешних бизнес-метрик напрямую от `Executor` и расширенный `Metrics Configurator`.
- Внешний слой: API Gateway, Web UI (визуальный конструктор целей и аппрув стратегий), Client SDK и адаптеры доставки (Webhook / gRPC).
