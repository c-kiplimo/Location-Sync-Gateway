# Location Sync — Solution Design

This document describes the design of the Location Sync platform: the **location-sync-gateway**
(Kotlin / Micronaut, this repo) and the **location-sync-ai-service**
([separate repo](https://github.com/c-kiplimo/location-sync-ai-service), Python / FastAPI).

It describes the system as it is built today. Parts that are designed but not yet built are
marked as such and collected in [§11 Known gaps and roadmap](#11-known-gaps-and-roadmap).

---

## 1. Problem

Multi-location businesses keep a master record for each location (name, phone, opening hours,
address, coordinates, categories) in a central location-management platform such as Uberall. The
same data is also edited in other places:

- **Franchisees edit Google Business Profile directly.** The central platform overwrites the
  change on its next sync, the franchisee edits it again, and the two systems fight forever.
- **Operational systems know things the master record does not.** A POS that reports zero
  transactions for three days usually means a closed branch, but nobody updates the listing.
- **Not every external edit is legitimate.** Local opening hours are the franchisee's call; the
  brand's phone number and categories are not. A blanket "always accept" or "always overwrite"
  policy is wrong either way.

The gateway detects these differences, decides per field what should happen, and records every
decision so it can be audited.

## 2. Goals and non-goals

**Goals**

1. Detect field-level conflicts between external sources and the master record.
2. Resolve each conflict to one of three outcomes:
   - **AUTO_ACCEPT**: the external value wins.
   - **AUTO_REVERT**: the master value wins and the external edit is undone.
   - **FLAG_FOR_REVIEW**: a human decides.
3. Use data quality and anomaly signals so that bad data (for example coordinates wiped by
   accident) is never accepted automatically.
4. Use an AI model only for conflicts no rule covers, and never let the AI service sit on the
   critical path.
5. Process events asynchronously, in order per location, without losing messages.
6. Keep a full audit trail of conflicts and decisions.

**Non-goals (for now)**

- Being a location-management platform itself; the master record stays where it is.
- A UI. The system exposes a REST read API, metrics and dashboards.
- Real-time (sub-second) propagation. The pipeline targets seconds; scheduled pulls run every
  5 minutes.

## 3. System context

```mermaid
flowchart LR
    GMB[Google Business Profile] -->|OAuth 2.0 pull| GW
    POS[POS / ERP / webhooks] -->|events| GW
    UB[Uberall API<br/>master record] <-->|read master / write corrections| GW
    GW[location-sync-gateway] -->|predict resolution| AI[location-sync-ai-service]
    GW --> PG[(PostgreSQL)]
    GW <--> K[(Kafka)]
    OPS[Ops team] -->|REST read API, Grafana| GW
```

| Actor | Interaction |
|---|---|
| External sources (Google, POS, ERP) | Provide location snapshots. Pulled by connectors or pushed as events. |
| Uberall (master record) | Source of truth that snapshots are compared against; target of AUTO_ACCEPT updates and AUTO_REVERT syncs. |
| AI service | Predicts an outcome for conflicts that the rules flag for review. |
| Ops team | Reads conflicts and decisions, reviews flagged items, watches dashboards and alerts. |

## 4. Architecture overview

The gateway is an **event-driven pipeline** built on Kafka. HTTP endpoints and the scheduler only
publish events; all detection and resolution happens in Kafka consumers.

```mermaid
flowchart LR
    subgraph Sources
        SIM[Simulation API<br/>POST /api/v1/simulation/*]
        SCH[IngestionScheduler<br/>every 5 min]
    end

    subgraph Gateway[location-sync-gateway :9096]
        PROD[LocationEventProducer]
        SC[SnapshotConsumer]
        CDS[ConflictDetectionService<br/>quality + anomaly + master diff]
        CC[ConflictConsumer]
        RE[ResolutionEngine<br/>rules]
        AIA[AiResolutionAdvisor]
        API[SyncController<br/>REST read API]
        EH[KafkaErrorHandler<br/>retry + DLQ]
    end

    subgraph Kafka[Kafka :9092]
        T1[(location.snapshots)]
        T2[(location.conflicts)]
        T3[(*.dlq)]
    end

    AI[location-sync-ai-service :8081]
    PG[(PostgreSQL :5432)]

    SIM --> PROD
    SCH --> PROD
    PROD --> T1 --> SC --> CDS
    CDS -- one event per field --> T2 --> CC --> RE --> AIA
    AIA -- FLAG_FOR_REVIEW only --> AI
    CC --> PG
    API --> PG
    SC -. failures .-> EH
    CC -. failures .-> EH
    EH --> T3
```

### Architectural principles

| Principle | How it shows up |
|---|---|
| **Connectors behind one interface** | Every source implements `LocationConnector`. Adding a source never touches the core pipeline. |
| **Rules first, AI second** | `ResolutionEngine` decides. `AiResolutionAdvisor` may only refine a `FLAG_FOR_REVIEW`, and only at high confidence. |
| **AI is optional** | Any AI failure or timeout keeps the rule-based decision. The pipeline works with the AI service down. |
| **Never block a partition** | Bad messages are retried, then parked in a DLQ; the consumer always moves on. |
| **Idempotent writes** | Conflicts and decisions are upserted by ID, so Kafka redeliveries are harmless. |
| **Audit everything** | Every conflict and every decision is persisted with its reason and the rule (or AI) that made it. |

## 5. Components

Paths are relative to `src/main/kotlin/com/locationsync/gateway/`.

### 5.1 Ingestion

| Component | Responsibility |
|---|---|
| `connector/LocationConnector.kt` | Common interface for sources. |
| `connector/GoogleMyBusinessConnector.kt` + `connector/oauth/*` | Real Google connector with OAuth 2.0 token management and a `RateLimiter`. Loads only when `connectors.google-mybusiness.enabled=true` and credentials are set. |
| `connector/MockGoogleMyBusinessConnector.kt` | Default connector with fixed data for locations 1001–1005. |
| `scheduler/IngestionScheduler.kt` | Pulls from connectors 30 s after startup and every 5 minutes, publishes snapshots. Disabled with `SCHEDULER_ENABLED=false`. |
| `controller/SimulationController.kt` + `util/DataSimulator.kt` | Generates realistic snapshots (`generate`, `generate-conflicts`, `generate-closures`, `stress-test`) for testing and demos. |
| `kafka/producer/LocationEventProducer.kt` | Micronaut `@KafkaClient` that publishes snapshots and conflicts. |

### 5.2 Detection

`service/ConflictDetectionService.kt` runs three steps in parallel with coroutines, then diffs:

1. **Quality score** (`service/ai/QualityScoringService.kt`): five validators × 20 points = 0–100
   (coordinates, address, opening hours, keywords, consistency). Severity: < 40 CRITICAL,
   < 60 HIGH, < 80 MEDIUM, otherwise LOW.
2. **Master record** (`service/UberallDataService.kt`): the current master value per field.
3. **Anomaly score** (`service/ai/AnomalyDetectionService.kt`): 0–1, from features such as
   missing critical fields and suspicious coordinates.
4. **Diff**: compares each field the master record holds. Strings compare case- and
   whitespace-insensitively; lists ignore order. Each differing field becomes one
   `ConflictDetectedEvent` with `confidence = quality / 100 × source-authority factor`.

### 5.3 Resolution

`service/ResolutionEngine.kt` applies the policy:

| Field | Source | Outcome | Rule |
|---|---|---|---|
| PHONE | GOOGLE_MY_BUSINESS | AUTO_REVERT | `google-phone-hq-override` (phone numbers are centrally managed) |
| OPENING_HOURS | GOOGLE_MY_BUSINESS | AUTO_ACCEPT | `google-opening-hours-franchisee` (franchisees own local hours) |
| anything else | any | FLAG_FOR_REVIEW | — then the AI may resolve it (`ai-resolution-predictor`) |

`service/ai/AiResolutionAdvisor.kt` refines a decision only when:

- the rule outcome is `FLAG_FOR_REVIEW`,
- `ML_PREDICTION_ENABLED` is on, and
- the AI service answers with confidence ≥ 0.9.

Otherwise the original decision stands.

### 5.4 Execution

`service/UpdateExecutor.kt` and `connector/UberallApiClient.kt` implement the write side: an
HMAC-SHA256 signed Uberall client with retries and idempotency keys. AUTO_ACCEPT updates the
master record, AUTO_REVERT triggers a sync that restores the master value on the external
platform, and FLAG_FOR_REVIEW queues a notification. *Not yet wired into the consumer; see §11.*

### 5.5 Read API

`controller/SyncController.kt` under `/api/v1`:

| Method | Path | Purpose |
|---|---|---|
| POST | `/sync/trigger` | Synchronous pull → detect → resolve (no Kafka); useful as a smoke test |
| GET | `/conflicts` | All conflicts |
| GET | `/conflicts/location/{locationId}` | Conflicts for one location |
| GET | `/conflicts/flagged` | Conflicts awaiting human review |
| GET | `/decisions` | All decisions |
| GET | `/decisions/conflict/{conflictId}` | Decision for one conflict |
| GET | `/health` | Service health |

### 5.6 AI service

A stateless FastAPI service (port 8081):

| Endpoint | Purpose |
|---|---|
| `POST /api/v1/resolution/predict` | Outcome, confidence and reasoning for one conflict. **Called by the gateway.** |
| `POST /api/v1/quality/score` | Same 0–100 quality model as the gateway. |
| `POST /api/v1/anomaly/detect` | Rules + history comparison; per-request Isolation Forest when ≥ 10 historical snapshots are sent. |
| `GET /health`, `GET /metrics` | Health and Prometheus metrics. |

The gateway calls it through a Micronaut declarative client (`client/ai/AiServiceClient.kt`)
with a 1 s connect and 2 s read timeout. Request and response classes mirror the Pydantic models
in `app/models/schemas.py`.

## 6. Event contracts (Kafka)

All topics have 3 partitions. Payloads are JSON; timestamps are epoch seconds.

| Topic | Producer | Consumer group | Key | Payload |
|---|---|---|---|---|
| `location.snapshots` | simulation API, scheduler | `location-sync-gateway-snapshot-consumer` | `locationId` | `LocationSnapshotEvent` |
| `location.conflicts` | `SnapshotConsumer` | `location-sync-gateway-conflict-consumer` | `locationId:FIELD` | `ConflictDetectedEvent` |
| `location.snapshots.dlq`, `location.conflicts.dlq` | `DeadLetterQueueHandler` | none (manual inspection) | original key | `FailedMessageEnvelope` |

Keying by location ID sends every event for a location to the same partition, so a location's
snapshots are processed in order.

Example `ConflictDetectedEvent`:

```json
{"messageId":"6883f11d-…","conflictId":"850bf792-…","locationId":5000,"fieldType":"PHONE",
 "source":"GOOGLE_MY_BUSINESS","externalValue":"+254767242479","uberallValue":"+254700000000",
 "confidence":1.0,
 "qualityScore":{"overallScore":100,"breakdown":{"coordinates":20,"address":20,"openingHours":20,"keywords":20,"consistency":20},"severity":"LOW"},
 "anomalyScore":0.6,"detectedAt":1796068712.430}
```

## 7. Data design

PostgreSQL 16, schema managed by Flyway (`src/main/resources/db/migration/`). The application
uses R2DBC for queries and JDBC only for migrations.

| Table | Purpose | In use |
|---|---|---|
| `conflicts` | One row per detected field conflict; values stored as JSONB | Yes |
| `resolution_decisions` | Outcome, reason, rule applied, confidence; FK to `conflicts` | Yes |
| `location_snapshots` | Raw snapshot history | Schema only |
| `resolution_rules` | Rules as data | Schema only |
| `audit_log` | Immutable action log | Schema only |
| `oauth_tokens` | Persisted connector tokens | Schema only |
| `idempotency_keys` | De-duplication of outbound API calls | Schema only |
| `notification_queue` | Pending review notifications | Schema only |
| `ml_models`, `quality_baselines` | Model registry and per-location quality baselines | Schema only |

Writes are `INSERT … ON CONFLICT (id) DO UPDATE`. The conflict row is written before its decision
because of the foreign key. `storage.type=in-memory` swaps in `InMemoryStorage` for tests.

## 8. Reliability

```mermaid
flowchart LR
    R[Kafka record] --> P{parse JSON}
    P -- malformed --> D[(DLQ)]
    P -- ok --> H[handler]
    H -- success --> OK[commit, next record]
    H -- retryable error --> RT{attempt < 3?}
    RT -- yes, back off 200 / 400 ms --> H
    RT -- no --> D
    H -- non-retryable error --> D
    D --> OK
```

- `KafkaErrorHandler` wraps both consumers. Listeners receive raw strings so malformed JSON can
  reach the DLQ with its original payload.
- Retryable: database, network and unknown errors. Non-retryable: bad data
  (`IllegalArgumentException`, JSON errors).
- The DLQ envelope keeps the original message, key, topic, partition, offset, error and attempt
  count.
- The AI call is wrapped so any failure falls back to the rule decision.
- Idempotent upserts make redelivery safe (at-least-once processing).

## 9. Observability

- **Metrics**: the gateway exposes `/prometheus`, the AI service `/metrics`. Business metrics in
  `metrics/PipelineMetrics.kt`:

  | Metric | Labels |
  |---|---|
  | `location_sync_messages_total` | `topic`, `result` = processed / retried / dlq |
  | `location_sync_conflicts_detected_total` | `field`, `source` |
  | `location_sync_decisions_total` | `outcome`, `rule` |
  | `location_sync_ai_predictions_total` | `result` = applied / kept / unavailable |
  | `location_sync_conflict_resolution_seconds` | histogram |

- **Dashboards**: Grafana dashboard *Location Sync - Overview*, provisioned from `monitoring/`.
- **Alerts** (`monitoring/alerting-rules.yml`): GatewayDown, AiServiceDown, KafkaConsumerLagHigh,
  MessagesSentToDlq, HighRetryRate, SlowConflictResolution, AiPredictionsUnavailable,
  GatewayHttp5xx, GatewayHeapHigh.
- **Logs**: one line per snapshot, conflict, AI prediction and decision, with location and
  conflict IDs for correlation.

## 10. Security and deployment

**Security**

- `micronaut-security` with JWT is available and switched on with `SECURITY_ENABLED=true`
  (off by default for local development).
- Google access uses OAuth 2.0; Uberall calls are HMAC-SHA256 signed.
- Secrets come from environment variables; Kubernetes uses `Secret` objects
  (`k8s/secret.yaml`, `k8s/base/secrets-template.yaml`).

**Deployment**

| Environment | How |
|---|---|
| Local | `docker compose up -d kafka redis` for infrastructure, Postgres locally or from Compose, then `./gradlew run` and `uvicorn`. Monitoring with `--profile monitoring`. |
| Container | `Dockerfile` in each repo. |
| Kubernetes | Manifests in `k8s/`: Deployment, Service, HPA, PodDisruptionBudget, Ingress, NetworkPolicy, RBAC, ServiceMonitor, plus Kafka and Postgres StatefulSets and Redis; applied with Kustomize. |

Scaling: the gateway is stateless, so replicas scale horizontally up to the number of partitions
(3) per consumer group. The AI service is stateless and scales independently.

### Key decisions

| Decision | Reason |
|---|---|
| **Kafka between stages** | Decouples ingestion from processing, absorbs bursts, gives per-location ordering through keys, and allows replay. |
| **Kotlin + Micronaut** | Compile-time DI and fast startup, coroutines for parallel detection steps, declarative Kafka and HTTP clients. |
| **Separate Python AI service** | The Python ML ecosystem (scikit-learn, PyOD) without putting it in the JVM; it can be deployed, scaled and retrained independently. |
| **Rules before AI, confidence ≥ 0.9** | Business policy stays explicit and auditable; the AI only reduces the manual review queue. |
| **PostgreSQL with JSONB** | Relational integrity for conflicts and decisions, flexible storage for field values of different shapes. |
| **DLQ instead of rethrow** | A rethrown error in a Micronaut listener is only logged and the record skipped; an explicit DLQ keeps failed messages for inspection. |

## 11. Known gaps and roadmap

| Gap | Effect today | Next step |
|---|---|---|
| Master record is mocked | Conflicts are compared against hard-coded data in `UberallDataService` | Read through `UberallApiClient`, cached in Redis |
| Decisions are not executed | AUTO_ACCEPT / AUTO_REVERT only log | Call `UpdateExecutor` from `ConflictConsumer` |
| `resolution-rules.yml` not loaded | Rules are hard-coded in `ResolutionEngine` | Load the YAML (or the `resolution_rules` table) into the engine |
| Two detectors | `/sync/trigger` uses the older `ConflictDetector`, Kafka uses `ConflictDetectionService` | Make `SyncService` use `ConflictDetectionService` |
| Scoring duplicated | Quality and anomaly scoring exist in both Kotlin and Python | Pick one source of truth |
| Redis unused | No caching; OAuth tokens live in `InMemoryTokenStore` | Cache master data (5 min) and tokens (55 min) |
| `location.decisions` unused | Nothing downstream can subscribe to decisions | Publish from `ConflictConsumer` |
| No tracing | Jaeger runs but receives nothing | Add `micronaut-tracing-opentelemetry` |
| No alert routing | Alerts are visible only in Prometheus | Add Alertmanager with a Slack receiver |
| AI is rule-based | `/models/train/*` return `not_implemented` | Train a resolution model on stored decisions |
| Security off by default | All endpoints are open locally | Enable JWT outside local development |
