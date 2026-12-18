# Stage 1.5 — Composable Hybrid Traversal Engine

Финальная спецификация гибридного движка обхода графа эндпоинтов (по итогам задачи **7.1**): базовые примитивы ядра, управляемый параллелизм (`max_concurrency`), шаблонные компараторы посещения вершин (`VisitGuard`) с готовыми обёртками, классификатор конечных вершин (`TerminalRule`), многоуровневая обрезка графа (`GraphPruning`), декларативные комбинаторы с Java Fluent SDK и скриптовый навигатор в песочнице `GraalJS`.

> **Статус:** Спецификация утверждена (Task **7.1**). Обратная совместимость со всеми контрактами и 7 сценариями приёмки Stage 1 — **100%**.

---

## 1. Мотивация и ключевые принципы Stage 1.5

В **Stage 1 (Core MVP)** обход в `fetcher-service` работает как фиксированный автомат Best-First Search (`ZSET` по статическому `priority`) с единым плоским словарём `context_json` на весь `run_id`, раскраской строго по `nodeId` и последовательной выборкой узлов (`concurrency = 1`).

Цели **Stage 1.5**:
1. **Разделить механизм и политику обхода:** ядро предоставляет атомарные гарантии (очереди, стекфреймы, 3-цветная защита от циклов, лимиты параллелизма, охранные фильтры границ и глубины), поверх которых разработчики (Кейс 3 — SDK/библиотека) и будущий LLM-агент разведки (Stage 2) строят произвольные алгоритмы обхода.
2. **Изолированные стекфреймы (`frame_context`) и ветвление `1 -> N` (`FAN_OUT`):** исключить перезапись переменных контекста между параллельными ветками обхода (каталог $\to N$ карточек событий/товаров).
3. **Управляемый параллелизм (`max_concurrency`):** выполнять независимые ветки одного `run_id` параллельно на **Virtual Threads** с контролем числа `GRAY` (in-flight) задач глобально на прогон и опционально на конкретный тяжёлый `node_id`.
4. **Жёсткий контроль границ, конечных вершин и обрезки графа:**
   - **Шаблонный компаратор посещения (`VisitGuard`):** расширяемый разработчиком фильтр *«посещать вершину или нет»* + готовые обёртки контроля выхода во внешние домены/эндпоинты (включая HTTP-редиректы) и фильтрации по адресам/характеристикам страницы.
   - **Определитель конечных вершин (`TerminalRule`):** функция/правило, точно фиксирующее листовые вершины, которые нужно скачать и распарсить для `visitor.exec`, но **глубже которых опускаться категорически запрещено**.
   - **Многоуровневая обрезка графа (`GraphPruning`):** отсечение поддеревьев (`pruneWhen`), срез `FAN_OUT`, активная чистка фронтира очереди (`PRUNE_SIBLINGS` / `PRUNE_NODE`) и раннее штатное завершение прогона (`COMPLETE_RUN`).
5. **Двухслойный гибрид:**
   - **Слой 1 (Zero-VM Overhead, ~85–90% кейсов):** нативные Java-комбинаторы (`NEXT`, `FAN_OUT`, `PAGINATE`, `SEQUENCE`, `SWITCH`) + типобезопасный Java Fluent SDK (`TraversalGraph`).
   - **Слой 2 (Full Custom Control, ~10–15% кейсов):** пользовательский скрипт `navigate(ctx, tools)` в Zero-Trust песочнице `GraalJS`, порождающий типизированные команды `TraversalCommand`, которые затем обязательно проходят через конвейер проверок ядра (`TerminalRule -> VisitGuard -> VisitedPolicy -> TraversalBounds`).

---

## 2. Сквозной поток данных и корреляция стекфреймов через `trace_id`

```mermaid
sequenceDiagram
    participant Q as stateValkey (Queue + Frames)
    participant GT as GraphTraversalService (Fetcher)
    participant VG as VisitGuard & TerminalRule
    participant HTTP as HTTP Engine (Virtual Threads)
    participant PR as parser-service
    participant NAV as Combinators / GraalJS Navigator

    GT->>Q: Claim up to min(runFreeSlots, nodeFreeSlots) tasks
    Q-->>GT: TraversalTask(taskId, nodeId, frameContext, depth)
    GT->>VG: Render request & evaluate pre-fetch VisitGuard + PreFetchTerminalRule
    alt VisitGuard == SKIP
        VG-->>GT: Mark skipped metric, release slot, claim next
    else VisitGuard == VISIT
        GT->>HTTP: Execute(trace_id = taskId) + check OriginScopeGuard on 3xx Redirects
        HTTP-->>GT: Response headers/body -> ResponseCharacteristicsGuard
        alt Known Terminal with eager_slot_release == true
            GT->>PR: cacheValkey + visitor.new-pages (trace_id = taskId)
            GT->>Q: Immediately mark visitKey = BLACK & free concurrency slot
        else Non-terminal (or standard lifecycle)
            GT->>PR: cacheValkey + visitor.new-pages (trace_id = taskId)
            PR-->>GT: visitor.parsed-data (trace_id = taskId, transition_data, siempre emitted)
            GT->>Q: Load TraversalTask by taskId, mark visitKey = BLACK
            GT->>VG: Evaluate PostParseTerminalRule & pruneWhen
            alt Not terminal & not pruned
                GT->>NAV: Evaluate Combinators OR navigate(ctx, tools)
                NAV-->>GT: List<TraversalCommand>
                GT->>VG: Filter child candidates via VisitGuard + VisitedPolicy + TraversalBounds
                GT->>Q: Enqueue surviving child tasks + schedule free slots
            end
        end
    end
```

### Ключевые инварианты конвейера
1. **Корреляция стекфрейма (`trace_id = task_id`):** `NewPageEvent.traceId` и `ParsedDataEvent.traceId` несут `task_id` конкретного `TraversalTask`. При получении `ParsedDataEvent` фетчер восстанавливает `TraversalTask` из `fsm:tasks:{target_id}:{run_id}` по `trace_id` *(с fallback-поиском единственной активной `GRAY`-задачи по `node_id` для 100% совместимости с legacy unit-тестами Stage 1)*.
2. **Гарантированное освобождение `GRAY`-слотов:** `parser-service` (`OutputValidatorService`) для успешно обработанных страниц **всегда** публикует `ParsedDataEvent` (даже если `transition` пуст — `transition_data: {}`), а при уходе страницы в `visitor.dlq` или сетевой ошибке слот освобождается по `task_timeout_ms` (меньшему или равному `run_timeout_ms`).

---

## 3. Фундамент ядра: базовые примитивы (`fetcher-service`)

### 3.1. Токен обхода (`TraversalTask` / Stackframe)

Иммутабельная единица очереди и исполнения:

| Поле | Тип | Описание |
| :--- | :--- | :--- |
| `task_id` | `String (UUID)` | Уникальный ID задачи, передаваемый через весь конвейер в поле `trace_id` |
| `run_id` | `String (UUID)` | ID текущего прогона графа |
| `node_id` | `String` | Целевой узел из `GraphConfig` |
| `parent_task_id` | `String?` | Родительский токен (`null` для `root`); используется для трассировки и `PRUNE_SIBLINGS` |
| `depth` | `int` | Глубина от корневого узла (`0` для `root`) |
| `priority` | `double` | Приоритет выборки из очереди (`FrontierMode.PRIORITY`) |
| `sequence_no` | `long` | Монотонный порядковый номер внутри `run_id` (детерминирует `BFS` / `DFS` и tie-break) |
| `attempt` | `int` | Номер попытки запроса (`>= 1`) |
| `known_terminal` | `boolean` | Признак того, что вершина уже признана конечной на этапе постановки/скачивания |
| `frame_context` | `Map<String, Object>` | Изолированный стекфрейм ветки (наследуется ребёнком как shallow-copy + патч перехода) |

**Иерархия контекстов при рендеринге (`url`, `headers`, `body_template`):**
`frame_context` (локальный фрейм ветки) $\succ$ `shared_context` (общий словарь прогона в `fsm:{target_id}`) $\succ$ `node.default_vars` (дефолты узла).
Относительные ссылки в шаблонах (например, `/items/42` при динамическом `{href}`) автоматически резолвятся относительно `URI` родительской задачи (`URI.resolve`).

### 3.2. Расширенная спецификация вершины (`NodeSpec`)

Помимо полей Stage 1 (`id`, `url`, `method`, `headers`, `timeout_ms`, `root`, `interval_ms`, `priority`), вершина поддерживает опциональные поля Stage 1.5:
- `body_template` (`String?`): шаблон тела запроса с подстановкой `{var}` (для `POST`/`PUT` API поиска и пагинации).
- `default_vars` (`Map<String, Object>?`): стартовые значения переменных фрейма (особенно удобно для `root`-узлов, например `{"page": 1}`).
- `unresolved_placeholder_policy`:
  - `EMPTY_STRING` *(дефолт — совместимость со Stage 1, например `?cursor={next_cursor}` на первой странице превращается в `?cursor=`)*;
  - `SKIP_TASK` *(пропустить задачу, если обязательная переменная отсутствует)*;
  - `FAIL_TASK` *(зафиксировать ошибку конфигурации/шаблона)*.
- `terminal` (`boolean`, дефолт `false`): жёсткая статическая пометка конечной вершины (листа графа).
- `eager_slot_release` (`boolean`, дефолт `false`): только для `terminal`-вершин — освобождать `GRAY`-слот сразу после `ACK` от `cacheValkey` и `visitor.new-pages`, не дожидаясь ответа `parser-service`.
- `max_concurrency` (`Integer?`): локальный лимит параллельных запросов конкретно к этому `node_id` (`1 <= node.max_concurrency <= graph.max_concurrency`).
- `max_visits` (`Integer?`): индивидуальный потолок посещений данного `node_id` за прогон (переопределяет глобальный `bounds.max_visits_per_node`).
- `guards` (`List<VisitGuardSpec>?`): локальные компараторы посещения для данного узла (дополняют глобальные `graph.guards` по `AND`).
- `prune_when` (`Condition?`): условие обрезки поддерева данной вершины после парсинга.

### 3.3. Дисциплины очереди (`FrontierMode`)

Единая реализация поверх `ZSET` (`fsm:queue:{target_id}:{run_id}`) и атомарного `ZPOPMAX`:
- **`PRIORITY`** *(дефолт Stage 1)*: `score = task.priority` (при равном приоритете tie-break в пользу меньшего `sequence_no`).
- **`BFS`** *(поиск в ширину, FIFO)*: `score = -task.sequence_no` — строгий обход по слоям глубины.
- **`DFS`** *(поиск в глубину, LIFO)*: `score = +task.sequence_no` — стековое погружение в самую свежую дочернюю ветку до листа/обрезки.

### 3.4. Политика посещений и 3-цветная раскраска (`VisitedPolicy`)

Цвета `WHITE -> GRAY -> BLACK` отслеживают in-flight задачи и отсекают циклы/дубликаты:
- **`PER_NODE`** *(дефолт Stage 1)*: `visitKey = nodeId`. Повторный заход разрешён только при `allow_revisit: true` на сработавшем переходе.
- **`PER_REQUEST`**: `visitKey = nodeId + ":" + sha256(method + canonicalUrl + renderedBody)`.
  - Опция `canonicalize_url` (дефолт `true` для `PER_REQUEST`): удаление `#fragment`, приведение схемы/хоста к lower-case, лексикографическая сортировка query-параметров и опциональное удаление игнорируемых параметров (`ignored_query_params`, например `utm_*`, `_ts`), чтобы `/list?b=2&a=1#top` и `/list?a=1&b=2` считались одной вершиной.

### 3.5. Параллелизм внутри прогона (`max_concurrency`) и ключи `stateValkey`

- Диспетчер `GraphTraversalService` поддерживает до `graph.max_concurrency` (дефолт `1`, диапазон `1..64`) одновременных `GRAY`-задач на прогон на **Virtual Threads** (`Executors.newVirtualThreadPerTaskExecutor()`), с учётом опционального `node.max_concurrency` на конкретный узел.
- Прогон переходит в `COMPLETED`, когда очередь `fsm:queue` пуста **и** количество активных `GRAY`-задач равно `0` (либо вызвана команда `COMPLETE_RUN`).
- **Схема ключей в `stateValkey`:**
  - `fsm:{target_id}` (`Hash`): `run_id`, `status` (`IN_PROGRESS | COMPLETED | ABORTED`), `shared_context_json`, `seq_counter`, `task_count`, `in_flight_count`, `last_transition_at`, `timeout_at`.
  - `fsm:tasks:{target_id}:{run_id}` (`Hash`): `taskId -> TraversalTask (JSON)`.
  - `fsm:colors:{target_id}:{run_id}` (`Hash`): `visitKey -> WHITE | GRAY | BLACK`.
  - `fsm:visits:{target_id}:{run_id}` (`Hash`): `nodeId -> integer count` (для `max_visits_per_node` и `ctx.stats`).
  - `fsm:queue:{target_id}:{run_id}` (`ZSET`): `taskId -> score`.

---

## 4. Охранный контур графа: `VisitGuard`, `TerminalRule` и `GraphPruning`

### 4.1. Шаблонный компаратор посещения (`VisitGuard` — «посещать вершину или нет»)

`VisitGuard` определяет, допустимо ли посещать кандидата `VertexCandidate`. Проверяется **трижды**:
1. **Pre-Enqueue / Pre-Fetch:** после рендеринга `resolvedUri` и сборки `frame_context` до отправки HTTP-запроса.
2. **On-Redirect (внутри HTTP Engine):** если сервер возвращает `301/302/303/307/308` с заголовком `Location`, целевой `redirectUri` обязан пройти адресные/доменные `VisitGuard` до следования по редиректу (защита от открытых редиректов во внешние домены и SSRF).
3. **Response-Head / Pre-Cache:** проверка HTTP-характеристик полученного ответа (`httpStatus`, `contentType`, `contentLength`) до записи в `cacheValkey` и отправки в `parser-service`.

#### Модель входа (`VertexCandidate`) и выхода (`VisitDecision`)
- **`VertexCandidate`:** `{ targetId, runId, nodeId, parentNodeId, depth, method, resolvedUri (scheme, host, port, path, extension, queryParams), headers, frameContext, sharedContext, parentTransitionData, responseMeta? (status, contentType, contentLength, redirectedFromUri) }`.
- **`VisitDecision`:**
  - `VISIT` — разрешить посещение;
  - `SKIP(reason)` — пропустить только данную вершину (запрос не выполняется, инкрементируется метрика `visitor_traversal_guard_skipped_total{target, node, guard, reason}`);
  - `ABORT_RUN(reason)` — аварийно прервать весь прогон при критическом нарушении политики безопасности.

#### Как разработчик задаёт собственный компаратор (Шаблонный контракт)
Поддерживаются **два эквивалентных способа расширения** + логические связки `allOf` (`AND`), `anyOf` (`OR`), `not` (`NOT`):
1. **В Java SDK / Embedded-режиме (`@FunctionalInterface VisitComparator` / `VisitGuard`):**
   - Типобезопасный шаблонный интерфейс `VisitDecision evaluate(VertexCandidate candidate)` (с удобным адаптером `VisitGuard.ofPredicate(String name, Predicate<VertexCandidate> predicate)`), а также регистрация именованных компараторов в `VisitGuardRegistry` фетчера.
2. **Через сериализуемый JSON-конфиг (`control-plane -> Redpanda -> fetcher`):**
   - Комбинация декларативных предикатов (`Condition`) **или** пользовательский JS-компаратор `CUSTOM_JS` (`function shouldVisit(candidate) { return ...; }`), исполняемый в песочнице `GraalJS` фетчера с жёстким лимитом `statementLimit` (по умолчанию `10_000` инструкций).

#### Готовые встроенные обёртки (`VisitGuards.*`)

1. **`OriginScopeGuard` (Ограничение выхода за эндпоинты сайта во внешние ресурсы):**
   - `sameOriginAsRoot()` — автоматически извлекает `(scheme, host, effectivePort)` всех `root`-узлов графа и запрещает выход на любые сторонние хосты, схемы или порты;
   - `allowedHosts(Set<String> hosts, boolean allowSubdomains)` — явный белый список доменов (например, `example.com` с `allowSubdomains = true` пропускает `api.example.com`, но блокирует `evil-example.com` и `t.me`);
   - `allowedSchemes(Set<String>)` — по умолчанию только `{"http", "https"}` (автоматический отсев `javascript:`, `mailto:`, `tel:`, `file:`, `data:`);
   - `blockPrivateNetworks(boolean)` — SSRF-фильтр приватных/loopback IP (`127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `169.254.169.254`, `::1`); может отключаться в `dev/test` для локального `mock-target-server`;
   - `validateRedirects(boolean)` *(дефолт `true`, когда `OriginScopeGuard` активен)* — перехват HTTP `3xx` до перехода по `Location`.

2. **`EndpointAddressGuard` (Ограничение по адресам, путям и анти-ловушкам URL):**
   - `allowedPathPrefixes(List<String>)` / `deniedPathPrefixes(List<String>)` (например, разрешить только `/events`, `/api/events`, запретить `/login`, `/logout`, `/cart`, `/admin`);
   - `pathRegex(String allowPattern, String denyPattern)`;
   - `deniedExtensions(Set<String>)` + готовый пресет `VisitGuards.excludeStaticAssets()` (`.png`, `.jpg`, `.jpeg`, `.gif`, `.webp`, `.svg`, `.ico`, `.css`, `.js`, `.woff`, `.woff2`, `.ttf`, `.pdf`, `.zip`, `.mp4`, `.mp3`);
   - `deniedQueryParams(Set<String>)` / `maxQueryParams(int)` / `maxUrlLength(int)` — защита от бесконечных комбинаторных фильтров, сортировок и календарных spider-traps.

3. **`PageCharacteristicsGuard` (Ограничение по характеристикам страницы и ответа):**
   - **До скачивания (по характеристикам ссылки/элемента из `frame_context` / `parentTransitionData`):** фильтрация кандидата произвольным `Condition` (например, `frame.category in ["concert", "standup"]`, `frame.price <= 5000`, `frame.isExternal == false`).
   - **По HTTP-характеристикам самого ответа страницы:** `allowedContentTypes(Set<String>)` (например, `{"text/html", "application/json"}`), `allowedHttpStatuses(Set<Integer>)`, `maxContentBytes(long)` (сброс ответа до отправки в Valkey/Parser, если вместо веб-страницы отдаётся тяжёлый бинарный архив).

---

### 4.2. Классификатор конечных вершин (`TerminalRule` — «глубже опускаться нельзя»)

В отличие от `VisitGuard == SKIP` (который вообще **запрещает посещать** вершину), `TerminalRule` определяет, что вершину **нужно посетить, скачать и распарсить для `visitor.exec`**, но она является **строгим листом графа**: любое дальнейшее углубление из неё блокируется ядром.

Поддерживаются **три уровня определения конечной вершины** (объединяются по `OR`):
1. **Статический / Структурный (`StaticTerminal`):**
   - Узел помечен `terminal: true` в `NodeSpec` (`TraversalGraph.terminalNode(...)`);
   - Либо у узла структурно `outDegree == 0` и не задан `navigator_script`.
2. **Предварительный по адресу / глубине / фрейму (`PreFetchTerminalRule`):**
   - `depth >= bounds.max_depth`;
   - Совпадение адреса с листовым шаблоном (`urlPathRegex`, например `.*/items/\d+$` или `.*/news/\d{4}/\d{2}/.*` в рекурсивном графе, где один узел описывает и разделы, и карточки);
   - Выполнение предиката `Condition` над `frame_context` / `shared_context` (например, `frame.nodeKind == "leaf"`).
3. **Динамический по характеристикам скачанной страницы (`PostParseTerminalRule` / `customJs`):**
   - Вычисляется сразу после получения `ParsedDataEvent` над `transition_data` (например, `transition.page_type == "product_detail"`, `transition.subcategories_count == 0`, `transition.is_sold_out == true`) или пользовательской JS-функцией `function isTerminal(ctx) { ... }`.

**Жёсткая гарантия ядра:** если для задачи сработало хотя бы одно `TerminalRule` (на шаге pre-fetch, post-parse или через `tools.markTerminal()`), `GraphTraversalService` **гарантированно не вычисляет исходящие комбинаторы и отвергает любые дочерние `ENQUEUE`/`FAN_OUT`/`PAGINATE` команды** из этой вершины.

---

### 4.3. Многоуровневая обрезка графа (`GraphPruning`)

| Уровень обрезки | Механизм | Когда срабатывает и какой эффект даёт |
| :--- | :--- | :--- |
| **1. Обрезка поддерева (`PRUNE_SUBTREE`)** | `node.prune_when(Condition)` или `tools.pruneSubtree(reason)` | После парсинга текущей вершины: страница валидна, но её поддерево отсекается (например, в ленте новостей дошли до статей старше `last_seen_ts`). |
| **2. Срез ветвления (`FAN_OUT` Slicing)** | `filter` + `dedupe_by` + `sort_by` + `limit` внутри `FAN_OUT` | До постановки дочерних задач в `stateValkey`: из 200 найденных на странице ссылок отбираются только релевантные `top-K`. |
| **3. Активная обрезка очереди (`PRUNE_FRONTIER`)** | `PRUNE_SIBLINGS`, `PRUNE_NODE(nodeId)`, `COMPLETE_RUN(reason)` | Удаляет из `fsm:queue` уже поставленные, но ещё не запущенные (`WHITE`) задачи: соседние ветки `parent_task_id`, все задачи `nodeId`, либо штатно завершает весь прогон при достижении цели (найден нужный VIP-билет). |
| **4. Бюджетная обрезка (`TraversalBounds`)** | `max_depth`, `max_visits_per_node`, `max_tasks_per_run`, `max_fan_out_per_task` | Глобальные предохранители ядра: отсекают бесконечный рост дерева независимо от ошибок в конфиге или JS-навигаторе. |

---

## 5. Слой 1: Единый язык предикатов, нативные комбинаторы и Java Fluent SDK

### 5.1. Единый язык предикатов (`Condition`)

Используется единообразно во всех комбинаторах, `VisitGuard`, `TerminalRule` и `prune_when`:
- **Источники операндов (dot-path):** `transition.<path>`, `frame.<path>`, `shared.<path>`, `item.<path>` *(внутри `FAN_OUT.filter`)*, `meta.depth`, `meta.url`, `meta.host`, `meta.path`, `meta.httpStatus`, `meta.attempt`.
- **Операторы сравнения:** `eq`, `ne`, `gt`, `gte`, `lt`, `lte`, `in`, `not_in`, `contains`, `starts_with`, `ends_with`, `regex`, `exists`, `not_exists`, `is_empty`, `not_empty`.
- **Логические связки:** `all` (`AND`), `any` (`OR`), `not` (`NOT`).
- **Обратная совместимость со Stage 1:** поля `when_key` и `when_equals` в `transitions` автоматически транслируются в `Condition` с точной семантикой Stage 1.

### 5.2. Состав нативных комбинаторов (Zero-VM)

1. **`NEXT` (`1 -> 1`):**
   - Безусловный или условный (`when: Condition`) переход `from -> to`.
   - Опции: `context_map` (`Map<String, String>` — копирование путей из `transition`/`frame` в дочерний `frame_context`), `set_vars` (`Map<String, Object>` — константные патчи фрейма), `priority`, `allow_revisit`.
2. **`FAN_OUT` (`1 -> N`):**
   - Читает коллекцию из `transition.<items_key>` и порождает дочерние задачи узла `to`, кладя элемент в `frame_context[item_var]` (и опционально индекс в `index_var` или поля объекта через `item_field_map`).
   - Встроенная обрезка: `filter` (`Condition` над `item.*`), `dedupe_by` (путь ключа уникальности внутри батча), `sort_by` + `sort_order` (`ASC | DESC`), `limit` (`<= bounds.max_fan_out_per_task`), `priority` (число или `priority_key` из поля элемента).
3. **`PAGINATE` (`1 -> 1 loop`):**
   - Поддерживает два режима:
     - **`CURSOR`:** копирует `transition.<cursor_key>` в `frame.<target_var>`, пока `has_more` (`Condition` или булев `has_more_key`) истинен, а новый курсор не пуст и отличается от предыдущего;
     - **`PAGE_NUMBER / OFFSET`:** увеличивает `frame.<page_var>` на `step` (дефолт `1`), пока `has_more` истинен и не сработал `stop_when` (`Condition`).
   - Счётчик шагов пагинации хранится изолированно в `frame_context["_page_hop:" + nodeId]` и жёстко ограничен `max_pages` (обязательный параметр, дефолт `10`).
4. **`SEQUENCE` (`A -> B -> C`):**
   - Декларативная цепочка последовательных шагов с автоматическим переносом накопленного `frame_context` и опциональным условием `when` на каждом звене (разворачивается компилятором графа в серию `NEXT`).
5. **`SWITCH` (`1 -> first matching branch`):**
   - Эксклюзивное ветвление `if / else-if / else`: проверяет упорядоченный список веток `(Condition -> targetNode / PRUNE / COMPLETE_RUN)` и активирует **только первую совпавшую** (в отличие от набора независимых `NEXT`, где запускаются все совпавшие рёбра).

> **Архитектурное решение по `JOIN / BARRIER`:** распределённый барьер ожидания завершения произвольного поддерева `FAN_OUT` в Stage 1.5 сознательно **не вводится**, так как агрегация бизнес-данных вынесена во внешний `Executor` ([architecture.md](architecture.md)), а двухфазный порядок обхода внутри прогона («сначала все карточки фазы 1, затем финальный эндпоинт фазы 2») детерминированно решается приоритетами в `FrontierMode.PRIORITY` без блокирующих барьеров в `Valkey`.

### 5.3. Пример Java Fluent SDK (`TraversalGraph`)

```java
Map<String, Object> graphDef = TraversalGraph.bfs()
        .maxConcurrency(8)
        .visitedPolicy(VisitedPolicy.PER_REQUEST)
        .bounds(b -> b.maxDepth(4).maxTasksPerRun(200).maxFanOutPerTask(50))
        // Компараторы посещения: запрет внешних доменов + запрет статики/служебных путей + свой шаблонный фильтр
        .guards(g -> g
                .sameOriginAsRoot()
                .excludeStaticAssets()
                .allowedPathPrefixes("/catalog", "/items", "/api/catalog")
                .deniedPathPrefixes("/catalog/archive")
                .pageCharacteristics(p -> p.allowedContentTypes("text/html", "application/json").maxContentBytes(5_000_000))
                .customJs("function shouldVisit(c) { return !c.resolvedUri.query.includes('print=1'); }")
        )
        // Глобальное правило конечных вершин: карточки товаров — строгие листья графа
        .terminalRule(TerminalRules.anyOf(
                TerminalRules.urlPathRegex(".*/items/\\d+$"),
                TerminalRules.when(Conditions.eq("transition.pageType", "product_detail"))
        ))
        .root("catalog", "https://shop.example/catalog?page={page}", r -> r
                .defaultVars(Map.of("page", 1))
                .pruneWhen(Conditions.eq("transition.allItemsOutdated", true)))
        .terminalNode("product_card", "https://shop.example/items/{productId}", n -> n
                .maxConcurrency(4)
                .eagerSlotRelease(true))
        .paginate("catalog", p -> p
                .pageNumberMode("page", 1)
                .hasMoreKey("hasMore")
                .stopWhen(Conditions.lte("transition.itemsCount", 0))
                .maxPages(10))
        .fanOut("catalog", "product_card", f -> f
                .itemsKey("products")
                .itemVar("product")
                .mapItemField("id", "productId")
                .filter(Conditions.lte("item.price", 10_000))
                .sortBy("item.priorityScore", SortOrder.DESC)
                .limit(20))
        .buildDefinition();
```

---

## 6. Слой 2: Скриптовый навигатор в `GraalJS` (`navigate(ctx, tools)`)

Для нестандартной логики обхода у всего графа (`graph.navigator`) или конкретной вершины (`node.navigator`) задаётся JS-скрипт с функцией `function navigate(ctx, tools)`:
- **Изоляция:** общий `GraalJS Engine` + LRU/bounded кэш `Source`, `allowAllAccess(false)`, `HostAccess.EXPLICIT`, запрет IO/потоков/классов, `statementLimit` (дефолт `50_000`), wall-clock таймаут (дефолт `50ms`).
- **Режим взаимодействия со Слоем 1 (`navigator_mode`):**
  - `REPLACE` *(дефолт)* — на данном узле выполняется только `navigate(ctx, tools)`;
  - `APPEND` — сначала вычисляются декларативные комбинаторы узла, затем команды дополняются выводом `navigate(ctx, tools)`.
- **Хранение скрипта:** inline-строка `script_body` внутри `graph_definition` *(основной режим Stage 1.5; при необходимости крупных скриптов поддерживается `delivery_mode: inline` в `GraphUpdateEvent`)*.

### Входной read-only контекст `ctx`
```javascript
{
  targetId: "ticket-sniper",
  runId: "550e8400-...",
  taskId: "7c9e6679-...",
  parentTaskId: "1b4e28ba-...",
  nodeId: "sector-check",
  url: "https://tickets.example/api/events/101/sectors/A",
  depth: 2,
  attempt: 1,
  frame: { eventId: "101", sectorId: "A" },       // read-only локальный стекфрейм
  shared: { bestPriceFound: 3500 },               // read-only общий контекст прогона
  transitionData: { availableSeats: 2, minPrice: 2900, nextCursor: null },
  stats: { taskCount: 14, nodeVisits: 4, queueSize: 6, inFlightCount: 3 }
}
```

### API конструктора команд `tools.*`

| Метод `tools.*` | Порождаемая `TraversalCommand` | Назначение |
| :--- | :--- | :--- |
| `tools.enqueue(nodeId, framePatch?, options?)` | `EnqueueCommand` | Поставить один дочерний узел (`options`: `{ priority, allowRevisit }`). |
| `tools.fanOut(nodeId, items, itemVar, options?)` | `FanOutCommand` | Поставить пачку дочерних задач по массиву `items` (`options`: `{ limit, priority, allowRevisit }`). |
| `tools.paginate(nodeId, framePatch, maxPages, options?)` | `PaginateCommand` | Безопасный шаг пагинации с проверкой лимита `maxPages` во фрейме. |
| `tools.setShared(key, value)` | `SetSharedCommand` | Записать/обновить переменную в `shared_context` текущего `run_id`. |
| `tools.markTerminal(reason?)` | `MarkTerminalCommand` | Пометить текущую вершину конечным листом (блокирует любые `enqueue`/`fanOut`/`paginate` из неё). |
| `tools.pruneSubtree(reason?)` | `PruneSubtreeCommand` | Явно зафиксировать отсечение поддерева текущей вершины (метрика `pruned_subtree`). |
| `tools.pruneFrontier(filter)` | `PruneFrontierCommand` | Удалить ожидающие задачи из `fsm:queue` (`{ siblingsOnly?: boolean, nodeId?: string, minDepth?: number, reason?: string }`). |
| `tools.completeRun(reason?)` | `CompleteRunCommand` | Штатно завершить прогон раньше времени (цель достигнута), очистив `fsm:queue`. |
| `tools.abortRun(reason)` | `AbortRunCommand` | Аварийно прервать прогон со статусом `ABORTED` и записью причины в метрики/логи. |

**Защита от обхода ограничений:** `GraalJS` никогда не пишет в `Valkey` напрямую. Список `List<TraversalCommand>` после возврата из VM проходит обязательную фильтрацию ядра:
`MarkTerminal / TerminalRule` $\to$ `VisitGuard (OriginScopeGuard, EndpointAddressGuard, PageCharacteristicsGuard)` $\to$ `VisitedPolicy` $\to$ `TraversalBounds`.

---

## 7. Сводная матрица опций и правила `PolicyValidator` / `GraphValidator`

### Новые опции `graph_definition` (Stage 1.5)

| Опция | Допустимые значения | Дефолт (Stage 1 compat) | Где живёт |
| :--- | :--- | :--- | :--- |
| `frontier_mode` | `PRIORITY`, `BFS`, `DFS` | `PRIORITY` | `graph_definition` |
| `visited_policy` | `PER_NODE`, `PER_REQUEST` | `PER_NODE` | `graph_definition` |
| `canonicalize_url` | `true`, `false` | `true` (для `PER_REQUEST`) | `graph_definition` |
| `max_concurrency` | `1 .. 64` | `1` | `graph_definition` (или override в `policy`) |
| `task_timeout_ms` | `500 .. run_timeout_ms` | `run_timeout_ms` | `graph_definition` / `policy` |
| `bounds.max_depth` | `1 .. 64` | `16` | `graph_definition.bounds` |
| `bounds.max_tasks_per_run` | `1 .. 10_000` | `500` | `graph_definition.bounds` |
| `bounds.max_visits_per_node` | `>= 1` (`null` = без лимита) | `null` | `graph_definition.bounds` |
| `bounds.max_fan_out_per_task` | `1 .. 1_000` | `100` | `graph_definition.bounds` |
| `guards` | Список `VisitGuardSpec` | `[]` (без доп. фильтрации) | `graph_definition` и `nodes[*]` |
| `terminal_rules` | Список `TerminalRuleSpec` | `[]` (+ структурный `outDegree == 0`) | `graph_definition` и `nodes[*].terminal` |
| `combinators` | `NEXT`, `FAN_OUT`, `PAGINATE`, `SEQUENCE`, `SWITCH` | Трансляция из `transitions` | `graph_definition` |
| `navigator` | `{ script_body, mode: REPLACE \| APPEND }` | `null` | `graph_definition` и `nodes[*]` |

### Новые правила валидации (`PolicyValidator` + `GraphDefinitionValidator`, Task 7.2)
1. **Запрет выхода из терминальной вершины:** узел с `terminal: true` не может выступать источником `from` ни в одном комбинаторе (`transitions` / `combinators`) и не может содержать `node.navigator` — отклоняется при загрузке графа (`400 Bad Request`) и при `TraversalGraph.buildDefinition()`.
2. **Совместимость `eager_slot_release`:** флаг `eager_slot_release: true` разрешён **только** для узлов с `terminal: true`.
3. **Защита от немой блокировки `PAGINATE` / `FAN_OUT`:** использование `PAGINATE` или `FAN_OUT` при `visited_policy: PER_NODE` без `allow_revisit: true` на целевом переходе отклоняется валидатором (так как вторая страница/карточка была бы мгновенно отброшена раскраской `PER_NODE`).
4. **Границы параллелизма:** `1 <= max_concurrency <= 64`; для каждого узла `node.max_concurrency` обязан лежать в диапазоне `1 .. graph.max_concurrency`.
5. **Корректность `OriginScopeGuard.sameOriginAsRoot`:** если включён `same_origin_as_root: true`, граф обязан содержать хотя бы один `root`-узел с валидным абсолютным `http`/`https` URL без неразрешённых хост-плейсхолдеров.
6. **Ссылочная целостность графа:** все `from` / `to` в `transitions` и `combinators` обязаны ссылаться на существующие `nodes[*].id`, а `PAGINATE.max_pages` обязан быть `>= 1`.
