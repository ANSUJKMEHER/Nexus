# Nexus — High-Performance Hotel ARI Channel Distribution & Reservation Engine

[![Nexus CI](https://github.com/ANSUJKMEHER/Nexus/actions/workflows/ci.yml/badge.svg)](https://github.com/ANSUJKMEHER/Nexus/actions/workflows/ci.yml)

Nexus is a backend-first, distributed **hospitality ARI (Availability, Rates & Inventory) channel distribution and reservation engine** built with **Java 21, Spring Boot 3.5, Spring Modulith, PostgreSQL, Apache Kafka, Resilience4j, Docker, Kubernetes, and React + TypeScript**.

This is **not** a hotel booking clone. Its focus is **inventory correctness under concurrency, reliable partner integration across unreliable networks, out-of-order event handling, fault isolation, and automated drift reconciliation**.

---

## Architecture

```mermaid
flowchart LR
    Guest["Direct Booking Client"] -->|"REST + Idempotency-Key"| Core["Nexus Core (Modular Monolith)"]
    OTA["Channel Simulator (A, B, C)"] -->|"HMAC-Signed Webhooks (202)"| Core
    Console["React + TS Ops Console"] -->|"Accessible 5-Screen UI"| Core
    Console --> Dist["Distribution Worker"]
    Console --> OTA

    Core -->|"Schema: core.*"| PGCore[("PostgreSQL (core_user)")]
    Core -->|"Outbox Poller (SKIP LOCKED)"| Kafka["Apache Kafka (KRaft)"]
    Kafka -->|"Fast Coalescing Upsert"| Dist
    Dist -->|"Schema: distribution.*"| PGDist[("PostgreSQL (dist_user)")]
    Dist -->|"CircuitBreaker + RateLimiter + Bulkhead"| OTA
    Dist -.->|"Internal Snapshot API (Reconciliation)"| Core
```

### Core Engineering Challenges Solved

1. **Atomic Multi-Night Reservations & Holds** — `READ COMMITTED` PostgreSQL transactions, deterministic lock ordering `(room_type_id ASC, stay_date ASC)`, conditional `UPDATE ... WHERE (...) >= qty`, hold-vs-confirm race safety, `Idempotency-Key` ledger (with hash-mismatch `422` & in-progress `409`), and RFC 9457 `ProblemDetail` errors.
2. **Reliable Inbound Channel Ingestion** — Constant-time HMAC-SHA256 verification with replay window protection, fast durable `202 Accepted` inbox (`core.inbound_message`), monotonic revision checking, **cancel-before-create tombstones**, and payload conflict detection.
3. **Force-Accept Oversell Handling** — Unlike direct bookings, externally confirmed OTA bookings cannot be rejected at zero stock. Nexus force-accepts them, tracks negative physical net inventory, records an `oversell_incident` atomically, and auto-enables `stop_sell = TRUE`.
4. **Decoupled Coalescing Distribution** — Kafka consumers **never** block on external HTTP calls. Bursts coalesce into `distribution.channel_sync_state` using version fencing; isolated per-channel async dispatchers claim work via `FOR UPDATE SKIP LOCKED` + single-flight `lease_until`, release DB connections before HTTP I/O, and push heterogeneous formats to Channel A (versioned JSON), Channel B (legacy snake_case, version-blind), and Channel C (flaky high-latency).
5. **Fault Isolation, DLQ & Reconciliation** — Per-channel Resilience4j circuit breakers, rate limiters, bulkheads, jittered exponential backoff, dead-letter queue inspection & audited replay, and PostgreSQL advisory-locked reconciliation fenced by `core_version`.

---

## Verified 4-Job CI Results (`GitHub Actions`)

- **✓ `Maven Build & Tests`** — **32/32 passed** (unit, MockMvc HMAC, JSON Schema Draft 2020-12 contracts for `inventory.changed.v1` + `rate.changed.v1`, Spring Modulith DAG check, loopback HTTP wire contracts, real Testcontainers PG 17 + Kafka KRaft + Resilience4j outage isolation)
- **✓ `React Ops Console Typecheck & Build`** — clean TypeScript + Vite production bundle
- **✓ `Validate Kubernetes Kustomize Manifests`** — rendered 226 YAML lines cleanly via `kubectl kustomize`
- **✓ `Full-Stack Docker Compose E2E Smoke`** — boots `postgres`, `kafka`, `core`, `distribution`, `channel-simulator` and proves Scenarios A (`12 -> 201=5, 409=7, other=0`), B (duplicate webhook), C (`STALE_IGNORED` cancel-before-create tombstone), D (channel outage isolation), E (Kafka stop → outbox persists → start → drains to `0`), F (drift repair: `checkedCount=45, driftCount=42, repairedCount=42`), Rates API, and force-accept oversell

---

## Repository Layout

```text
nexus/
├── contracts/               # Shared Kafka event records, JSON Schema & OpenAPI webhook contract
├── core/                    # Modular monolith owning schema `core` (Spring Modulith)
├── distribution/            # Isolated worker owning schema `distribution` (Kafka + Resilience4j)
├── channel-simulator/       # Stateful OTA A/B/C simulator + failure/drift/webhook chaos API
├── console/                 # Accessible React 19 + TypeScript + TanStack Query + Recharts UI
├── benchmarks/k6/           # Flash-sale contention & steady-state read load scripts
├── deploy/
│   ├── postgres/            # Least-privilege schema isolation (core_user / dist_user)
│   ├── monitoring/          # Prometheus + Grafana provisioning
│   └── kubernetes/          # Deployments, Services, ConfigMap, probes & HPA
├── docs/
│   ├── adr/                 # Architecture Decision Records (0001–0004)
│   ├── failure-modes.md     # Scenarios A–G recovery playbook
│   └── ai-log.md            # Engineering catches & responsible AI-assisted workflow log
├── compose.yaml             # Full local stack (PG 17, Kafka KRaft, services, console, obs)
└── .github/workflows/ci.yml # Maven verify + React build CI pipeline
```

---

## Quick Start (Docker Compose)

```bash
# Core stack (PostgreSQL + Kafka + Core + Distribution + Simulator + Ops Console)
docker compose up --build

# Include Prometheus + Grafana (+ Toxiproxy for Kafka outage simulation)
docker compose --profile full up --build
```

| Service | URL |
| :--- | :--- |
| React Ops Console | `http://localhost:5173` |
| Nexus Core API / Swagger | `http://localhost:8080/swagger-ui.html` |
| Distribution Worker API | `http://localhost:8081/v1/channels/health` |
| Channel Simulator / Chaos API | `http://localhost:8082/v1/sim/faults` |
| Prometheus (`--profile observability`) | `http://localhost:9090` |
| Grafana (`--profile observability`) | `http://localhost:3000` (`admin` / `admin`) |

### Local Testing & Benchmarks

```bash
# Run unit tests, Spring Modulith boundary check, JSON Schema contract tests
mvn test

# Run full build + Testcontainers PostgreSQL 17 integration tests (requires Docker)
mvn verify

# Flash-sale contention benchmark (100 concurrent VUs vs 10 rooms)
k6 run benchmarks/k6/flash-sale-contention.js

# Steady-state ARI availability read benchmark
k6 run benchmarks/k6/steady-state-reads.js
```

### Verified Test Matrix (GitHub Actions CI)

| Suite | Type | Verified Scope |
| :--- | :--- | :--- |
| `ReservationMathTest` | Unit | Net-delta date shift, oversell math, canonical lock sorting |
| `ChannelRevisionPolicyTest` | Unit | Cancel-before-create tombstones, terminal cancel, duplicate & conflict rules, HMAC |
| `ChannelWebhookControllerTest` | MockMvc | Missing/invalid HMAC → `401`, unknown channel → `404`, valid HMAC → `202 Accepted` |
| `InventoryEventContractTest` | Contract | Validates `inventory.changed.v1` and `rate.changed.v1` envelopes against JSON Schema Draft 2020-12 |
| `ModularityTests` | Architecture | Spring Modulith DAG verification (zero illegal/cyclic dependencies) |
| `BookingConcurrencyIT` | Testcontainers PG 17 | 50-vs-10 concurrency, idempotency replay/`422`, hold conversion, tombstones, force-accept oversell + auto `stop_sell`, net-delta modify, duplicate webhook, `PAYLOAD_CONFLICT`, hold reaper, outbox pruning, `min_los` restriction enforcement, bulk rate upsert + `rate.changed.v1` outbox |
| `KafkaOutboxPipelineIT` | Testcontainers PG 17 + Kafka KRaft | Real booking → `outbox_event` → `OutboxPublisher` → `apache/kafka-native` broker → `KafkaConsumer` |
| `ChannelSyncDispatcherIT` | Testcontainers PG 17 + Resilience4j | Proves Channel B outage opens CB without blocking Channel A (`SYNCED`) & `400` routes immediately to DLQ (`NON_RETRYABLE`, 1 attempt) |
| `DistributionSyncIT` | Testcontainers PG 17 | Burst coalescing, monotonic version fencing, `processed_event` dedup, advisory-locked reconciliation repair & `SKIPPED_STALE` fence |
| `ChannelAdapterRouterTest` | Loopback HTTP | Exact wire formats for Channel A (versioned JSON), B (legacy snake_case, version-blind), C (path-param `seq`) |
| `BackoffPolicyTest` | Unit | Full-jitter exponential backoff cap & retryable vs non-retryable HTTP classification |
| `SimulatorStoreTest` | Unit | Version-fenced Channel A vs version-blind Channel B behavior |

> **Transparency note:** k6 load-benchmark numbers are intentionally not fabricated in this README; follow [docs/testing-and-benchmarking.md](docs/testing-and-benchmarking.md) to record hardware-attributed results under `benchmarks/results/`.

---

## Roadmap / Upcoming Upgrades
- [ ] Run and publish real k6 + Toxiproxy recovery benchmark artifacts (`benchmarks/results/`)
- [ ] Add Pact consumer-driven contract verification tests for Channel A/B/C adapters
- [ ] Add OTLP Tempo distributed tracing dashboard spanning `HTTP → Outbox → Kafka → Worker`
- [ ] Upgrade Spring Boot `3.5.16` baseline → Spring Boot `4.x` / Java 25 LTS
- [ ] Add retention/partitioning jobs for `outbox_event`, `inbound_message`, and `processed_event`
- [ ] Validate Kubernetes manifests on `kind`/`k3d` with PostgreSQL + Kafka Helm charts

---

## Documentation
- [ADR 0001: Modular Monolith & Schema Separation](docs/adr/0001-modular-monolith-and-schema-separation.md)
- [ADR 0002: PostgreSQL Locking Over Redis Locks](docs/adr/0002-postgresql-locking-over-redis-locks.md)
- [ADR 0003: Decoupled Coalescing Channel Dispatcher](docs/adr/0003-decoupled-coalescing-channel-dispatcher.md)
- [ADR 0004: Force-Accept Oversell & Cancel Tombstones](docs/adr/0004-force-accept-oversell-and-tombstones.md)
- [ADR 0005: Spring Boot 3.5 Baseline & Upgrade Path](docs/adr/0005-spring-boot-3-5-baseline-and-upgrade-path.md)
- [Failure Modes & Recovery Playbook](docs/failure-modes.md)
- [Interview Walkthrough Cheat-Sheet](docs/interview-walkthrough.md)
- [AI-Assisted Engineering Log](docs/ai-log.md)
