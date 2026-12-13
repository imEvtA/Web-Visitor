# Технологическая карта (Tech Mapping)

Подробное распределение технологий из [tech-stack.md](tech-stack.md) по модулям и компонентам архитектуры из [architecture.md](architecture.md).

---

## 1. Модуль `control-plane-service` (Control Plane)

*Отвечает за конфигурацию, версионирование стратегий, валидацию политик, сессии и разведку.*

| Компонент | Технологии | Как используется |
| :--- | :--- | :--- |
| **Target Registry & Policy Validator** | **Java 25**, **Spring Boot**, **PostgreSQL (`JSONB`)** | Хранение `Target`, динамических `output_schema` и `policy` в `JSONB`; валидация несовместимых комбинаций опций перед сохранением. |
| **Strategy Manager (Catalog)** | **Spring Boot**, **PostgreSQL**, **Redpanda** | Хранение и версионирование JS-скриптов (`testing` / `active` / `broken` / `archived`). При смене `active`-версии публикует событие обновления в Redpanda для сброса локальных кэшей в `Parser`. |
| **Endpoint Discovery & Graph Builder** *(Stage 2)* | **Playwright**, **Spring AI**, **PostgreSQL (`JSONB`)** | `Playwright` открывает стартовые URL (Scoped Discovery) и перехватывает реальные XHR/Fetch запросы; `Spring AI` помогает выделить целевые эндпоинты и собрать граф обхода `(Н)ДКА`; граф сохраняется в PostgreSQL. |
| **Auth & Session Manager** *(Stage 2)* | **Spring Boot**, **PostgreSQL**, **Valkey** | Зашифрованное хранение секретов в PostgreSQL; хранение активных кук/JWT в `Valkey` с фоновым обновлением по расписанию (Virtual Threads). |
| **Anti-Bot / WAF Manager** *(Stage 2)* | **Spring Boot**, **PostgreSQL** | Хранение сетевых профилей (прокси-пулы, заголовки, правила эскалации) для `Fetcher`. |
| **Metrics Configurator** | **Spring Boot**, **PostgreSQL**, **Micrometer** | Хранение порогов качества под каждый `Target` (полнота полей, допустимый % ошибок). |

---

## 2. Модуль `fetcher-service` (Data Plane — Сборщик)

*Отвечает за обход графа эндпоинтов, сетевые запросы, лимиты, фильтрацию и сохранение сырых ответов.*

| Компонент | Технологии | Как используется |
| :--- | :--- | :--- |
| **Graph Traversal Service** | **Java 25 (Virtual Threads)**, **Spring Boot**, **Redpanda**, **Valkey** | Хранит состояние автомата `(Н)ДКА` в `Valkey` (или in-memory с чекпоинтами); читает `topic: parsed-data` из **Redpanda** для вычисления предикатов переходов; управляет таймерами стартовых узлов и таймаут-переходами. |
| **Dynamic Rate Limiter** *(Stage 2)* | **Valkey** (Lua-скрипты / атомарные операции) | Распределённый **per-domain** лимитер по алгоритму AIMD. Общее состояние для всех инстансов `fetcher-service`. |
| **HTTP / Network Engine** | **Java 25 (`java.net.http.HttpClient` + Virtual Threads)**, **Valkey** | Высокопроизводительные лёгкие HTTP-запросы без браузера. Подтягивает сессии из `Valkey` и сетевые профили. *(При необходимости жёсткого TLS-фингерпринтинга легко выносится в отдельный sidecar).* |
| **Response Classifier** | **Java 25**, **Valkey**, **Redpanda**, **Micrometer** | Классифицирует ответы (`VALID`, `BLOCKED`, `TRANSIENT_ERROR`). Опционально сверяет хэш контента в `Valkey` (дедупликация). Пишет сырой ответ в `Valkey` (Write-Once, короткий TTL) и после `ACK` публикует ключ в `topic: new-pages` (**Redpanda**). |
| **JS Renderer Service** *(Stage 3)* | **Playwright** (выделенный пул/сервис) | Используется **только** для узлов графа с `requires_js: true` (SPA, клиентский рендер). Изолирован от горячего HTTP-пути. |
| **WAF / Anti-Bot Bypass** *(Stage 2)* | **Playwright** *(+ опциональный TLS sidecar)* | Обрабатывает эскалированные `BLOCKED / CHALLENGE` запросы (Cloudflare, JS-челленджи), обновляет валидные куки в `Valkey`. |

---

## 3. Модуль `parser-service` (Data Plane — Парсинг и валидация)

*Отвечает за исполнение стратегий в изолированной VM, валидацию качества и запуск самовосстановления.*

| Компонент | Технологии | Как используется |
| :--- | :--- | :--- |
| **Parser Orchestrator** | **Java 25 (Virtual Threads)**, **Spring Boot**, **Redpanda**, **Valkey** | Читает `topic: new-pages` (**Redpanda**), забирает сырой контент из `Valkey` (строго Read-Only). Держит локальный кэш активных стратегий (обновляется по событиям из Redpanda). |
| **Isolated Script VM Runner** | **GraalJS** (GraalVM Polyglot) | Выполняет JS-стратегии (DOM/JSON/RegExp) в жёсткой песочнице без доступа к сети/ФС, с `ResourceLimits` по памяти, количеству инструкций и таймауту. |
| **Output Validator & Metrics Collector** | **Java 25**, **Micrometer**, **Prometheus**, **Redpanda** | Валидирует результат по динамической `output_schema` (поддерживает режимы `Async/Optimistic` и `Sync/Strict`). Пишет метрики качества в **Micrometer -> Prometheus**. Публикует данные в `topic: parsed-data` (внутренний) и `topic: exec` (внешний) с полями `source` и `confidence`. |
| **Healing Trigger / Debouncer** *(Stage 2)* | **Valkey**, **Redpanda** | При сбое `GraalJS` или просадке метрик ставит атомарный замок в `Valkey` (`SET NX EX`) по `(target_id, node_id)` и отправляет ровно одно событие в `topic: healing-trigger` (**Redpanda**). |
| **Non-LLM ML Fallback** *(Stage 3 / Low Priority)* | **ONNX Runtime (Java)** *(или отдельный Python-сервис)* | Прорабатывается в последнюю очередь после стабилизации ядра и Healing Plane. |

---

## 4. Модуль `healing-plane-service` (Контур самовосстановления — Stage 2)

*В штатном режиме простаивает (zero-cost); активируется при создании нового Target или поломке стратегии.*

| Компонент | Технологии | Как используется |
| :--- | :--- | :--- |
| **HTML / Context Preprocessor** | **Java 25** (HTML-парсер, например Jsoup) | Умная настраиваемая очистка и сжатие HTML перед отправкой в LLM (с сохранением нужных фрагментов для RegExp/JSON-стратегий). |
| **LLM Agent Service** | **Spring AI**, **Redpanda** | Читает `topic: healing-trigger`. Подключается к LLM по API-ключу. Через механизм `tool calling` и скиллы итеративно генерирует новый JS-скрипт и проверяет его в `Sandbox` (с лимитом попыток). |
| **Sandbox / Verification Service** | **GraalJS**, **MinIO**, **Valkey** | Изолированный раннер (идентичная конфигурация `GraalJS`, что и в `parser-service`). Тестирует новый скрипт на сломанном HTML из `Valkey` и на эталонном датасете `test_pages` из **MinIO**. |
| **Strategy Publisher** | **Spring Boot**, **Redpanda**, **Valkey** | После `PASS` в `Sandbox` регистрирует стратегию в `Strategy Manager` (режимы `immediate`/`canary` и `auto`/`manual_approval`) и снимает debounce-замок в `Valkey`. |

---

## 5. Сквозная инфраструктура (Наблюдаемость и хранение)

| Инструмент | Роль в системе |
| :--- | :--- |
| **Redpanda** | Единая event-driven шина между всеми 4 сервисами (топики: `new-pages`, `parsed-data`, `exec`, `healing-trigger`, `strategy-updates`). |
| **PostgreSQL** | Постоянное хранилище `Control Plane` (конфиги, графы, стратегии, версии, политики). |
| **Valkey** | Горячий слой: Write-Once кэш сырых страниц (TTL 1–2 мин), сессии/куки, дедупликация хэшей, debounce-замки, AIMD rate limiter. |
| **MinIO** | Холодное хранилище `test_pages` (накапливаемых из `Fetcher` или загруженных пользователем) для регрессионного тестирования в `Sandbox`. |
| **Micrometer + Prometheus + Grafana** | Сквозной сбор технических метрик (latency, RPS, ошибки VM, статус Rate Limiter) и бизнес-метрик качества парсинга (включая внешние метрики от `Executor`), визуализация на дашбордах Grafana. |
