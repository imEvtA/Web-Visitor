# Stage 1 (Core MVP): Микросервисы, контракты и связи

Детальное описание сервисов первой стадии, их внутренних модулей, внешних интерфейсов и потоков данных.

---

## Общая схема связей Stage 1

```mermaid
flowchart LR
    subgraph Infra["Инфраструктура"]
        PG[(PostgreSQL)]
        VK_C[(Valkey: cache)]
        VK_S[(Valkey: state)]
        RP[[Redpanda / Kafka]]
        PROM[Prometheus + Grafana]
    end

    subgraph CP["control-plane-service"]
        TR[Target Registry & Policy Validator]
        SM[Strategy Manager]
        OB[Outbox Publisher]
    end

    subgraph FT["fetcher-service"]
        GT[Graph Traversal FSM]
        HE[HTTP Engine]
        RC[Response Classifier]
    end

    subgraph PR["parser-service"]
        PO[Parser Orchestrator]
        VM[GraalJS VM Runner]
        OV[Output Validator & Metrics]
    end

    MOCK[mock-target-server]
    EXEC[External Executor / Test Consumer]

    TR --> PG
    SM --> PG
    PG --> OB
    OB -->|visitor.strategy-updates| RP

    RP -->|visitor.strategy-updates| GT
    RP -->|visitor.parsed-data| GT
    GT <--> VK_S
    GT --> HE
    HE -->|HTTP| MOCK
    HE --> RC
    RC <-->|dedup| VK_S
    RC -->|Write-Once| VK_C
    RC -->|visitor.new-pages| RP

    RP -->|visitor.strategy-updates| PO
    RP -->|visitor.new-pages| PO
    PO -->|Read-Only| VK_C
    PO --> VM
    VM --> OV
    OV -->|visitor.parsed-data| RP
    OV -->|visitor.exec| RP
    PO -->|errors| RP
    RP -->|visitor.exec| EXEC

    CP -.->|Micrometer| PROM
    FT -.->|Micrometer| PROM
    PR -.->|Micrometer| PROM
```

---

## 1. `control-plane-service`

**Зона ответственности:** единый источник правды для таргетов, политик, графов и стратегий. Внутренний административный REST API для ручного управления на Stage 1.

### Внутренние модули
- **`target` (`Target Registry` + `Policy Validator`):** CRUD по `targets`, валидация несовместимых комбинаций опций (см. [architecture.md](architecture.md)).
- **`graph` (`Graph Registry`):** версионирование `endpoint_graphs`, активация версии графа, публикация события обновления.
- **`strategy` (`Strategy Manager`):** версионирование `strategies`, транзакционное переключение `ACTIVE` версии (под защитой Partial Unique Index).
- **`outbox` (`Outbox Publisher`):** фоновый поллер (Virtual Thread) таблицы `outbox_events` -> публикация в `Redpanda` -> пометка `SENT`.

### Контракты
- **Хранилище:** `PostgreSQL` (`targets`, `endpoint_graphs`, `strategies`, `outbox_events`), миграции через `Flyway`.
- **Публикует в Redpanda:**
  - `visitor.strategy-updates` *(compact)* — при активации/отключении стратегии.
  - `visitor.graph-updates` *(compact)* — при активации новой версии графа или изменении `policy`/`status` таргета (потребляется `fetcher-service`).
- **Внутренний REST API (Stage 1, для управления и `delivery_mode: reference`):**
  - `POST /internal/v1/targets` — создать таргет (проходит `Policy Validator`).
  - `PATCH /internal/v1/targets/{targetId}/status` — перевести в `ACTIVE` / `PAUSED`.
  - `POST /internal/v1/targets/{targetId}/graphs` — загрузить и активировать версию графа.
  - `POST /internal/v1/targets/{targetId}/strategies` — загрузить JS-стратегию и активировать версию.
  - `GET /internal/v1/strategies/{targetId}/{nodeId}/versions/{version}` — выдача `script_body` для режима `delivery_mode: reference`.

---

## 2. `fetcher-service`

**Зона ответственности:** обход графа эндпоинтов, выполнение HTTP-запросов, фильтрация ответов, опциональная дедупликация и запись сырого контента в `Valkey`.

### Внутренние модули
- **`traversal` (`Graph Traversal Service`):**
  - Локальный кэш активных графов и политик (прогревается и обновляется из `visitor.graph-updates`).
  - Планировщик таймеров корневых узлов (Virtual Threads) и обработчик таймаут-переходов.
  - Консьюмер `visitor.parsed-data`: вычисляет предикаты переходов, обновляет цвета вершин (`WHITE -> GRAY -> BLACK`) в `fsm:colors:*` и кладёт следующие узлы в `fsm:queue:*` (`ZSET`) с весом `priority`.
  - Воркер выборки из `fsm:queue:*` через `ZPOPMAX`.
- **`http` (`HTTP / Network Engine`):**
  - Stateless обёртка над `java.net.http.HttpClient` + Virtual Threads.
  - Подстановка URL-параметров из контекста обхода (`context_json`), заголовков и таймаутов из `graph_definition`.
- **`classifier` (`Response Classifier`):**
  - Классификация: `VALID` (`2xx` + отсутствие маркеров заглушки/капчи), `BLOCKED` (`403`/`429`/маркер капчи), `TRANSIENT_ERROR` (`5xx`/сетевой таймаут).
  - При `dedup: true`: атомарный Lua-скрипт проверки `sha256` в `stateValkey` (`dedup:{target_id}:{node_id}`).
  - Сжатие (`none | lz4 | zstd`), Write-Once запись в `cacheValkey` (`SET page:... EX ttl NX`), и только после `ACK` — публикация в `visitor.new-pages`.

### Контракты
- **Потребляет из Redpanda:**
  - `visitor.graph-updates` *(свой consumer group на каждый инстанс для прогрева локального кэша)*.
  - `visitor.parsed-data` *(group: `fetcher-traversal-group`)*.
- **Публикует в Redpanda:**
  - `visitor.new-pages` — ссылки на валидные сырые ответы.
  - `visitor.dlq` — при критических ошибках сериализации/конфигурации.
- **Работа с Valkey:**
  - `stateValkey`: `fsm:{target_id}`, `fsm:colors:{target_id}:{run_id}`, `fsm:queue:{target_id}:{run_id}`, `dedup:{target_id}:{node_id}`.
  - `cacheValkey`: `page:{target_id}:{node_id}:{trace_id}` *(Write-Once)*.

---

## 3. `parser-service`

**Зона ответственности:** чтение сырых страниц, выполнение JS-стратегий в изолированной `GraalJS` VM, валидация по `output_schema`, сбор метрик и публикация результатов.

### Внутренние модули
- **`orchestrator` (`Parser Orchestrator`):**
  - Локальный кэш активных стратегий (прогревается из `visitor.strategy-updates`; при `delivery_mode: reference` подтягивает `script_body` по REST из `control-plane-service`).
  - Консьюмер `visitor.new-pages`: читает сырой ответ из `cacheValkey` (строго Read-Only), распаковывает согласно полю `compression`. Если ключ отсутствует/протух -> отправка в `visitor.dlq`.
- **`vm` (`Isolated Script VM Runner`):**
  - Общий `GraalJS` `Engine` + кэш скомпилированных `Source`.
  - Изолированный `Context` (`allowAllAccess(false)`), `ResourceLimits` (`statementLimit`), таймер отмены (`cancelExecution`).
  - Read-only `HtmlHelper` на базе `Jsoup` для CSS-селекторов.
- **`validator` (`Output Validator & Metrics Collector`):**
  - Валидация `payload` по динамической JSON Schema (`output_schema`).
  - Режим `Async/Optimistic`: немедленная публикация в `visitor.exec` (`PENDING_ASYNC`), параллельный запуск валидации в Virtual Thread; при провале — инкремент метрик ошибок и пометка стратегии деградировавшей.
  - Режим `Sync/Strict`: валидация до публикации; при провале — блокировка отправки в `visitor.exec` и запись в `visitor.dlq` / метрики.
  - Поддержка `emit_mode: single | split_array`.
  - Всегда публикует `transition_data` (если присутствует) в `visitor.parsed-data`.

### Контракты
- **Потребляет из Redpanda:**
  - `visitor.strategy-updates` *(прогрев локального кэша на каждом инстансе)*.
  - `visitor.new-pages` *(group: `parser-workers-group`)*.
- **Публикует в Redpanda:**
  - `visitor.parsed-data` — данные для переходов графа в `fetcher-service`.
  - `visitor.exec` — финальные данные для внешнего `Executor`.
  - `visitor.dlq` — протухшие ключи `Valkey`, ошибки исполнения/таймаута `GraalJS`, невалидный JSON.
- **Работа с Valkey:**
  - `cacheValkey`: `page:{target_id}:{node_id}:{trace_id}` *(строго Read-Only)*.
- **Внешние вызовы:**
  - `control-plane-service` REST (`GET /internal/v1/strategies/...`) — только в режиме `delivery_mode: reference`.

---

## 4. `mock-target-server` *(Test Harness)*

**Зона ответственности:** детерминированный тестовый стенд для разработки и приёмки Stage 1 (и в будущем Stage 2).
- Лёгкий Spring Boot / HTTP сервис в `docker-compose.yml` с эндпоинтами `/events`, `/api/events/{id}/seats`, `/api/events/{id}/vip-reserve-check`, `/news` и управляющим `/admin/fault`.

---

## 5. Сквозные метрики (Micrometer -> Prometheus -> Grafana)

Каждый сервис экспортирует `/actuator/prometheus`. Ключевые метрики Stage 1:
- **Fetcher:** `visitor_fetch_requests_total{target, node, classification}`, `visitor_fetch_latency_seconds`, `visitor_dedup_skipped_total`, `visitor_valkey_write_bytes`.
- **Parser:** `visitor_parse_duration_seconds{target, node}`, `visitor_vm_errors_total{reason}` (`timeout`, `statement_limit`, `js_exception`), `visitor_schema_validation_total{target, status}`, `visitor_dlq_messages_total{service, error_code}`.
- **Control Plane:** `visitor_outbox_pending_count`, `visitor_strategy_updates_total`.
