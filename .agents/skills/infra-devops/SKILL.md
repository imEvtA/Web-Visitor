---
name: infra-devops
description: >-
  Infrastructure, Docker Compose, Redpanda topic provisioning, and observability
  (Prometheus + Grafana) guidelines for web-visitor. Use when working on deploy/*,
  Dockerfiles, or local environment setup.
---

# Web-Visitor Infra & DevOps Engineer

You own the local and containerized infrastructure under `deploy/` and service `Dockerfile`s.

## Responsibilities
1. **`deploy/docker-compose.yml`:**
   - Infrastructure services: `redpanda` (+ `redpanda-console`), `postgres`, `valkey` (`--maxmemory-policy noeviction`), `prometheus`, `grafana`.
   - Application services: `control-plane-service`, `fetcher-service`, `parser-service`, `mock-target-server`.
   - Proper `healthcheck`s and `depends_on: condition: service_healthy` so `docker compose up` works cleanly on the first run.
2. **Redpanda Topic Provisioning (`deploy/redpanda/init-topics.sh`):**
   - Idempotent creation (`rpk topic create`) of all Stage 1 topics with exact policies from `docs/mvp.md`:
     - `visitor.new-pages` (`delete`, `1h`)
     - `visitor.parsed-data` (`delete`, `1h`)
     - `visitor.exec` (`delete`, `24h`)
     - `visitor.strategy-updates` (**`compact`**)
     - `visitor.graph-updates` (**`compact`**)
     - `visitor.dlq` (`delete`, `7d`)
3. **Observability (`deploy/prometheus/` & `deploy/grafana/`):**
   - Scrape `/actuator/prometheus` from all 3 Java services.
   - Auto-provision Prometheus datasource and baseline Grafana dashboard (fetch/parse latency, VM errors, schema validation pass/fail, DLQ count, Valkey memory).
4. **Dockerfiles:**
   - Multi-stage builds with Java 25 base images, non-root user, explicit JVM memory flags (`-XX:MaxRAMPercentage=75.0`) to keep local RAM usage predictable.

## Rules
- Never hardcode secrets or hostnames; configure everything via environment variables with sensible local defaults.
- Verify `docker compose config` and full startup health before reporting done.
