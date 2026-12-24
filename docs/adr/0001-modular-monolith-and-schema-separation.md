# ADR 0001: Modular Monolith Core + Isolated Schema Distribution Worker

## Status
Accepted

## Context
Hospitality ARI distribution requires strong transactional consistency for authoritative inventory and reservations, while external OTA communication is slow, flaky, rate-limited, and heterogeneous.

## Decision
1. Build `core` as a Spring Boot **modular monolith** (`catalog`, `inventory`, `reservation`, `ingestion`, `outbox`) validated by Spring Modulith.
2. Run `distribution` as a **separate Spring Boot worker** so slow partners never starve core booking threads or DB connection pools.
3. Enforce **strict PostgreSQL schema isolation**: `core` owns `core.*` (`core_user`), `distribution` owns `distribution.*` (`dist_user`). No shared JPA entities or cross-schema writes. Reconciliation fetches authoritative snapshots via an authenticated internal HTTP API.

## Trade-offs & Cost
- Avoids microservices network hops and 2PC across inventory/reservation writes.
- Lower operational cost than 8+ independent services on Kubernetes.
- Slightly more boilerplate for internal snapshot API vs. cross-schema SQL, repaid immediately by clean service independence and independent scaling.
