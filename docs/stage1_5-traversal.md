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

    GT->>Q: Claim up to min(runFreeSlots, nodeFreeSlots) tasks (O(|V|) Lua, no HoL)
    Q-->>GT: TraversalTask(taskId, nodeId, frameContext, depth)
    GT->>VG: Render request & evaluate PRE_FETCH VisitGuard + PreFetchTerminalRule
    alt VisitGuard == SKIP
        VG-->>GT: ZREM fsm:inflight == 1, ReasonCode metric, release slot, claim next
    else VisitGuard == VISIT
        GT->>HTTP: Execute(trace_id = taskId, IP-pinned DNS) + ON_REDIRECT VisitGuard on 3xx
        HTTP-->>GT: ResponseInfo (streaming RESPONSE_HEAD VisitGuard before body buffer)
        alt Known Terminal with eager_slot_release == true
            GT->>PR: cacheValkey + visitor.new-pages (trace_id = taskId)
            GT->>Q: ZREM fsm:inflight == 1, decr visit_inflight (BLACK at 0), free slot
        else Non-terminal (or standard lifecycle)
            GT->>PR: cacheValkey + visitor.new-pages (trace_id = taskId)
            PR-->>GT: visitor.parsed-data (trace_id = taskId, transition_data, always emitted)
            GT->>Q: Correlate (target, run, taskId, nodeId), ZREM fsm:inflight == 1, load task & HDEL
            GT->>VG: Evaluate POST_PARSE guards, PostParseTerminalRule & pruneWhen
            alt Not terminal & not pruned
                GT->>NAV: Evaluate Combinators OR navigate(ctx, tools)
                NAV-->>GT: List<TraversalCommand> (reduced by precedence)
                GT->>VG: Filter child candidates via VisitGuard + VisitedPolicy + TraversalBounds
                GT->>Q: Enqueue surviving child tasks (per-node ZSET + fsm:children) + schedule free slots
            end
        end
    end
```

### Ключевые инварианты конвейера
1. **Строгая корреляция стекфрейма (`trace_id = task_id`):** `NewPageEvent.traceId` и `ParsedDataEvent.traceId` несут `task_id` конкретного `TraversalTask`. При получении `ParsedDataEvent` фетчер выполняет строгую корреляцию по четвёрке `(target_id, active_run_id, task_id = trace_id, node_id)` и атомарно поглощает задачу через `ZREM fsm:inflight:{target_id}:{run_id} taskId == 1`. Поздние или дублированные события (включая штатный `ParsedDataEvent`, пришедший после `eager_slot_release: true`) получают `ZREM == 0` и безопасно игнорируются без повторного декремента `in_flight_count`, `fsm:inflight_nodes` или `fsm:visit_inflight`.
2. **Гарантированное освобождение `GRAY`-слотов:** `parser-service` (`OutputValidatorService`) для успешно обработанных страниц **всегда** публикует `ParsedDataEvent` (даже если `transition` пуст — `transition_data: {}`), а при уходе страницы в `visitor.dlq`, ошибке HTTP/skip или зависании слот освобождается через атомарный `ZREM fsm:inflight == 1` (в том числе фоновым reap по `task_timeout_ms`). Эффективный дефолт таймаута задачи: `task_timeout_ms = min(run_timeout_ms, max(nodeMaxHttpTimeout + 2000, 5000))` (никогда не равен инертно `run_timeout_ms`); для каждого узла требуется `node.timeout_ms <= effectiveTaskTimeoutMs`.
3. **Семантика `eager_slot_release: true`:** освобождение слота выполняется сразу после `ACK` от `cacheValkey` и `visitor.new-pages`. При этом прогон может перейти в статус `COMPLETED` (очередь пуста и `in_flight_count == 0`), пока `parser-service` ещё завершает обработку терминальной страницы; TTL ключа `page:*` в `cacheValkey` полностью независим от жизненного цикла ключей `fsm:*` в `stateValkey`.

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
| `frame_context` | `Map<String, Object>` | Изолированный стекфрейм ветки (наследуется ребёнком как shallow-copy + патч перехода; лимит `<= 32 KB`) |

**Иерархия контекстов при рендеринге (`url`, `headers`, `body_template`):**
`frame_context` (локальный фрейм ветки, `<= 32 KB`) $\succ$ `shared_context` (общий атомарный `Hash` `fsm:shared:{target_id}:{run_id}`, `<= 64 KB`, до `256` ключей) $\succ$ `node.default_vars` (дефолты узла).
- **Шаблоны URL-ссылок vs плейсхолдеры сегментов/query:** для URL-reference шаблонов (например, `{href}`, занимающих весь URL или его префикс) подстановка относительной/абсолютной ссылки выполняется через `parentUri.resolve(...).normalize()` **без** `URLEncoder`-искажения символов `/` и `?`. Плейсхолдеры внутри сегментов пути и значений query-параметров проходят percent-encoding.
- **Безопасность заголовков и контракт HTTP-движка:** при рендеринге `headers` символы `\r` и `\n` (CRLF injection) строго отклоняются. Тело запроса передаётся через `FetchRequest.body` (из `body_template`), а `FetchResponse` возвращает `finalUri` и `redirectedFromUri` для корректного резолвинга относительных ссылок и аудита редиректов.

### 3.2. Расширенная спецификация вершины (`NodeSpec`)

Помимо полей Stage 1 (`id`, `url`, `method`, `headers`, `timeout_ms`, `root`, `interval_ms`, `priority`), вершина поддерживает опциональные поля Stage 1.5:
- `body_template` (`String?`): шаблон тела запроса с подстановкой `{var}` (для `POST`/`PUT` API поиска и пагинации).
- `default_vars` (`Map<String, Object>?`): стартовые значения переменных фрейма (особенно удобно для `root`-узлов, например `{"page": 1}`).
- `unresolved_placeholder_policy`:
  - `EMPTY_STRING` *(дефолт — совместимость со Stage 1, например `?cursor={next_cursor}` на первой странице превращается в `?cursor=`)*;
  - `SKIP_TASK` *(пропустить задачу, если обязательная переменная отсутствует)*;
  - `FAIL_TASK` *(зафиксировать ошибку конфигурации/шаблона)*.
- `timeout_ms`: обязано соблюдать инвариант `node.timeout_ms <= effectiveTaskTimeoutMs` (где дефолт `effectiveTaskTimeoutMs = min(run_timeout_ms, max(nodeMaxHttpTimeout + 2000, 5000))`).
- `terminal` (`boolean`, дефолт `false`): жёсткая статическая пометка конечной вершины (листа графа).
- `eager_slot_release` (`boolean`, дефолт `false`): только для `terminal`-вершин — освобождать `GRAY`-слот (через атомарный `ZREM fsm:inflight == 1`) сразу после `ACK` от `cacheValkey` и `visitor.new-pages`, не дожидаясь ответа `parser-service`; прогон может завершиться (`COMPLETED`), пока `parser-service` дообрабатывает терминальную страницу (`page:*` TTL независим).
- `max_concurrency` (`Integer?`): локальный лимит параллельных запросов конкретно к этому `node_id` (`1 <= node.max_concurrency <= graph.max_concurrency`).
- `max_visits` (`Integer?`): индивидуальный потолок посещений данного `node_id` за прогон (переопределяет глобальный `bounds.max_visits_per_node`).
- `guards` (`List<VisitGuardSpec>?`): локальные компараторы посещения для данного узла (дополняют глобальные `graph.guards` по `AND`).
- `prune_when` (`Condition?`): условие обрезки поддерева данной вершины после парсинга.
- `navigator` (`NavigatorSpec?`): локальный JS-навигатор узла; если задан, **переопределяет** `graph.navigator`.

### 3.3. Дисциплины очереди (`FrontierMode`) и FIFO tie-breaking

Единая реализация поверх партиционированных по узлам `ZSET` (`fsm:queue:{target_id}:{run_id}:{node_id}`) и атомарного `ZPOPMAX`:
- **Формат member-строки для строгого FIFO tie-breaking:** `String.format("%016x:%s", Long.MAX_VALUE - sequenceNo, taskId)` (при монотонном `sequence_no >= 0`). Меньший `sequence_no` даёт лексикографически **больший** фиксированный hex-префикс, поэтому при равном `score` (для любого конечного `double` приоритета) `ZPOPMAX` всегда выбирает более раннюю задачу (строгое FIFO). При извлечении (claim) `taskId` выделяется как подстрока после `:`.
- **`PRIORITY`** *(дефолт Stage 1)*: `score = task.priority` (tie-break через `%016x:` в пользу меньшего `sequence_no`).
- **`BFS`** *(поиск в ширину, FIFO)*: `score = -task.sequence_no` — строгий обход по слоям глубины.
- **`DFS`** *(поиск в глубину, LIFO)*: `score = +task.sequence_no` — стековое погружение в самую свежую дочернюю ветку до листа/обрезки.

### 3.4. Политика посещений и 3-цветная раскраска (`VisitedPolicy`)

Цвета `WHITE -> GRAY -> BLACK` отслеживают in-flight задачи и отсекают циклы/дубликаты. Переход `fsm:colors[visitKey]` из `GRAY` в `BLACK` выполняется **только когда** счётчик активных задач `fsm:visit_inflight[visitKey]` снижается до `0`:
- **`PER_NODE`** *(дефолт Stage 1)*: `visitKey = nodeId`. Повторный заход разрешён только при `allow_revisit: true` на сработавшем переходе. При `PER_NODE + allow_revisit: true` допускается несколько **одновременных** задач для одного `nodeId` (до лимита `node.max_concurrency`); `fsm:visit_inflight[nodeId]` гарантирует, что цвет не сбросится в `BLACK` до завершения последней активной задачи этого узла.
  - Ключ дедупликации в `Response Classifier`: сохраняется формат Stage 1 `dedup:{target_id}:{node_id}`.
- **`PER_REQUEST`**: `reqHash = sha256(method.toUpperCase(Locale.ROOT) + "\0" + canonicalUrl + "\0" + renderedBody)`, `visitKey = nodeId + ":" + reqHash`. Разделитель `\0` исключает коллизии склейки полей.
  - Ключ дедупликации в `Response Classifier`: `dedup:{target_id}:{node_id}:{reqHash}`.
  - Опция `canonicalize_url` (дефолт `true` для `PER_REQUEST`): удаление `#fragment`, приведение схемы и хоста к lower-case, удаление дефолтных портов (`:80` для `http`, `:443` для `https`), нормализация пустого пути к `/`, разрешение `.` и `..` сегментов, лексикографическая сортировка `(key, value)` **пар** query-параметров (с сохранением multi-value ключей) и удаление игнорируемых параметров (`ignored_query_params` с поддержкой glob-суффикса `*`, например `utm_*`, `_ts`), чтобы `/list?b=2&a=1&a=0#top` и `/list?a=0&a=1&b=2` считались одной вершиной.

### 3.5. Параллелизм (`max_concurrency`), жизненный цикл in-flight и ключи `stateValkey`

- Диспетчер `GraphTraversalService` поддерживает до `graph.max_concurrency` (дефолт `1`, диапазон `1..64`) одновременных `GRAY`-задач на прогон на **Virtual Threads** (`Executors.newVirtualThreadPerTaskExecutor()`), с учётом опционального `node.max_concurrency` на конкретный узел.
- **Глобальный бюджет памяти HTTP-ответов:** поверх конкурентных Virtual Thread воркеров действует единый семафор байтового бюджета in-flight HTTP-ответов, предотвращающий OOM при всплеске параллельных скачиваний.
- **Алгоритм claim без Head-of-Line блокировки ($O(|V|)$ в Lua):** очереди партиционированы по узлам `fsm:queue:{target_id}:{run_id}:{node_id}`. Lua-скрипт claim обходит известные `node_id` из `GraphConfig` (**никогда** не использует `KEYS *`), пропуская насыщенные (`inflight_nodes[node] >= nodeMaxConc`), делает peek только top-1 элемента (`ZREVRANGE key 0 0 WITHSCORES`) без декодирования `fsm:tasks` JSON в Lua, выбирает глобального победителя по `(score DESC, member DESC)`, извлекает его через `ZPOPMAX` в $O(\log N)$, выделяет `taskId` после `:`, читает `visitKey` из лёгкого не-JSON sidecar-хэша `fsm:task_visit_keys:{target_id}:{run_id}` (без декодирования `fsm:tasks` JSON даже под `PER_REQUEST`), добавляет `(taskId -> deadlineEpochMs)` в `fsm:inflight`, инкрементирует `in_flight_count`, `fsm:inflight_nodes[node]` и `fsm:visit_inflight[visitKey]`.
- **Атомарный гейт освобождения слотов (`ZREM == 1`):** любой переход/освобождение слота — нормальное завершение по `ParsedDataEvent`, `eager_slot_release: true`, reap по `task_timeout_ms`, ошибка HTTP, `PRE_FETCH` skip или `RESPONSE_HEAD` abort — выполняется только после успешного `ZREM fsm:inflight:{target_id}:{run_id} taskId == 1`. Lua-скрипт освобождения/reap читает `visitKey` из `fsm:task_visit_keys:{target_id}:{run_id}` (без декодирования `fsm:tasks` JSON), декрементирует `fsm:visit_inflight[visitKey]` и удаляет запись (`HDEL`) из `fsm:task_visit_keys` и `fsm:tasks`. Повторный или поздний `ParsedDataEvent` видит `0` и не делает двойной декремент. При `PRE_FETCH` `VisitGuard == SKIP` счётчик `fsm:visit_inflight[visitKey]` чисто декрементируется обратно до `0` (не переводя ключ в заблокированный `BLACK` и не блокируя соседние `PER_NODE` задачи с другим `frame_context`).
- **Аварийное прерывание (`ABORT_RUN`):** немедленно отменяет/отбрасывает результаты ещё выполняющихся HTTP-запросов **до** записи в `cacheValkey` и публикации в `visitor.new-pages`.
- **Индексированный `PRUNE_FRONTIER`:** использует индекс `fsm:children:{target_id}:{run_id}:{parentTaskId}` и партиционированные очереди `fsm:queue:{target_id}:{run_id}:{node_id}` (по известным `node_id` из `GraphConfig`, без `KEYS *`). Операция атомарна, **никогда** не затрагивает активные `GRAY`-задачи в `fsm:inflight`, удаляет обрезанные задачи из `fsm:tasks` и `fsm:task_visit_keys` (`HDEL`) и в конце вызывает проверку `completeIfIdle`.
- Прогон переходит в `COMPLETED`, когда все очереди `fsm:queue:{target_id}:{run_id}:{node_id}` (по известным `node_id` из `GraphConfig`, без `KEYS *`) пусты **и** количество активных `GRAY`-задач (`in_flight_count` / `ZCARD fsm:inflight`) равно `0` (либо вызвана команда `COMPLETE_RUN`).
- **Схема ключей и гигиена TTL в `stateValkey` (`256mb noeviction`):**
  - Для предотвращения OOM при политике `noeviction` **каждый** ключ имеет явный TTL. Завершённые/пропущенные/обрезанные задачи немедленно удаляются через `HDEL` из `fsm:tasks` и `fsm:task_visit_keys`. При `COMPLETE_RUN`, `ABORT_RUN` и при timeout-supersede старого `run_id` новым запуском рабочие ключи прогона получают `UNLINK` (либо короткий post-completion TTL `60s` для статуса/диагностики).

| Ключ `stateValkey` | Тип и формат | TTL / очистка |
| :--- | :--- | :--- |
| `fsm:{target_id}` | `Hash`: `run_id`, `status` (`IN_PROGRESS \| COMPLETED \| ABORTED`), `seq_counter`, `task_count`, `in_flight_count`, `last_transition_at`, `timeout_at` *(legacy Stage 1: `context_json` читается только как fallback при отсутствии `fsm:shared:*`)* | `max(run_timeout_ms * 2, 1h)`; после `COMPLETE_RUN`/`ABORT_RUN` → `60s` |
| `fsm:shared:{target_id}:{run_id}` | `Hash`: `key -> jsonValue` (атомарный `HSET`, устраняет lost updates от Java RMW; лимит `<= 64 KB`, `<= 256` ключей) | `run_timeout_ms + 300s`; на завершении/аборте/supersede → `UNLINK` (или `60s`) |
| `fsm:tasks:{target_id}:{run_id}` | `Hash`: `taskId -> TraversalTask (JSON)` | `run_timeout_ms + 300s`; немедленный `HDEL` при completion/skip/prune/reap; на завершении/аборте/supersede → `UNLINK` |
| `fsm:task_visit_keys:{target_id}:{run_id}` | `Hash`: `taskId -> visitKey` (лёгкий не-JSON sidecar для Lua claim/release/reap под `PER_REQUEST`) | `run_timeout_ms + 300s`; немедленный `HDEL` при completion/skip/prune/reap; на завершении/аборте/supersede → `UNLINK` (или `60s`) |
| `fsm:colors:{target_id}:{run_id}` | `Hash`: `visitKey -> WHITE \| GRAY \| BLACK` | `run_timeout_ms + 300s`; на завершении/аборте/supersede → `UNLINK` (или `60s`) |
| `fsm:visits:{target_id}:{run_id}` | `Hash`: `nodeId -> integer count` (для `max_visits_per_node` и `ctx.stats`) | `run_timeout_ms + 300s`; на завершении/аборте/supersede → `UNLINK` (или `60s`) |
| `fsm:queue:{target_id}:{run_id}:{node_id}` | `ZSET`: member = `%016x:%s` (`Long.MAX_VALUE - sequenceNo`, `taskId`), score = priority / BFS / DFS | `run_timeout_ms + 300s`; на завершении/аборте/supersede → `UNLINK` |
| `fsm:inflight:{target_id}:{run_id}` | `ZSET`: member = `taskId`, score = `deadlineEpochMs` | `run_timeout_ms + 300s`; на завершении/аборте/supersede → `UNLINK` |
| `fsm:inflight_nodes:{target_id}:{run_id}` | `Hash`: `nodeId -> int` (активные слоты на узел) | `run_timeout_ms + 300s`; на завершении/аборте/supersede → `UNLINK` |
| `fsm:visit_inflight:{target_id}:{run_id}` | `Hash`: `visitKey -> int` (refcount для `GRAY -> BLACK`) | `run_timeout_ms + 300s`; на завершении/аборте/supersede → `UNLINK` |
| `fsm:children:{target_id}:{run_id}:{parentTaskId}` | `Set`: `taskId` дочерних задач (индекс для `PRUNE_FRONTIER` / `siblingsOnly`) | `run_timeout_ms + 300s`; при опустошении / завершении / аборте / supersede → `UNLINK` |

---

## 4. Охранный контур графа: `VisitGuard`, `TerminalRule` и `GraphPruning`

### 4.1. Шаблонный компаратор посещения (`VisitGuard` — «посещать вершину или нет»)

`VisitGuard` определяет, допустимо ли посещать кандидата `VertexCandidate`. Дерево правил AST **строго разбивается по стадиям** (`PRE_FETCH`, `ON_REDIRECT`, `RESPONSE_HEAD`, `POST_PARSE`) — правила, ссылающиеся на `transition.*` или `responseMeta`, **никогда** не вычисляются на более ранней стадии (в том числе внутри `VisitGuardSpec.Not`), чтобы отсутствующие поля не инвертировались в ложный `SKIP`/`VISIT`:
1. **`PRE_FETCH` (Pre-Enqueue / Pre-Fetch):** после рендеринга `resolvedUri` и сборки `frame_context` до отправки HTTP-запроса (`OriginScope`, `EndpointAddress`, `PageCharacteristics.when` без `transition.*`/`responseMeta`, `CustomJs`).
2. **`ON_REDIRECT` (внутри HTTP Engine):** HTTP-движок делегирует проверку каждого `301/302/303/307/308` редиректа с заголовком `Location` в `VisitGuard` (`OriginScopeGuard` + `EndpointAddressGuard`) до следования по редиректу. На `301`/`302`/`303` при same-origin выполняется конвертация метода `POST` $\to$ `GET` (со сбросом тела). При смене origin (`scheme`, `host`, `effectivePort`) заголовки `Authorization`, `Cookie`, `Proxy-Authorization`, а также тела `POST`/`PUT`/`DELETE`/`PATCH` **автоматически удаляются/сбрасываются**.
3. **`RESPONSE_HEAD` (потоковая стадия `ResponseInfo` до буферизации тела):** проверка HTTP-характеристик ответа (`httpStatus`, `contentType`, `contentLength`) **до** буферизации тела, записи в `cacheValkey` и отправки в `parser-service`; при отказе поток ответа немедленно прерывается.
4. **`POST_PARSE` (после `ParsedDataEvent`):** проверка правил, ссылающихся на `transition.*` (совместно с `PostParseTerminalRule` и `prune_when`).

#### Модель входа (`VertexCandidate`) и выхода (`VisitDecision`)
- **`VertexCandidate`:** `{ targetId, runId, nodeId, parentNodeId, depth, method, resolvedUri, headers, frameContext, sharedContext, parentTransitionData, responseMeta? (httpStatus, contentType, contentLength, redirectedFromUri) }`. Внутри `CUSTOM_JS` `candidate.resolvedUri` передаётся как простой read-only JS-объект `{ raw, scheme, host, port, path, extension, query: "", queryParams }`, где `query` **всегда** `""` при отсутствии строки запроса (никогда `null`).
- **`VisitDecision`:**
  - `VISIT` — разрешить посещение;
  - `SKIP(reasonCode)` — пропустить только данную вершину (запрос не выполняется, инкрементируется метрика `visitor_traversal_guard_skipped_total{target, node, guard, reason}`);
  - `ABORT_RUN(reasonCode)` — аварийно прервать весь прогон при критическом нарушении политики безопасности.
- **Ограниченная кардинальность метрик (`ReasonCode`):** label `reason` в `visitor_traversal_guard_skipped_total`, метриках pruning и abort использует строго ограниченный enum `ReasonCode` (произвольный текст причины пишется только в структурированные логи).

#### Как разработчик задаёт собственный компаратор (Шаблонный контракт)
Поддерживаются **два эквивалентных способа расширения** + логические связки `allOf` (`AND`), `anyOf` (`OR`), `not` (`NOT`):
1. **В Java SDK / Embedded-режиме (`@FunctionalInterface VisitComparator` / `VisitGuard`):**
   - Типобезопасный шаблонный интерфейс `VisitDecision evaluate(VertexCandidate candidate)` (с удобным адаптером `VisitGuard.ofPredicate(String name, Predicate<VertexCandidate> predicate)`), а также регистрация именованных компараторов в `VisitGuardRegistry` фетчера.
2. **Через сериализуемый JSON-конфиг (`control-plane -> Redpanda -> fetcher`):**
   - Комбинация декларативных предикатов (`Condition`) **или** пользовательский JS-компаратор `CUSTOM_JS` (`function shouldVisit(candidate) { return ...; }`), исполняемый в песочнице `GraalJS` фетчера с `statementLimit` (дефолт `10_000` инструкций), `script_body <= 64 KB`, рекурсивным deep-freeze `candidate` и переиспользованием одного `Context` на весь батч `FAN_OUT`.

#### Готовые встроенные обёртки (`VisitGuards.*`)

1. **`OriginScopeGuard` (Ограничение выхода за эндпоинты сайта во внешние ресурсы):**
   - **Ненегируемость SSRF:** `OriginScope` **строго запрещено** оборачивать в `VisitGuardSpec.Not`. Срабатывание проверки приватных/запрещённых сетей всегда ненегируемо и порождает `ABORT_RUN(ReasonCode)`.
   - `sameOriginAsRoot()` — автоматически извлекает `(scheme, host, effectivePort)` всех `root`-узлов графа и запрещает выход на любые сторонние хосты, схемы или порты;
   - `allowedHosts(Set<String> hosts, boolean allowSubdomains)` — явный белый список доменов (например, `example.com` с `allowSubdomains = true` пропускает `api.example.com`, но блокирует `evil-example.com` и `t.me`);
   - `allowedSchemes(Set<String>)` — по умолчанию только `{"http", "https"}` (автоматический отсев `javascript:`, `mailto:`, `tel:`, `file:`, `data:`);
   - `blockPrivateNetworks(boolean)` — SSRF-фильтр с **connect-time DNS/IP pinning** (подключаемый `DnsResolver` / connect hook в HTTP-движке `fetcher-service`, Фаза 8) против DNS rebinding; DNS-резолвинг выполняется строго на рабочих **Virtual Threads** HTTP-движка (вне потока Kafka consumer). Отклоняются `userinfo` (`user:pass@host`) и неканонические числовые IP-нотации (octal/hex/int). Полный IANA blocklist:
     - **IPv4:** `0.0.0.0/8`, `10.0.0.0/8`, `100.64.0.0/10`, `127.0.0.0/8`, `169.254.0.0/16`, `172.16.0.0/12`, `192.168.0.0/16`, `198.18.0.0/15`, `224.0.0.0/4`, `240.0.0.0/4`;
     - **IPv6:** `::`, `::1`, `fc00::/7`, `fe80::/10`, `ff00::/8`, `::ffff:0:0/96`, `64:ff9b::/96`;
     *(может отключаться в `dev/test` для локального `mock-target-server`)*.
   - `validateRedirects(boolean)` *(дефолт `true`, когда `OriginScopeGuard` активен)* — перехват HTTP `3xx` до перехода по `Location` с делегированием в `VisitGuard` (`OriginScopeGuard` + `EndpointAddressGuard`).

2. **`EndpointAddressGuard` (Ограничение по адресам, путям и анти-ловушкам URL):**
   - `allowedPathPrefixes(List<String>)` / `deniedPathPrefixes(List<String>)` (например, разрешить только `/events`, `/api/events`, запретить `/login`, `/logout`, `/cart`, `/admin`);
   - `pathRegex(String allowPattern, String denyPattern)` *(выполняется через `RE2/J` для защиты от ReDoS)*;
   - `deniedExtensions(Set<String>)` + готовый пресет `VisitGuards.excludeStaticAssets()` (`.png`, `.jpg`, `.jpeg`, `.gif`, `.webp`, `.svg`, `.ico`, `.css`, `.js`, `.woff`, `.woff2`, `.ttf`, `.pdf`, `.zip`, `.mp4`, `.mp3`);
   - `deniedQueryParams(Set<String>)` / `maxQueryParams(int)` / `maxUrlLength(int)` — защита от бесконечных комбинаторных фильтров, сортировок и календарных spider-traps.

3. **`PageCharacteristicsGuard` (Ограничение по характеристикам страницы и ответа):**
   - **До скачивания (по характеристикам ссылки/элемента из `frame_context` / `parentTransitionData`):** фильтрация кандидата произвольным `Condition` (например, `frame.category in ["concert", "standup"]`, `frame.price <= 5000`, `frame.isExternal == false`).
   - **По HTTP-характеристикам ответа (`RESPONSE_HEAD` / потоковый `ResponseInfo` до буферизации тела):**
     - `allowedContentTypes(Set<String>)` (например, `{"text/html", "application/json"}`) — сравнение выполняется по media-type, нормализованному **до `;`** и в lower-case (`text/html; charset=utf-8` $\to$ `text/html`);
     - `allowedHttpStatuses(Set<Integer>)` — имеет **приоритет** над стандартным `ResponseClassifier` (статус из `allowedHttpStatuses` пропускается даже если он не `2xx`, а статус вне заданного списка отклоняется `SKIP` до буферизации тела и записи в `cacheValkey`);
     - `maxContentBytes(long)` — немедленный сброс потока ответа до отправки в Valkey/Parser, если вместо веб-страницы отдаётся тяжёлый бинарный архив.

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

> **Отличие `terminal: true` от `SWITCH(COMPLETE_RUN)`:** узел с `terminal: true` не может быть источником `from` ни в одном комбинаторе и не может иметь `node.navigator`. Если требуется динамически завершить весь прогон при достижении цели (например, «найден VIP-билет»), используйте `SWITCH(COMPLETE_RUN)` (или `PRUNE_SUBTREE`) на **нетерминальном** листовом узле (где `terminal: false`).

---

### 4.3. Многоуровневая обрезка графа (`GraphPruning`)

| Уровень обрезки | Механизм | Когда срабатывает и какой эффект даёт |
| :--- | :--- | :--- |
| **1. Обрезка поддерева (`PRUNE_SUBTREE`)** | `node.prune_when(Condition)` или `tools.pruneSubtree(reason)` | После парсинга текущей вершины: страница валидна, но её поддерево отсекается (например, в ленте новостей дошли до статей старше `last_seen_ts`). |
| **2. Срез ветвления (`FAN_OUT` Slicing)** | `filter` -> `dedupe_by` -> `sort_by` -> `limit` внутри `FAN_OUT` | До постановки дочерних задач в `stateValkey`: из 200 найденных на странице ссылок отбираются только релевантные `top-K`. |
| **3. Активная обрезка очереди (`PRUNE_FRONTIER`)** | `PRUNE_SIBLINGS`, `PRUNE_NODE(nodeId)`, `COMPLETE_RUN(reason)` | Через индекс `fsm:children:{target_id}:{run_id}:{parentTaskId}` и per-node очереди атомарно удаляет ожидающие (`WHITE`) задачи, **никогда** не трогая `GRAY` в `fsm:inflight`, чистит `fsm:tasks` (`HDEL`) и вызывает `completeIfIdle`. В `PruneFrontierCommand` обязателен хотя бы один фильтр (`siblingsOnly \|\| nodeId != null \|\| minDepth != null`). |
| **4. Бюджетная обрезка (`TraversalBounds`)** | `max_depth`, `max_visits_per_node`, `max_tasks_per_run`, `max_fan_out_per_task` | Глобальные предохранители ядра: отсекают бесконечный рост дерева независимо от ошибок в конфиге или JS-навигаторе. |

Во всех метриках pruning и abort в качестве label `reason` используется строго ограниченный enum `ReasonCode` (свободный текст пишется только в логи).

---

## 5. Слой 1: Единый язык предикатов, нативные комбинаторы и Java Fluent SDK

### 5.1. Единый язык предикатов (`Condition`)

Используется единообразно во всех комбинаторах, `VisitGuard`, `TerminalRule` и `prune_when`:
- **Источники операндов (dot-path):** `transition.<path>`, `frame.<path>`, `shared.<path>`, `item.<path>` *(внутри `FAN_OUT.filter`)*, `meta.depth`, `meta.url`, `meta.host`, `meta.path`, `meta.httpStatus`, `meta.attempt`.
- **Операторы сравнения:** `eq`, `ne`, `gt`, `gte`, `lt`, `lte`, `in`, `not_in`, `contains`, `starts_with`, `ends_with`, `regex`, `exists`, `not_exists`, `is_empty`, `not_empty`.
- **Логические связки:** `all` (`AND`), `any` (`OR`), `not` (`NOT`).
- **Обратная совместимость со Stage 1:** поля `when_key` и `when_equals` в legacy `transitions` автоматически транслируются в `Condition` с сохранением Stage 1 семантики (автоматическая пропагация `transition_data` в дочерний контекст и проверка `when_equals` по truthiness / string-coerced правилам Stage 1).

### 5.2. Состав нативных комбинаторов (Zero-VM)

1. **`NEXT` (`1 -> 1`):**
   - Безусловный или условный (`when: Condition`) переход `from -> to`.
   - Опции: `context_map` (единый wire-формат **`{targetVar -> sourcePath}`** для копирования путей из `transition`/`frame` в дочерний `frame_context`), `set_vars` (`Map<String, Object>` — константные патчи фрейма), `priority`, `allow_revisit`.
2. **`FAN_OUT` (`1 -> N`):**
   - Читает коллекцию из `transition.<items_key>` и порождает дочерние задачи узла `to`, кладя элемент в `frame_context[item_var]` (и опционально индекс в `index_var` или поля объекта через `item_field_map` в едином wire-формате **`{targetVar -> sourceField}`**).
   - Единый строгий порядок конвейера обрезки: **`filter -> dedupe_by -> sort_by -> limit`** (`filter` — `Condition` над `item.*`; `dedupe_by` — путь ключа уникальности внутри батча; `sort_by` + `sort_order: ASC | DESC`; `limit <= bounds.max_fan_out_per_task`), а также `priority` (число или `priority_key` из поля элемента).
3. **`PAGINATE` (`1 -> 1 loop`):**
   - Поддерживает два режима:
     - **`CURSOR`:** копирует `transition.<cursor_key>` в `frame.<target_var>`, пока `has_more` (`Condition` или булев `has_more_key`) истинен, а новый курсор не пуст и отличается от предыдущего;
     - **`PAGE_NUMBER / OFFSET`:** увеличивает `frame.<page_var>` на `step` (дефолт `1`), пока `has_more` истинен и не сработал `stop_when` (`Condition`).
   - Счётчик шагов пагинации хранится изолированно в `frame_context["_page_hop:" + nodeId]` и жёстко ограничен **`max_pages`** — это **общее число скачанных страниц, включая начальную** (обязательный параметр `>= 1`, дефолт `10`).
4. **`SEQUENCE` (`A -> B -> C`):**
   - Декларативная цепочка последовательных шагов с автоматическим переносом накопленного `frame_context` и опциональным условием `when` на каждом переходе (разворачивается компилятором графа в серию `NEXT`). Первый элемент **`steps[0]`** задаёт стартовый узел и **запрещает** edge-only поля (`when`, `context_map`, `set_vars`, `priority`, `allow_revisit`).
5. **`SWITCH` (`1 -> first matching branch`):**
   - Эксклюзивное ветвление `if / else-if / else`: проверяет упорядоченный список веток `(Condition -> targetNode / PRUNE_SUBTREE / COMPLETE_RUN)` и активирует **только первую совпавшую** (в отличие от набора независимых `NEXT`, где запускаются все совпавшие рёбра). Для веток `COMPLETE_RUN`/`PRUNE_SUBTREE` исходный узел должен быть нетерминальным (`terminal: false`).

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

Для нестандартной логики обхода у всего графа (`graph.navigator`) или конкретной вершины (`node.navigator`, **переопределяет** `graph.navigator`) задаётся JS-скрипт с функцией `function navigate(ctx, tools)`:
- **Изоляция, память и песочница:**
  - Контейнер `fetcher-service` требует `mem_limit >= 768m` (Фаза 9).
  - **Ленивая инициализация** общего `GraalJS Engine` — создаётся только когда хотя бы один зарегистрированный граф содержит `navigator` или `custom_js` guard/terminal rule.
  - LRU/bounded кэш `Source`, `allowAllAccess(false)`, `HostAccess.EXPLICIT`, запрет IO/потоков/классов, `script_body <= 64 KB`, `statementLimit` (дефолт `50_000`), wall-clock таймаут (дефолт `50ms`).
  - Рекурсивный **deep-freeze** объектов `ctx` и `candidate` (с plain JS `candidate.resolvedUri`, где `query` всегда `""`, никогда `null`).
  - Для `CUSTOM_JS` guards в рамках одного `FAN_OUT` батча **переиспользуется один `Context`**.
  - Внутри `tools.*` действует `ConversionBudget` и жёсткий лимит числа команд (`<= 256` команд за один вызов `navigate(ctx, tools)`).
- **Режим взаимодействия со Слоем 1 (`navigator_mode`) и порядок редукции:**
  - `REPLACE` *(дефолт)* — на данном узле выполняется только `navigate(ctx, tools)`;
  - `APPEND` — сначала вычисляются декларативные комбинаторы узла, затем команды дополняются выводом `navigate(ctx, tools)`. Единый приоритетный порядок редукции команд:
    **`AbortRun > CompleteRun > MarkTerminal / PruneSubtree > PruneFrontier > Enqueue / FanOut / Paginate`** *(изменения `SetShared` применяются атомарно до финального шага, кроме случая `AbortRun`)*.
- **Передача и хранение скрипта:** `GraphUpdateEvent` передаёт inline-строку `script_body` напрямую внутри `graph_definition` *(поля `delivery_mode` в контракте `GraphUpdateEvent` нет)*.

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
| `tools.setShared(key, value)` | `SetSharedCommand` | Атомарно записать/обновить переменную в `fsm:shared:{target_id}:{run_id}` (`HSET`, лимит `<= 64 KB` / `256` ключей). |
| `tools.markTerminal(reason?)` | `MarkTerminalCommand` | Пометить текущую вершину конечным листом (блокирует любые `enqueue`/`fanOut`/`paginate` из неё). |
| `tools.pruneSubtree(reason?)` | `PruneSubtreeCommand` | Явно зафиксировать отсечение поддерева текущей вершины (метрика `pruned_subtree`). |
| `tools.pruneFrontier(filter)` | `PruneFrontierCommand` | Удалить ожидающие (`WHITE`) задачи из per-node очередей (`{ siblingsOnly?: boolean, nodeId?: string, minDepth?: number, reason?: string }`; обязателен хотя бы один фильтр `siblingsOnly \|\| nodeId != null \|\| minDepth != null`). |
| `tools.completeRun(reason?)` | `CompleteRunCommand` | Штатно завершить прогон раньше времени (цель достигнута), очистив все `fsm:queue:{target_id}:{run_id}:{node_id}` (`UNLINK` по известным `node_id` из `GraphConfig`). |
| `tools.abortRun(reason)` | `AbortRunCommand` | Аварийно прервать прогон со статусом `ABORTED`, отбросить результаты in-flight HTTP-запросов до `cacheValkey` и записать `ReasonCode` в метрики/логи. |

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
| `max_concurrency` | `1 .. 64` | `1` | `graph_definition` (`policy` **переопределяет** `graph_definition`) |
| `task_timeout_ms` | `500 .. run_timeout_ms` | `min(run_timeout_ms, max(nodeMaxHttpTimeout + 2000, 5000))` | `graph_definition` (`policy` **переопределяет** `graph_definition`) |
| `bounds.max_depth` | `1 .. 64` | `16` | `graph_definition.bounds` |
| `bounds.max_tasks_per_run` | `1 .. 10_000` | `500` | `graph_definition.bounds` |
| `bounds.max_visits_per_node` | `>= 1` (`null` = без лимита) | `null` | `graph_definition.bounds` |
| `bounds.max_fan_out_per_task` | `1 .. 1_000` | `100` | `graph_definition.bounds` |
| `guards` | Список `VisitGuardSpec` | `[]` (без доп. фильтрации) | `graph_definition` и `nodes[*]` |
| `terminal_rules` | Список `TerminalRuleSpec` | `[]` (+ структурный `outDegree == 0`) | `graph_definition` и `nodes[*].terminal` |
| `combinators` | `NEXT`, `FAN_OUT`, `PAGINATE`, `SEQUENCE`, `SWITCH` | Трансляция из `transitions` | `graph_definition` |
| `navigator` | `{ script_body (<= 64 KB), mode: REPLACE \| APPEND }` | `null` | `graph_definition` и `nodes[*]` (`node.navigator` переопределяет `graph.navigator`) |

> **Приоритет операционных лимитов:** для операционных троттлов (`max_concurrency` и `task_timeout_ms`) значение в **`policy` всегда переопределяет** значение в `graph_definition`.

### Новые правила валидации (`PolicyValidator` + `GraphDefinitionValidator`, Task 7.2)
1. **Запрет выхода из терминальной вершины:** узел с `terminal: true` не может выступать источником `from` ни в одном комбинаторе (`transitions` / `combinators`) и не может содержать `node.navigator` — отклоняется при загрузке графа (`400 Bad Request`) и при `TraversalGraph.buildDefinition()`. Для динамического `COMPLETE_RUN`/`PRUNE_SUBTREE` используется `SWITCH` на нетерминальном узле.
2. **Совместимость `eager_slot_release`:** флаг `eager_slot_release: true` разрешён **только** для узлов с `terminal: true`.
3. **Защита от немой блокировки `PAGINATE` / `FAN_OUT`:** использование `PAGINATE` или `FAN_OUT` при `visited_policy: PER_NODE` без `allow_revisit: true` на целевом переходе отклоняется валидатором (так как вторая страница/карточка была бы мгновенно отброшена раскраской `PER_NODE`).
4. **Границы параллелизма и таймаутов:** `1 <= max_concurrency <= 64`; для каждого узла `1 <= node.max_concurrency <= graph.max_concurrency` и `node.timeout_ms <= effectiveTaskTimeoutMs`.
5. **Корректность и ненегируемость `OriginScopeGuard`:** если включён `same_origin_as_root: true`, граф обязан содержать хотя бы один `root`-узел с валидным абсолютным `http`/`https` URL без неразрешённых хост-плейсхолдеров. Оборачивание `OriginScope` в `VisitGuardSpec.Not` строго запрещено; `userinfo` и неканонические числовые IP-нотации (octal/hex/int) отклоняются.
6. **Ссылочная целостность, формат маппингов и лимиты команд/скриптов:** все `from` / `to` обязаны ссылаться на существующие `nodes[*].id`; `PAGINATE.max_pages >= 1` (включая начальную страницу); `SEQUENCE.steps[0]` не содержит edge-only полей; `context_map` и `item_field_map` используют формат `{targetVar -> sourcePath/sourceField}`; `PruneFrontierCommand` требует `siblingsOnly || nodeId != null || minDepth != null`; `script_body <= 64 KB`; `frame_context <= 32 KB`, `shared_context <= 64 KB` (`<= 256` ключей).
