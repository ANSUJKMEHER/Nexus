# Nexus Failure Modes & Recovery Playbook

| Scenario | Trigger | System Behavior | Recovery & Verification |
| :--- | :--- | :--- | :--- |
| **A. Flash-sale contention** | 100 concurrent direct requests for 10 rooms | Conditional SQL `UPDATE` in canonical order `(roomTypeId, stayDate)` | Exactly 10 succeed (`201`), 90 receive `409 INSUFFICIENT_INVENTORY`, zero negative inventory |
| **B. Duplicate OTA webhook** | Same `externalEventId` sent multiple times | `UNIQUE (channel_id, external_event_id)` in `core.inbound_message` | Returns `202 Accepted` (`duplicate: true`); exactly 1 logical reservation |
| **C. Cancel before Create** | `CANCEL (rev 3)` arrives before `CREATE (rev 1)` | Creates terminal tombstone in `core.channel_reservation` (`reservation_id = NULL`) | Late `CREATE` marked `STALE_IGNORED`; room never double-booked or zombie-revived |
| **D. Single-channel outage** | Toggle Channel A offline in Chaos Console | Resilience4j CB opens on Channel A; Channels B & C unaffected; updates coalesce in `channel_sync_state` | Restore Channel A → CB probes `HALF_OPEN` → pushes single latest `desired_version` |
| **E. Kafka outage** | Stop Kafka / Toxiproxy blackhole | `core` keeps committing bookings + `outbox_event` rows (`PENDING`) | Restore Kafka → `OutboxPublisher` drains backlog safely; idempotent consumer converges |
| **F. Inventory drift** | Corrupt Channel B inventory via `/v1/sim/drift` | Advisory-locked reconciliation compares Core snapshot vs simulator | Detects mismatch, fences against stale overwrite, re-queues repair push |
| **G. External oversell** | OTA sends booking exceeding available stock | Force-accepted into `confirmed_channel`; `physicalNetQty < 0` | Creates `OPEN` `oversell_incident` + sets `stop_sell = TRUE` + broadcasts urgent update |
