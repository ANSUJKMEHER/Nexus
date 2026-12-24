# Nexus System Architecture

## Design Principles
1. **PostgreSQL owns truth:** Never delegate inventory correctness to distributed cache locks.
2. **Domain-accurate oversell semantics:** Direct requests reject at `available < qty`; externally confirmed OTA bookings force-accept, record `oversell_incident`, and auto-enable `stop_sell`.
3. **At-least-once + monotonic fencing:** Outbox polling, Kafka delivery, and partner pushes operate under at-least-once semantics made safe via `event_id` deduplication and per-`(room_type_id, stay_date)` monotonic `version`.
4. **Failure isolation by default:** Kafka consumer threads never invoke external HTTP APIs. Per-channel async virtual-thread dispatchers apply independent Resilience4j circuit breakers, rate limiters, and bulkheads.
5. **Strict schema ownership:** `core_user` has zero access to `distribution.*` and `dist_user` has zero access to `core.*`.

## End-to-End Write Path
1. Direct client calls `POST /v1/reservations` with `Idempotency-Key`.
2. `IdempotencyService` inserts `IN_PROGRESS` key atomically inside the PostgreSQL transaction.
3. `InventoryService` sorts requested nights by `(room_type_id ASC, stay_date ASC)` and executes conditional `UPDATE core.inventory_day`.
4. `ReservationService` persists `reservation`, `reservation_line`, and append-only `reservation_event`.
5. `OutboxWriter` inserts `inventory.changed.v1` and `reservation.changed.v1` rows carrying W3C `traceparent`.
6. Transaction commits atomically; `IdempotencyService` marks `COMPLETED` with cached HTTP response.
7. `OutboxPublisher` polls `SKIP LOCKED` and publishes to Kafka.
8. `InventoryEventConsumer` in `distribution` deduplicates by `event_id` and coalesces into `distribution.channel_sync_state`.
9. `ChannelSyncDispatcher` leases due rows, releases the DB connection, calls Channel A/B/C adapters, and advances `acked_version`.
