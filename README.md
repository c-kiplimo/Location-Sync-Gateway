# Location Sync Gateway

[![Kotlin](https://img.shields.io/badge/Kotlin-1.9-blue.svg)](https://kotlinlang.org/)
[![Micronaut](https://img.shields.io/badge/Micronaut-4.2-brightgreen.svg)](https://micronaut.io/)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-336791.svg)](https://www.postgresql.org/)
[![Kafka](https://img.shields.io/badge/Kafka-KRaft-black.svg)](https://kafka.apache.org/)

An event-driven service that detects data conflicts between external sources (such as Google
Business Profile) and a central location-management platform (Uberall), and resolves each
conflicting field automatically or flags it for a human.

| Outcome | Meaning | Example |
|---|---|---|
| **AUTO_ACCEPT** | The external value wins | A franchisee changes local opening hours |
| **AUTO_REVERT** | The master value wins | Someone edits the brand phone number on Google |
| **FLAG_FOR_REVIEW** | A human decides (the AI service may resolve it first) | A category change |

📐 **Design:** [docs/SOLUTION_DESIGN.md](docs/SOLUTION_DESIGN.md)
🤖 **AI service:** [location-sync-ai-service](https://github.com/c-kiplimo/location-sync-ai-service)

<p align="center"><img src="docs/architecture.svg" alt="Architecture" width="100%"></p>

## How it works

```
POST /api/v1/simulation/*  ─┐
IngestionScheduler (5 min) ─┴─► location.snapshots ─► SnapshotConsumer ─► ConflictDetectionService
                                                                           (quality + anomaly + diff)
                                                                                    │
       PostgreSQL ◄── ConflictConsumer ◄── location.conflicts ◄─────────────────────┘
                          │
                          └─► ResolutionEngine (rules) ─► AiResolutionAdvisor ─► AI service :8081
                                                         (only FLAG_FOR_REVIEW, applied at ≥ 0.9)
Failures: retried 3× with back-off, then sent to location.*.dlq
```

## Quick start

**Prerequisites:** JDK 17+, Docker, PostgreSQL 16 (local or from Compose), and the
[AI service](https://github.com/c-kiplimo/location-sync-ai-service) (optional; the gateway falls
back to rules without it).

```bash
# 1. Infrastructure
docker compose up -d kafka redis        # add "postgres" if you have no local PostgreSQL

# 2. AI service (in its own repo)
uvicorn app.main:app --host 0.0.0.0 --port 8081

# 3. Gateway
./gradlew run                           # Windows: .\gradlew.bat run
# Server Running: http://localhost:9096
```

Flyway creates the schema in database `location_sync_gateway` on first start.

### Try it

```bash
curl localhost:9096/api/v1/health
curl -X POST "localhost:9096/api/v1/simulation/generate-conflicts?count=5&startLocationId=70000"
curl localhost:9096/api/v1/conflicts/location/70000
curl localhost:9096/api/v1/decisions
```

On Windows PowerShell use `curl.exe` (plain `curl` is an alias for `Invoke-WebRequest`).

Watch the pipeline in Kafka:

```bash
docker exec location-sync-kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic location.conflicts --property print.key=true
```

## API

| Method | Path | Description |
|---|---|---|
| POST | `/api/v1/simulation/generate?count=N` | Publish N random snapshots |
| POST | `/api/v1/simulation/generate-conflicts?count=N&startLocationId=ID` | Publish baseline + conflicting snapshot pairs |
| POST | `/api/v1/simulation/generate-closures` | Publish temporary-closure scenarios |
| POST | `/api/v1/simulation/stress-test` | Publish a large batch |
| POST | `/api/v1/sync/trigger` | Synchronous pull → detect → resolve (no Kafka) |
| GET | `/api/v1/conflicts` | All conflicts |
| GET | `/api/v1/conflicts/location/{locationId}` | Conflicts for one location |
| GET | `/api/v1/conflicts/flagged` | Conflicts awaiting review |
| GET | `/api/v1/decisions` | All decisions |
| GET | `/api/v1/decisions/conflict/{conflictId}` | Decision for one conflict |
| GET | `/api/v1/health`, `/health` | Service health / Micronaut health (checks the DB) |
| GET | `/prometheus` | Prometheus metrics |

## Configuration

Environment variables (defaults in brackets):

| Variable | Default | Effect |
|---|---|---|
| `KAFKA_ENABLED` | `true` | Start the Kafka consumers |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka address |
| `DB_HOST` / `DB_PORT` / `DB_NAME` | `localhost` / `5432` / `location_sync_gateway` | PostgreSQL |
| `DB_USER` / `DB_PASSWORD` | `postgres` / — | PostgreSQL credentials |
| `AI_SERVICE_URL` | `http://localhost:8081` | AI service address |
| `ML_PREDICTION_ENABLED` | `true` | Ask the AI service about conflicts no rule covers |
| `SCHEDULER_ENABLED` | `true` | Pull from connectors every 5 minutes |
| `SECURITY_ENABLED` | `false` | Enable JWT security |
| `MICRONAUT_ENVIRONMENTS=local` | — | Port 8080, Kafka and scheduler off |

## Testing

```bash
./gradlew test      # unit tests + a real-Kafka pipeline test (needs Docker)
```

The report is written to `build/reports/tests/test/index.html`.

Failure path: send malformed JSON to `location.snapshots`; it lands in `location.snapshots.dlq`
and the consumer keeps going. Stop the AI service and unruled conflicts stay `FLAG_FOR_REVIEW`.

## Monitoring

```bash
docker compose --profile monitoring up -d prometheus grafana
```

| URL | |
|---|---|
| http://localhost:9090/targets | Prometheus scrape targets (`gateway`, `ai-service`) |
| http://localhost:9090/alerts | 9 alert rules from `monitoring/alerting-rules.yml` |
| http://localhost:3000 | Grafana (admin / admin), dashboard *Location Sync - Overview* |

Business metrics: `location_sync_messages_total`, `location_sync_conflicts_detected_total`,
`location_sync_decisions_total`, `location_sync_ai_predictions_total`,
`location_sync_conflict_resolution_seconds`.

## Project layout

```
src/main/kotlin/com/locationsync/gateway/
├── client/ai/        AI service HTTP client
├── connector/        Google (OAuth), mock connector, Uberall API client, rate limiter
├── controller/       Simulation and sync/read REST endpoints
├── kafka/            Events, producer, consumers, retry + DLQ handling
├── metrics/          Pipeline business metrics
├── model/            Conflict, LocationSnapshot, ResolutionDecision, enums
├── repository/       DataStorage + PostgreSQL (R2DBC) implementation
├── scheduler/        Periodic ingestion
├── service/          Detection, resolution, AI advisor, quality/anomaly scoring, executor
└── util/             Data simulator
src/main/resources/db/migration/   Flyway schema
k8s/                               Kubernetes manifests (Kustomize)
monitoring/                        Prometheus, alert rules, Grafana provisioning
```

## Status

The Kafka pipeline, detection, rule + AI resolution, persistence, DLQ handling and monitoring
work end to end. Still open: the master record is mocked, decisions are logged but not yet
executed against Uberall, and rules are hard-coded. See
[Known gaps and roadmap](docs/SOLUTION_DESIGN.md#11-known-gaps-and-roadmap).
