# Рекомендованная архитектура репозитория

Рекомендованная структура монорепозитория для `web-visitor`.

**Главная цель этой структуры:** сохранить удобство разработки и экономию RAM за счёт 4 укрупнённых сервисов, но при этом держать внутренние модули строго изолированными (Ports & Adapters / Hexagonal), чтобы любой компонент можно было без боли вынести в отдельный микросервис или переписать на Go/Rust.

---

## Дерево репозитория

```text
web-visitor/
├── docs/                                # Вся архитектурная и проектная документация
│   ├── proposal.md                      # Цели, кейсы, риски, критерии успеха
│   ├── architecture.md                  # Контуры системы и правила совместимости опций
│   ├── roadmap.md                       # Stage 1 / Stage 2 / Stage 3
│   ├── tech-stack.md                    # Утверждённый стек
│   ├── tech-mapping.md                  # Привязка технологий к компонентам
│   ├── mvp.md                           # Контракты Stage 1 и Definition of Done
│   ├── stage1-services.md               # Детализация сервисов и связей Stage 1
│   ├── stage1_5-traversal.md            # Спецификация Stage 1.5 Composable Hybrid Traversal Engine
│   ├── tasks.md                         # Последовательный трекер задач и статус
│   ├── future-extensions.md             # Точки масштабирования (разделение Valkey, Go/Rust)
│   └── repo-structure.md                # Этот документ
│
├── deploy/                              # Инфраструктура и локальный запуск
│   ├── docker-compose.yml               # Redpanda, PostgreSQL, Valkey, Prometheus, Grafana + сервисы
│   ├── redpanda/
│   │   └── init-topics.sh               # Создание топиков с cleanup.policy и retention
│   ├── prometheus/
│   │   └── prometheus.yml               # Конфиг сбора метрик с /actuator/prometheus
│   └── grafana/
│       └── provisioning/                # Преднастроенные datasource и дашборды
│
├── libs/                                # Общие переиспользуемые библиотеки (без бизнес-логики сервисов!)
│   ├── common-contracts/                # DTO событий Redpanda, заголовки, enum-ы опций, JSON-конверты
│   ├── common-traversal/                # Контракты Stage 1.5, DSL Condition, VisitGuard/TerminalRule, Java Fluent SDK
│   └── common-valkey/                   # Утилиты сжатия (none/lz4/zstd), генераторы ключей, конфиг cache/state Valkey
│
├── services/                            # Исполняемые Spring Boot сервисы (по одному на контур)
│   ├── control-plane-service/           # Stage 1: Target/Graph/Strategy Registry, Policy Validator, Outbox
│   ├── fetcher-service/                 # Stage 1: Graph Traversal, HTTP Engine, Response Classifier
│   ├── parser-service/                  # Stage 1: Parser Orchestrator, GraalJS VM Runner, Output Validator
│   ├── healing-plane-service/           # Stage 2: Preprocessor, Spring AI Agent, Sandbox, Strategy Publisher
│   └── mock-target-server/              # Test Harness: локальный эмулятор билетного/новостного сайта
│
├── build.gradle.kts                     # (или pom.xml) Корневая сборка мультимодульного проекта
├── settings.gradle.kts                  # Регистрация модулей libs/* и services/*
└── README.md                            # Быстрый старт и ссылки на docs/
```

---

## Рекомендованная структура пакетов внутри каждого сервиса

Внутри каждого сервиса в `services/*` рекомендуется придерживаться **Package-by-Feature + Ports & Adapters (Hexagonal)**:

```text
services/parser-service/
├── Dockerfile
├── build.gradle.kts
└── src/
    ├── main/
    │   ├── java/io/webvisitor/parser/
    │   │   ├── ParserApplication.java
    │   │   ├── orchestrator/            # Логический модуль 1 (Parser Orchestrator)
    │   │   │   ├── domain/              # Чистые модели и интерфейсы портов
    │   │   │   ├── application/         # Use-cases / бизнес-логика модуля
    │   │   │   └── adapter/             # Kafka consumers, Valkey reader, REST client
    │   │   ├── vm/                      # Логический модуль 2 (Isolated Script VM Runner)
    │   │   │   ├── domain/              # Интерфейс ScriptRunner, ExecutionResult
    │   │   │   ├── graal/               # Реализация на GraalJS + ResourceLimits
    │   │   │   └── helper/              # Read-only HtmlHelper (Jsoup)
    │   │   └── validator/               # Логический модуль 3 (Output Validator & Metrics)
    │   │       ├── domain/
    │   │       ├── application/         # Async/Sync валидация, single/split_array
    │   │       └── adapter/             # Kafka producers (parsed-data, exec, dlq), Micrometer
    │   └── resources/
    │       └── application.yml
    └── test/
        └── java/io/webvisitor/parser/   # Unit-тесты (GraalJS sandbox) + Integration (Testcontainers)
```

---

## Ключевые архитектурные правила репозитория

1. **Запрет на перекрёстные зависимости между `services/*`:**
   - Сервисы **никогда** не импортируют классы друг друга. Единственные общие зависимости — `libs/common-contracts`, `libs/common-traversal` и `libs/common-valkey`.
   - Это гарантирует, что любой сервис можно вынести в отдельный репозиторий или переписать на другой язык, сохранив только JSON/Kafka/Valkey контракты.
2. **Владение базой данных (Database-per-Service):**
   - Только `control-plane-service` имеет зависимость от PostgreSQL и Flyway (`src/main/resources/db/migration/`).
   - `fetcher-service` и `parser-service` **не имеют** доступа к PostgreSQL — они работают только через Redpanda (`compact`-топики), `Valkey` и при необходимости внутренний REST API.
3. **Изоляция внутренних модулей:**
   - Внутри сервиса логические модули (например, `traversal`, `http`, `classifier` в `fetcher-service`) общаются через Java-интерфейсы (`domain/`). При необходимости вынести `http` в отдельный сервис достаточно заменить реализацию интерфейса на сетевой вызов.
4. **Конфигурация через переменные окружения:**
   - Все адреса (`REDPANDA_BOOTSTRAP_SERVERS`, `VALKEY_CACHE_HOST`, `VALKEY_STATE_HOST`, `POSTGRES_URL`) выносятся в env-переменные с дефолтами для локального `docker-compose.yml`.
