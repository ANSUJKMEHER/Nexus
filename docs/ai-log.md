# AI-Assisted Engineering Log (`docs/ai-log.md`)

This document tracks key architectural catches, trade-off refinements, and validation checks applied during AI-assisted development of Nexus.

## Notable Engineering Catches

1. **Oversell Constraint Trap (Catch during design review)**
   - *Initial naive idea:* Add `CHECK (available >= 0)` directly on `inventory_day`.
   - *Why it fails:* Externally confirmed OTA bookings cannot be rolled back; rejecting them silently loses paid guest reservations.
   - *Fix applied:* Split `total_sellable`, `confirmed_direct`, `confirmed_channel`, `held_qty`, and `overbooking_limit`; enforce non-negative availability conditionally on direct bookings only, force-accept channel bookings, record `oversell_incident`, and auto-enable `stop_sell = TRUE`.

2. **Cancel-Before-Create Zombie Booking**
   - *Initial naive idea:* Skip unknown `CANCEL` webhooks when no reservation row exists.
   - *Why it fails:* When the delayed `CREATE (rev 1)` arrives later, it revives a cancelled reservation and consumes inventory.
   - *Fix applied:* Added nullable `reservation_id` tombstone support in `core.channel_reservation` + pure `ChannelRevisionPolicy` unit-tested across permutations.

3. **Blocking Kafka Consumer Rebalance Storm**
   - *Initial naive idea:* Call partner REST endpoints with Resilience4j retries inside `@KafkaListener`.
   - *Why it fails:* Slow partners exceed `max.poll.interval.ms`, trigger group rebalances, and block healthy channels.
   - *Fix applied:* Decoupled Kafka ingestion (fast coalescing upsert into `distribution.channel_sync_state`) from isolated per-channel async virtual-thread dispatchers using `FOR UPDATE SKIP LOCKED` + single-flight `lease_until`.

4. **Shared-Database Distributed Monolith Risk**
   - *Initial naive idea:* Let `core` and `distribution` read/write the same PostgreSQL tables.
   - *Fix applied:* Separated into `core` (`core_user`) and `distribution` (`dist_user`) schemas with `REVOKE ALL` cross-schema grants (`deploy/postgres/init-roles.sql`) and an authenticated `/internal/v1/inventory-snapshot` API for reconciliation.

5. **Outbox Commit-Order Anomaly**
   - *Why it matters:* Concurrent PostgreSQL transactions can commit out of `created_at`/sequence order.
   - *Fix applied:* Every `inventory.changed.v1` event carries a strictly monotonic per-`(roomTypeId, stayDate)` `version`, making out-of-order outbox or Kafka delivery harmless.

6. **PostgreSQL `25P02` Aborted-Transaction Bug Caught by Real Testcontainers CI**
   - *Bug in v0.1:* `IdempotencyService.claimOrReplay` caught Spring's `DuplicateKeyException` after an `INSERT` and immediately issued a `SELECT` inside the same PostgreSQL transaction.
   - *Why it failed:* Unlike MySQL/Oracle, PostgreSQL transitions the entire transaction block into `aborted` (`SQLSTATE 25P02`) upon any constraint error — causing the follow-up `SELECT` to fail until rollback.
   - *Fix applied:* Replaced `try/catch` with `INSERT ... ON CONFLICT (scope, idem_key) DO NOTHING` and checked row count `== 1`, verified green by `BookingConcurrencyIT` on PostgreSQL 17 Testcontainers in GitHub Actions CI.

7. **Least-Privilege `42501` Catch in Live Docker Compose E2E CI**
   - *Bug:* `V1__init_core_schema.sql` and `V1__init_distribution_schema.sql` began with `CREATE SCHEMA IF NOT EXISTS ...`. Even though `deploy/postgres/init-roles.sql` had already created both schemas, PostgreSQL checks `CREATE` privilege on the **database** before checking existence — failing startup for least-privilege users `core_user` and `dist_user`.
   - *Fix applied:* Removed `CREATE SCHEMA IF NOT EXISTS` from both Flyway `V1` scripts so least-privilege roles only need `USAGE, CREATE` on their own schema (`init-roles.sql`).
