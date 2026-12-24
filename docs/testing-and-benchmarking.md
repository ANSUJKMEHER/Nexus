# Testing & Benchmarking Methodology

## Verified Automated Suites (GitHub Actions CI)
All unit, architectural, contract, and Testcontainers PostgreSQL 17 integration suites execute on every push via `mvn -B verify`:

- **Unit tests:** `ReservationMathTest`, `ChannelRevisionPolicyTest`, `ChannelWebhookControllerTest`, `BackoffPolicyTest`, `SimulatorStoreTest`
- **Architecture boundary test:** `ModularityTests` (Spring Modulith DAG check)
- **Contract test:** `InventoryEventContractTest` (JSON Schema Draft 2020-12 validation against `contracts/schemas/inventory-changed-v1.schema.json`)
- **Real PostgreSQL 17 Integration Tests (Testcontainers + Failsafe):**
  - `BookingConcurrencyIT` — 50-vs-10 concurrency, idempotency replay & `422` hash mismatch, hold conversion & double-consumption prevention, cancel-before-create tombstone, force-accept OTA oversell + auto `stop_sell`, direct modification net-delta, duplicate webhook dedup, `PAYLOAD_CONFLICT` detection, hold expiry reaper, and outbox retention pruning.
  - `DistributionSyncIT` — burst coalescing, monotonic version fencing, and `processed_event` deduplication.

## k6 Benchmark Protocol (Run Locally or on AWS VM)
Do not publish numbers without recording:
1. **Hardware:** instance type / CPU model, vCPUs, RAM, storage class.
2. **Dataset:** default seed = 2 properties, 3 room types, 90-day horizon (`270` `inventory_day` rows). For scale tests, expand horizon/properties explicitly.
3. **Warm-up:** 60s ramp before recording p50/p95/p99 latency and RPS.
4. **Repeatability:** 3 runs per profile; commit raw JSON summaries (`k6 run --summary-export=benchmarks/results/<name>.json ...`).

```bash
# Scenario A: 100 concurrent VUs hammering 1 room-type + date
k6 run benchmarks/k6/flash-sale-contention.js

# Mixed steady-state availability read baseline
k6 run benchmarks/k6/steady-state-reads.js
```
