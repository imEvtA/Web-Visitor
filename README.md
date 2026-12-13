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
- [Repository Structure](docs/repo-structure.md)
- [Task Tracker](docs/tasks.md)
- [Future Extensions](docs/future-extensions.md)

## Quick Start (Local Infrastructure)

```bash
docker compose -f deploy/docker-compose.yml up -d
./gradlew test
```
