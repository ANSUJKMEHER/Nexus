# ADR 0003: Decoupled Coalescing Channel Dispatcher

## Status
Accepted

## Context
Calling slow external OTAs directly inside a Kafka consumer listener causes `max.poll.interval.ms` timeouts, consumer rebalance storms, and head-of-line blocking across healthy partners.

## Decision
1. Kafka consumer performs only a fast idempotent upsert into `distribution.channel_sync_state` guarded by `WHERE EXCLUDED.desired_version > desired_version`, then commits offsets immediately.
2. Per-channel async dispatcher pools (virtual threads + Resilience4j CircuitBreaker, RateLimiter, Bulkhead) claim due rows via `FOR UPDATE SKIP LOCKED` and set a short single-flight `lease_until`.
3. DB connection is released **before** the outbound HTTP request.
4. `acked_version` only moves `sync_status` to `SYNCED` when `desired_version == sent_version`.

## Consequence
During a 5-minute Channel A outage with 500 inventory mutations, Channel A receives **1 coalesced push** on recovery instead of 500 wasted retries, while Channels B and C continue unaffected.
