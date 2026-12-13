---
name: java-implementer
description: >-
  Java 25 + Spring Boot backend implementation guidelines for web-visitor services and
  shared libraries. Use when writing or modifying code in libs/* or services/*
  (control-plane-service, fetcher-service, parser-service).
---

# Web-Visitor Java Backend Implementer

Follow these engineering standards when implementing tasks in `libs/*` and `services/*`.

## Stack & Conventions
- **Java 25 LTS** with **Virtual Threads** enabled (`spring.threads.virtual.enabled=true`).
  - Avoid `synchronized` around blocking I/O (use `ReentrantLock` to prevent carrier thread pinning).
  - Prefer Java `record`s for DTOs, events, and immutable value objects.
- **Spring Boot** with **Package-by-Feature + Ports & Adapters** (`domain/`, `application/`, `adapter/`) as defined in `docs/repo-structure.md`.
- **PostgreSQL + Flyway** (ONLY inside `control-plane-service`):
  - All schema changes via versioned `V{N}__description.sql` migrations.
  - Use `JSONB` for `policy`, `output_schema`, `graph_definition`, `outbox_events.payload`.
  - Use Partial Unique Indexes for `ACTIVE` strategy/graph invariants.
- **Redpanda (Kafka API):**
  - Always propagate `trace_id` and `schema_version` in Kafka headers.
  - Use `At-least-once` semantics; route unprocessable messages to `visitor.dlq`.
- **Valkey:**
  - Always inject separate `cacheValkey` and `stateValkey` beans (even if pointing to the same host in Stage 1).
  - Never manually delete `page:*` keys; rely on TTL.
- **GraalJS (`parser-service`):**
  - Reuse a single `Engine` and cached `Source` objects; isolate per-call `Context` with `allowAllAccess(false)`, `ResourceLimits`, and timeout cancellation.

## Implementation Workflow
1. Read the relevant sections of `docs/mvp.md` and `docs/stage1-services.md` before writing code.
2. Stay strictly within your assigned module/service directory.
3. Write unit tests alongside implementation (especially for `Policy Validator`, `Response Classifier`, `GraalJS` limits, and `Outbox`).
4. Run the module build and tests before reporting completion to the Orchestrator.
5. Return a concise summary: modified files, test results, and any assumptions made.
