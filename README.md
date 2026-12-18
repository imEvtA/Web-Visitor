# Web-Visitor

Zero-cost self-healing adaptive web-visitor core built with Java 25, Spring Boot, GraalJS, Redpanda, PostgreSQL, and Valkey.

## Documentation

- [Project Proposal](docs/proposal.md)
- [Architecture](docs/architecture.md)
- [Roadmap](docs/roadmap.md)
- [Tech Stack](docs/tech-stack.md)
- [Tech Mapping](docs/tech-mapping.md)
- [Stage 1 MVP Specification](docs/mvp.md)
- [Stage 1 Services & Contracts](docs/stage1-services.md)
- [Stage 1.5 Composable Traversal Engine](docs/stage1_5-traversal.md)
- [Repository Structure](docs/repo-structure.md)
- [Task Tracker](docs/tasks.md)
- [Future Extensions](docs/future-extensions.md)

## Quick Start (Stage 1 Full Stack)

1. Build & run fast unit/WebMvc/security tests:
   ```bash
   ./gradlew clean test bootJar
   ```

2. Start all Stage 1 infrastructure and services (`Redpanda`, `PostgreSQL`, `Valkey`, `Prometheus`, `Grafana`, `control-plane-service`, `fetcher-service`, `parser-service`, `mock-target-server`):
   ```bash
   docker compose -f deploy/docker-compose.yml up -d --build
   ```

3. Run the automated 7-scenario Stage 1 acceptance suite:
   ```bash
   ./deploy/e2e/verify-stage1.sh
   ```

4. Dashboards & UIs:
   - Grafana (`Web-Visitor Stage 1 Overview`): `http://localhost:3000` (default `admin` / `admin`)
   - Prometheus: `http://localhost:9090`
   - Redpanda Console: `http://localhost:8080`
   - Control Plane Internal API: `http://localhost:8081/internal/v1`
   - Mock Target Server: `http://localhost:8089`
