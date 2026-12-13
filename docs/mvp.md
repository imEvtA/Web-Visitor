# MVP Specification (Stage 1 — Core MVP)

Техническая спецификация контрактов, хранилищ и сценариев для реализации Stage 1 (см. [roadmap.md](roadmap.md)).

---

## 1. Контракты сообщений в Redpanda (Kafka API)

### Общие правила
- **Формат сериализации (Stage 1):** JSON + обязательный заголовок `schema_version` (в Kafka Headers) для безопасной эволюции контрактов.
- **Гарантия доставки:** `At-least-once` (коммит offset после обработки). Идемпотентность обеспечивается Read-Only/Immutable ключами в `Valkey`.
- **Трассировка:** сквозной `trace_id` (UUID v7) в каждом сообщении и заголовке.

### Топики

#### 1.1. `visitor.new-pages` *(Fetcher -> Parser)*
- **Policy:** `cleanup.policy=delete`, `retention=1h`
- **Key:** `{target_id}:{node_id}`
- **Value:**
```json
{
  "trace_id": "019b1234-...",
  "target_id": "ticket-concert-1",
  "node_id": "seats-api",
  "fetched_at": "2026-12-13T18:00:00.123Z",
  "http_status": 200,
  "content_type": "application/json",
  "valkey_key": "page:ticket-concert-1:seats-api:019b1234",
  "content_hash": "sha256:..."
}
```

#### 1.2. `visitor.parsed-data` *(Parser -> Graph Traversal, внутренний)*
- **Policy:** `cleanup.policy=delete`, `retention=1h`
- **Key:** `{target_id}` *(строгий порядок переходов автомата внутри таргета)*
- **Value:**
```json
{
  "trace_id": "019b1234-...",
  "target_id": "ticket-concert-1",
  "node_id": "seats-api",
  "parsed_at": "2026-12-13T18:00:00.135Z",
  "strategy_version": 3,
  "source": "vm",
  "confidence": 1.0,
  "transition_data": {
    "has_next_page": true,
    "next_cursor": "abc123"
  }
}
```

#### 1.3. `visitor.exec` *(Parser -> внешний Executor)*
- **Policy:** `cleanup.policy=delete`, `retention=24h`
- **Key:** `{target_id}`
- **Value:**
```json
{
  "trace_id": "019b1234-...",
  "target_id": "ticket-concert-1",
  "policy_id": "sniper-fast",
  "emitted_at": "2026-12-13T18:00:00.136Z",
  "source": "vm",
  "confidence": 1.0,
  "validation_status": "PENDING_ASYNC",
  "payload": {
    "sector": "VIP",
    "price": 15000,
    "available": 2
  }
}
```
*Примечание:* `validation_status` принимает `PENDING_ASYNC` в режиме `Async/Optimistic` и `VALID` в режиме `Sync/Strict`.

#### 1.4. `visitor.strategy-updates` *(Control Plane -> Parser & Fetcher)*
- **Policy:** `cleanup.policy=compact` *(хранит последнее актуальное состояние каждого ключа для прогрева локального кэша при старте воркера)*
- **Key:** `{target_id}:{node_id}`
- **Опция доставки кода (`delivery_mode`):**
  - `inline` — JS-код стратегии передаётся прямо в сообщении (`script_body`), убирая зависимость `Parser` от БД/API на старте.
  - `reference` — передаются метаданные и ссылка (`script_uri`) для загрузки кода из `Control Plane` (актуально для крупных стратегий).
- **Value:**
```json
{
  "target_id": "ticket-concert-1",
  "node_id": "seats-api",
  "strategy_version": 3,
  "status": "ACTIVE",
  "delivery_mode": "inline",
  "script_body": "function parse(ctx) { ... }",
  "script_uri": null,
  "updated_at": "2026-12-13T18:00:00.000Z"
}
```

#### 1.5. `visitor.dlq` *(Dead Letter Topic)*
- **Policy:** `cleanup.policy=delete`, `retention=7d`
- **Key:** `{original_key}`
- **Назначение:** приём сообщений, которые не удалось обработать (протухший ключ в `Valkey`, ошибка десериализации, критический сбой обработчика).
- **Value:**
```json
{
  "trace_id": "019b1234-...",
  "original_topic": "visitor.new-pages",
  "failed_service": "parser-service",
  "error_code": "VALKEY_KEY_EXPIRED",
  "error_message": "Raw payload not found in Valkey",
  "failed_at": "2026-12-13T18:02:01.000Z",
  "original_payload": "..."
}
```

---

## 2. Схема ключей в Valkey

### Архитектурные правила
- **Логическое разделение клиентов:** в коде сервисов сразу используются два независимых клиента/конфига — `cacheValkey` (для одноразовых сырых страниц) и `stateValkey` (для состояния FSM, дедупликации и будущих локов/сессий). В Stage 1 оба указывают на один инстанс `Valkey` в Docker Compose.
- **Eviction Policy (Stage 1):** `noeviction` + жёсткий короткий `TTL` на `page:*` + мониторинг `used_memory` в Prometheus/Grafana.
- **Сжатие (`compression` — опция):** поддерживаются режимы `none | lz4 | zstd`. Выбранный алгоритм передаётся в метаданных `visitor.new-pages` (`compression`), чтобы `Parser` корректно распаковывал данные (режим `none` удобен для локальной отладки).

### Таблица ключей (Stage 1)

| Ключ | Клиент | Тип | TTL | Назначение |
| :--- | :--- | :--- | :--- | :--- |
| `page:{target_id}:{node_id}:{trace_id}` | `cacheValkey` | `String` (bytes) | `120s` *(настраивается)* | **Write-Once** сырой ответ (HTML/JSON, опционально сжатый). Запись через `SET ... EX 120 NX` в `Fetcher`; строго **Read-Only** чтение в `Parser`; удаление только по `TTL`. |
| `dedup:{target_id}:{node_id}` | `stateValkey` | `String` | `24h` *(или из policy)* | `sha256`-хэш последнего валидного ответа. Атомарная проверка и обновление (Lua-скрипт на стороне Valkey) в `Response Classifier`. |
| `fsm:{target_id}` | `stateValkey` | `Hash` | `нет` *(или TTL неактивности)* | Текущее состояние автомата обхода графа (`current_run_id`, `context_json`, `last_transition_at`, `timeout_at`). Сохраняет прогресс при рестарте `fetcher-service`. |
| `fsm:colors:{target_id}:{run_id}` | `stateValkey` | `Hash` | `1h` *(или TTL прохода)* | Цвета вершин текущего прохода графа (`node_id -> WHITE \| GRAY \| BLACK`) для детекции циклов и отслеживания прогресса. |
| `fsm:queue:{target_id}:{run_id}` | `stateValkey` | `ZSET` | `1h` *(или TTL прохода)* | Приоритетная очередь обхода веток графа (вес = `priority` из `graph_definition`; выборка самой приоритетной ветки через `ZPOPMAX` за `O(log N)`). |

---

## 3. Схема таблиц в PostgreSQL (`control-plane-service`)

### Общие правила
- **Миграции:** `Flyway` (чистые версионированные `.sql` миграции).
- **Динамические структуры:** хранятся в типе `JSONB` (поддержка GIN-индексов и быстрой выборки полей).
- **Разделение статики и динамики графа:** PostgreSQL хранит только **статическое описание** графа и версий (включая `priority` веток/переходов). Динамическое состояние обхода (цвета вершин `WHITE/GRAY/BLACK` и приоритетная очередь) хранится в `stateValkey`.

### Таблицы (Stage 1)

1. **`targets`** — реестр целей и политик:
   - `id` (`VARCHAR`, PK) — `target_id`
   - `name` (`VARCHAR`, NOT NULL)
   - `status` (`VARCHAR`, NOT NULL) — `ACTIVE` | `PAUSED` | `NEEDS_ATTENTION`
   - `policy` (`JSONB`, NOT NULL) — интервалы, `validation_mode`, `dedup`, `compression`, `delivery_mode`
   - `output_schema` (`JSONB`, NOT NULL) — динамическая схема ожидаемых данных
   - `lock_version` (`INT`, NOT NULL) — оптимистическая блокировка (`@Version`)
   - `created_at`, `updated_at` (`TIMESTAMPTZ`, NOT NULL)

2. **`endpoint_graphs`** — версионируемое статическое описание графа `(Н)ДКА`:
   - `id` (`UUID`, PK)
   - `target_id` (`VARCHAR`, FK -> `targets.id`, NOT NULL)
   - `version` (`INT`, NOT NULL) — `UNIQUE(target_id, version)`
   - `is_active` (`BOOLEAN`, NOT NULL) — *Partial Unique Index*: не более одного активного графа на `target_id`
   - `graph_definition` (`JSONB`, NOT NULL) — узлы (URL, HTTP-метод, заголовки, таймер) и направленные переходы (предикаты, таймауты, **`priority`** ветки)
   - `created_at` (`TIMESTAMPTZ`, NOT NULL)

3. **`strategies`** — версионируемый каталог JS-скриптов:
   - `id` (`UUID`, PK)
   - `target_id` (`VARCHAR`, FK -> `targets.id`, NOT NULL)
   - `node_id` (`VARCHAR`, NOT NULL)
   - `version` (`INT`, NOT NULL) — `UNIQUE(target_id, node_id, version)`
   - `status` (`VARCHAR`, NOT NULL) — `TESTING` | `ACTIVE` | `BROKEN` | `ARCHIVED`
     - *Partial Unique Index:* `UNIQUE(target_id, node_id) WHERE status = 'ACTIVE'`
   - `language` (`VARCHAR`, NOT NULL, default `'JS'`)
   - `script_body` (`TEXT`, NOT NULL)
   - `created_by` (`VARCHAR`, NOT NULL) — `MANUAL` | `LLM_AGENT`
   - `created_at`, `updated_at` (`TIMESTAMPTZ`, NOT NULL)

4. **`outbox_events`** *(Transactional Outbox)* — гарантированная публикация событий в Redpanda:
   - `id` (`UUID`, PK)
   - `aggregate_type` (`VARCHAR`, NOT NULL) — например, `STRATEGY` | `GRAPH`
   - `aggregate_id` (`VARCHAR`, NOT NULL)
   - `topic` (`VARCHAR`, NOT NULL) — целевой топик Redpanda (например, `visitor.strategy-updates`)
   - `event_key` (`VARCHAR`, NOT NULL) — ключ партиционирования
   - `payload` (`JSONB`, NOT NULL)
   - `status` (`VARCHAR`, NOT NULL) — `PENDING` | `SENT` | `FAILED`
   - `created_at`, `sent_at` (`TIMESTAMPTZ`)

---

## 4. Контракт JS-стратегии для GraalJS (`Isolated Script VM Runner`)

### Правила исполнения и безопасности (Zero-Trust)
- **Производительность:** единый переиспользуемый `Engine` + кэширование скомпилированных `Source` скриптов + лёгкий `Context` (или пул контекстов со сбросом) на каждый вызов -> время исполнения `< 1–2ms`.
- **Изоляция:** `allowAllAccess(false)` — полный запрет доступа к Java-классам, файловой системе, сети и переменным окружения.
- **Лимиты ресурсов:** жёсткий `ResourceLimits` (`statementLimit`, например `100_000` инструкций) + внешний таймаут (`50–100ms` с вызовом `cancelExecution`) для защиты от бесконечных циклов.
- **HTML-парсинг:** в `ctx` передаётся безопасный read-only хелпер `html` (обёртка над `Jsoup` с ленивым парсингом, доступным только при HTML-контенте): `html.select(css)`, `html.selectFirst(css)` -> `text()`, `attr(name)`, `html()`. При этом нативно доступны `JSON.parse` и `RegExp`.

### Контракт функции `parse(ctx)`

Каждый скрипт в `strategies.script_body` экспортирует чистую функцию `parse(ctx)`:

```javascript
function parse(ctx) {
  // ctx = { raw, contentType, url, httpStatus, html }
  return {
    payload: { /* данные для visitor.exec, валидируются по output_schema */ },
    transition: { /* технические данные для visitor.parsed-data и переходов графа */ }
  };
}
```

### Режим публикации списков (`emit_mode` — опция в `policy`)
- **`single`** — возвращённый `payload` (объект или массив) публикуется как **одно** сообщение в `visitor.exec`.
- **`split_array`** — если `payload` является массивом элементов (например, 20 новостей или 50 билетов на одной странице), `Parser` разбивает его и публикует **отдельное сообщение** в `visitor.exec` на каждый элемент.

---

## 5. Definition of Done (Тестовый сценарий приёмки Stage 1)

### Тестовый стенд (`mock-target-server`)
Для детерминированной и воспроизводимой проверки MVP в `docker-compose.yml` поднимается локальный контролируемый Mock-сайт (эмуляция билетного оператора + ленты новостей):

- `GET /events` *(HTML)* — главная страница со списком событий, их `id`, названиями и ссылками на API залов.
- `GET /api/events/{id}/seats` *(JSON)* — схема мест и цены (поддерживает динамическое изменение остатков и пагинацию через `?cursor=...`).
- `GET /api/events/{id}/vip-reserve-check` *(JSON)* — высокоприоритетная ветка проверки доступности VIP-ложи.
- `GET /news` *(HTML)* — страница со списком новостей (для проверки `dedup` и `emit_mode: split_array`).
- `POST /admin/fault` — управляющий эндпоинт для инъекции сбоев в реальном времени:
  - переключение HTML-разметки (`v1` -> `v2` для проверки детекции поломки и hot-reload стратегии);
  - инъекция `503 Service Unavailable` / `429 Too Many Requests` / искусственной задержки;
  - инъекция «заглушки-капчи» (HTML с маркером челленджа) для проверки `Response Classifier`.

### Чек-лист приёмки (7 обязательных сценариев)

1. **Запуск одной командой:**
   - `docker compose up` поднимает инфраструктуру (Redpanda, PostgreSQL, Valkey, Prometheus, Grafana), `mock-target-server` и 3 сервиса ядра (`control-plane-service`, `fetcher-service`, `parser-service`) без ручных правок; Flyway автоматически применяет миграции.
2. **Сквозной обход графа с приоритетами и 3 цветами:**
   - Через `control-plane-service` создан `Target` с графом из 3 узлов (`events-html` -> ветка `vip-check` с `priority: 100` и ветка `seats-api` с `priority: 10`, плюс пагинация по `next_cursor`).
   - `fetcher-service` корректно ведёт цвета вершин (`WHITE -> GRAY -> BLACK`) в `fsm:colors:*`, выбирает ветки через `ZPOPMAX` из `fsm:queue:*`, отрабатывает переходы по `transition_data` из `visitor.parsed-data` и не зависает при таймауте узла.
3. **Claim-Check, сжатие и DLQ:**
   - Сырые ответы сохраняются в `cacheValkey` (проверены оба режима `compression: none` и `lz4`), читаются в `parser-service` строго Read-Only.
   - При искусственно протухшем/удалённом ключе в `Valkey` или битом JSON сообщение гарантированно попадает в `visitor.dlq` с корректным `error_code` и `trace_id`.
4. **Опциональная дедупликация (`dedup`):**
   - На `/news` при включённом `dedup: true` неизменённая страница отбрасывается в `Response Classifier` (нет лишних записей в `cacheValkey` и вызовов `parser-service`).
   - При обновлении контента на `/news` хэш меняется, и страница мгновенно проходит весь конвейер.
5. **Оба режима валидации и публикации (`validation_mode` & `emit_mode`):**
   - `validation_mode: async` отправляет результат в `visitor.exec` сразу (`PENDING_ASYNC`), а при инъекции сломанной разметки (`v2`) параллельный валидатор фиксирует просадку метрики и помечает стратегию невалидной.
   - `validation_mode: sync` блокирует невалидные данные и не пускает их в `visitor.exec`.
   - `emit_mode: single` и `split_array` работают согласно `policy` таргета.
6. **Hot-reload стратегии через Transactional Outbox:**
   - При заливке новой версии JS-стратегии (под разметку `v2`) в `control-plane-service` событие атомарно пишется в `outbox_events`, доставляется в `visitor.strategy-updates` (`compact`, проверены `inline` и `reference`), и `parser-service` переключается на новую версию без перезапуска контейнера.
7. **Изоляция `GraalJS` и наблюдаемость:**
   - Загрузка вредоносного скрипта (`while(true){}` или попытка вызова `Java.type('java.lang.System')`) блокируется `GraalJS` по `allowAllAccess(false)` / `statementLimit` / таймауту; воркер остаётся жив, метрики ошибок и latency по всем этапам отображаются на дашборде **Grafana**.
