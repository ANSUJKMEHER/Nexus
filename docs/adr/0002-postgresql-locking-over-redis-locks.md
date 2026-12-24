# ADR 0002: PostgreSQL Conditional Locking Over Redis Distributed Locks

## Status
Accepted

## Context
Multi-night hotel reservations must never oversell under concurrent flash-sale traffic. Teams sometimes reach for Redis locks (`Redlock`) as a primary lock manager.

## Decision
Keep PostgreSQL as the **single source of truth** using `READ COMMITTED` transactions, canonical row locking order `(room_type_id ASC, stay_date ASC)`, conditional `UPDATE ... WHERE (...) >= :qty`, and durable `idempotency_key` rows.

## Why Not Redis Locks?
- Redis lock leases can expire during GC pauses, allowing dual writes unless paired with fencing tokens validated by PostgreSQL anyway.
- Adds an extra failure mode and split-brain surface with no correctness benefit.
- `READ COMMITTED` + conditional row updates also avoid `SERIALIZABLE` retry storms under heavy single-room contention.
