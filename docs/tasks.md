# Stage 1 (Core MVP) — План задач и статус

Последовательный план реализации первой стадии. Каждая следующая фаза опирается на артефакты предыдущей.

**Легенда статусов:**
- `[x]` Готово
- `[/]` В работе
- `[ ]` Ожидает

---

## Фаза 0: Документация и проектирование
- [x] **0.1.** Согласовать общую архитектуру ядра ([architecture.md](architecture.md))
- [x] **0.2.** Разбить модули по этапам ([roadmap.md](roadmap.md))
- [x] **0.3.** Утвердить технологический стек и карту технологий ([tech-stack.md](tech-stack.md), [tech-mapping.md](tech-mapping.md))
- [x] **0.4.** Оформить Proposal и заметки по масштабированию ([proposal.md](proposal.md), [future-extensions.md](future-extensions.md))
- [x] **0.5.** Зафиксировать контракты MVP и критерии приёмки ([mvp.md](mvp.md))
- [x] **0.6.** Описать сервисы, контракты и связи Stage 1 ([stage1-services.md](stage1-services.md))
- [x] **0.7.** Зафиксировать рекомендованную структуру репозитория ([repo-structure.md](repo-structure.md))

---

## Фаза 1: Каркас проекта и локальная инфраструктура
- [x] **1.1.** Инициализировать мультимодульный проект (Java 25 + Spring Boot + Gradle Kotlin DSL / Maven) согласно [repo-structure.md](repo-structure.md)
- [x] **1.2.** Настроить `deploy/docker-compose.yml`: Redpanda (+ Redpanda Console), PostgreSQL, Valkey, Prometheus, Grafana
- [x] **1.3.** Создать init-скрипт создания топиков Redpanda (`visitor.new-pages`, `visitor.parsed-data`, `visitor.exec`, `visitor.strategy-updates`, `visitor.graph-updates`, `visitor.dlq`) с корректными `cleanup.policy` и `retention`
- [x] **1.4.** Реализовать общий модуль `libs/common-contracts`: DTO событий Redpanda, заголовки (`trace_id`, `schema_version`), enum опций (`validation_mode`, `emit_mode`, `compression`, `delivery_mode`), утилиты сжатия (`none`/`lz4`/`zstd`)

---

## Фаза 2: Тестовый стенд (`mock-target-server`)
- [x] **2.1.** Реализовать `services/mock-target-server` с эндпоинтами `/events` (HTML), `/api/events/{id}/seats` (JSON + пагинация), `/api/events/{id}/vip-reserve-check` (JSON), `/news` (HTML)
- [x] **2.2.** Добавить управляющий эндпоинт `POST /admin/fault` (смена вёрстки `v1`/`v2`, инъекция `503`/`429`, задержек и заглушки-капчи)
- [x] **2.3.** Добавить `mock-target-server` в `docker-compose.yml` и проверить ручными запросами

---

## Фаза 3: `control-plane-service`
- [x] **3.1.** Настроить PostgreSQL + Flyway миграции (`V1__init_schema.sql`: `targets`, `endpoint_graphs`, `strategies`, `outbox_events` + Partial Unique Indexes + GIN-индексы)
- [x] **3.2.** Реализовать `Policy Validator` (отсечение несовместимых опций из [architecture.md](architecture.md))
- [x] **3.3.** Реализовать `Target Registry`, `Graph Registry` и `Strategy Manager` (транзакционное переключение `ACTIVE` версии + запись в `outbox_events`)
- [x] **3.4.** Реализовать `Outbox Publisher` (фоновый поллер на Virtual Threads -> Redpanda)
- [x] **3.5.** Реализовать внутренний REST API (`/internal/v1/targets`, `/graphs`, `/strategies`, выдача кода для `delivery_mode: reference`)
- [x] **3.6.** Покрыть unit/integration тестами (Testcontainers: PostgreSQL + Redpanda; `@Tag("integration")` выделен в `./gradlew :services:control-plane-service:integrationTest`)

---

## Фаза 4: `fetcher-service`
- [x] **4.1.** Настроить два логических Valkey-клиента (`cacheValkey` и `stateValkey`) и консьюмер `visitor.graph-updates` для прогрева локального кэша графов
- [x] **4.2.** Реализовать `HTTP / Network Engine` (`java.net.http.HttpClient` + Virtual Threads + подстановка параметров из контекста)
- [x] **4.3.** Реализовать `Response Classifier`: классификация (`VALID` / `BLOCKED` / `TRANSIENT_ERROR`), опциональная атомарная дедупликация (Lua-скрипт в `stateValkey`), сжатие (`none`/`lz4`/`zstd`), Write-Once запись в `cacheValkey` (`SET ... NX EX`) и публикация в `visitor.new-pages` после `ACK`
- [x] **4.4.** Реализовать `Graph Traversal Service`: хранение цветов (`fsm:colors:*`), приоритетная очередь (`fsm:queue:*` через `ZSET` / `ZPOPMAX`), таймер-триггеры корневых узлов, таймаут-переходы и консьюмер `visitor.parsed-data`
- [x] **4.5.** Подключить Micrometer-метрики Fetcher и написать интеграционные тесты (`@Tag("integration")` Valkey-тест выделен в `./gradlew :services:fetcher-service:integrationTest`)

---

## Фаза 5: `parser-service`
- [x] **5.1.** Настроить `cacheValkey` (Read-Only), консьюмер `visitor.strategy-updates` (прогрев локального кэша стратегий + поддержка `inline` и `reference`) и консьюмер `visitor.new-pages` (с отправкой битых/протухших сообщений в `visitor.dlq`)
- [x] **5.2.** Реализовать `Isolated Script VM Runner` на **GraalJS**: общий `Engine`, кэш `Source`, изоляция `allowAllAccess(false)`, `ResourceLimits` (`statementLimit`), внешний таймаут (`cancelExecution`) и read-only `HtmlHelper` на базе `Jsoup`
- [x] **5.3.** Реализовать `Output Validator & Metrics Collector`: валидация по динамической JSON Schema (`output_schema`), режимы `validation_mode` (`async` / `sync`), режимы `emit_mode` (`single` / `split_array`), публикация в `visitor.parsed-data` и `visitor.exec`
- [x] **5.4.** Написать тесты безопасности `GraalJS` (бесконечный цикл, попытка доступа к Java-классам) и интеграционные тесты конвейера

---

## Фаза 6: Наблюдаемость и сквозная приёмка (Definition of Done)
- [x] **6.1.** Настроить `Prometheus` scrape configs для всех 3 сервисов и базовый дашборд в `Grafana` (latency, RPS, ошибки VM, валидация, DLQ, память JVM)
- [x] **6.2.** Подготовить полный стек `docker-compose.yml` и автоматизированный скрипт прогона **сценариев приёмки** (`deploy/e2e/verify-e2e.sh`, Stage 1 + Stage 1.5) против `mock-target-server` *(поддерживает автоматическое переключение между host localhost и внутренней сетью Docker Compose)*
- [x] **6.3.** Провести ревью метрик, утечек памяти (ограничение `sourceCache` в `GraalJS`, `@PreDestroy` закрытие `HttpClient`) и зафиксировать завершение Stage 1

---

# Stage 1.5 (Composable Traversal Engine) — План задач и статус

Расширение движка обхода фетчера до гибридной модели: базовые примитивы + параллелизм `max_concurrency` + декларативные комбинаторы / Java Fluent SDK + кастомный навигатор в `GraalJS` ([stage1_5-traversal.md](stage1_5-traversal.md)).

## Фаза 7: Проектирование примитивов и Java Fluent SDK
- [x] **7.1.** Финализировать состав базовых примитивов, комбинаторов (`NEXT`, `FAN_OUT`, `PAGINATE`, `SEQUENCE`, `SWITCH`), компараторов `VisitGuard` (`OriginScopeGuard`, `EndpointAddressGuard`, `PageCharacteristicsGuard`, `customJs`), правил конечных вершин `TerminalRule`, обрезки графа `GraphPruning` и API `tools.*` для `GraalJS` ([stage1_5-traversal.md](stage1_5-traversal.md))
- [x] **7.2.** Расширить контракты графа, `GraphDefinitionValidator` и `Policy Validator` (`frontier_mode`, `visited_policy`, `max_concurrency`, `TraversalBounds`, `VisitGuard`, `TerminalRule`, правила совместимости из раздела 7 [stage1_5-traversal.md](stage1_5-traversal.md)) с сохранением 100% обратной совместимости со Stage 1
- [x] **7.3.** Реализовать типобезопасный Java Fluent Builder (`TraversalGraph`), единый DSL предикатов `Condition`, модели `VisitGuards` / `TerminalRules` / `TraversalCommand` в `libs/` + unit-тесты сериализации и валидации

---

## Фаза 8: Ядро примитивов и `max_concurrency` в `fetcher-service`
- [x] **8.1.** Перевести `FsmStatePort` / `ValkeyFsmStateAdapter` на токены-стекфреймы `TraversalTask` (`frame_context <= 32 KB` и атомарный `Hash` `fsm:shared:{target_id}:{run_id}` `<= 64 KB` / `256` ключей), строгую корреляцию `(target_id, active_run_id, task_id = trace_id, node_id)` через атомарный `ZREM == 1` на `fsm:inflight:{target_id}:{run_id}` (без legacy fallback по `node_id`), лёгкий не-JSON sidecar `fsm:task_visit_keys:{target_id}:{run_id}` (`taskId -> visitKey` для Lua claim/release/reap под `PER_REQUEST` без декодирования `fsm:tasks`), счётчики `fsm:inflight_nodes:{target_id}:{run_id}` и `fsm:visit_inflight:{target_id}:{run_id}`, партиционированные по узлам очереди `fsm:queue:{target_id}:{run_id}:{node_id}` с инвертированным префиксом `%016x:%s` для FIFO tie-break в `ZPOPMAX` (`PRIORITY` / `BFS` / `DFS`), раскраску `PER_NODE` / `PER_REQUEST` (каноникализация URL, `sha256(method + "\0" + canonicalUrl + "\0" + renderedBody)`, сортировка `(key, value)` пар, glob-суффикс `*` в `ignored_query_params`, ключ `dedup:{target_id}:{node_id}:{reqHash}`), индекс `fsm:children:{target_id}:{run_id}:{parentTaskId}` для атомарного `PRUNE_FRONTIER` (без затрагивания `GRAY`) и явные TTL/`HDEL`/`UNLINK` под `stateValkey 256mb noeviction`
- [x] **8.2.** Реализовать стадийно-разделённый конвейер охранных фильтров (`VisitGuard`: `PRE_FETCH` / `ON_REDIRECT` / `RESPONSE_HEAD` / `POST_PARSE`; запрет `OriginScope` внутри `Not`; `RE2/J` для пользовательских regex; connect-time DNS/IP pinning с полным IANA IPv4/IPv6 blocklist включая `ff00::/8`, отклонением `userinfo` и неканонических числовых IP; проверка `3xx`-редиректов с `301`/`302`/`303` same-origin `POST`->`GET` и сбросом `Authorization`/`Cookie`/`Proxy-Authorization` и `POST`/`PUT`/`DELETE`/`PATCH` body при смене origin; потоковый abort на `ResponseInfo` до буферизации тела; нормализация `Content-Type` до `;` и приоритет `allowedHttpStatuses`), `TerminalRule`, `pruneWhen`, нативные комбинаторы (`NEXT`, `FAN_OUT`, `PAGINATE`, `SEQUENCE`, `SWITCH`, совместимость с legacy `transitions`), URL-reference шаблоны `{href}` (`parentUri.resolve(...).normalize()`), предохранители `TraversalBounds` и ограниченный enum `ReasonCode` в Prometheus-метриках
- [x] **8.3.** Перевести диспетчер `GraphTraversalService` на $O(|V|)$ Lua-алгоритм claim по ненасыщенным per-node очередям (без HoL-блокировки и декодирования JSON в Lua) и параллельное выполнение слотов до `max_concurrency` (глобально и per-node) на Virtual Threads с глобальным семафором байтового бюджета in-flight HTTP-ответов, дефолтом `task_timeout_ms = min(run_timeout_ms, max(nodeMaxHttpTimeout + 2000, 5000))`, корректной семантикой `eager_slot_release` и отменой/отбрасыванием in-flight HTTP-результатов при `ABORT_RUN` + гарантировать отправку `ParsedDataEvent` из `parser-service` при пустом `transition`

---

## Фаза 9: Скриптовый навигатор `GraalJS` и сквозная проверка Stage 1.5
- [x] **9.1.** Поднять `mem_limit >= 768m` для `fetcher-service` и реализовать изолированный `GraalJsNavigatorRunner` (ленивая инициализация общего `Engine` только при наличии `navigator` или `custom_js`, `navigate(ctx, tools) -> List<TraversalCommand>` с порядком редукции `APPEND`, переопределением `node.navigator` над `graph.navigator` и лимитом `script_body <= 64 KB`, а также `CUSTOM_JS` компараторы `VisitGuard` / `TerminalRule` с переиспользованием одного `Context` на `FAN_OUT` батч), рекурсивный deep-freeze `ctx` и `candidate` (plain JS `candidate.resolvedUri` с `query: ""`), `ConversionBudget` и лимит команд (`<= 256`) в `tools.*`, statement/timeout лимиты и bounded-кэш `Source`
- [x] **9.2.** Расширить `mock-target-server` и интеграционные/E2E-тесты сценариями параллельного `fanOut` (`max_concurrency > 1`), `BFS`/`DFS`, изоляции стекфреймов, фильтрации внешних доменов/редиректов (`OriginScopeGuard`, DNS rebinding / SSRF), `TerminalRule`, обрезки графа и кастомного `GraalJS`-навигатора (плюс регрессия всех 7 сценариев Stage 1)
