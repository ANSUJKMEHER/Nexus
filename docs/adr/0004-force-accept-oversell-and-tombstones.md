# ADR 0004: Force-Accept External OTA Bookings & Cancel-Before-Create Tombstones

## Status
Accepted

## Context
Real hospitality distribution cannot reject an already-confirmed OTA reservation simply because local availability hit zero—the guest already paid the partner and holds a confirmation number. Additionally, webhook deliveries arrive out of order (e.g., `CANCEL` rev 3 before `CREATE` rev 1).

## Decision
1. Omit naive `CHECK (available >= 0)` on `core.inventory_day`. Direct bookings enforce availability conditionally in SQL; channel ingestion **force-accepts**, pushes `physicalNetQty` negative, records an `oversell_incident`, and auto-enables `stop_sell = TRUE` in the same transaction.
2. Allow `core.channel_reservation.reservation_id` to be `NULL` so an early `CANCEL` inserts a terminal tombstone (`status = 'CANCELLED', highest_revision = 3`). Any late `CREATE (rev 1)` is ignored as stale and never revives the booking.
3. Flag same-revision, different-hash payloads as `PAYLOAD_CONFLICT` incidents rather than silently dropping data.
