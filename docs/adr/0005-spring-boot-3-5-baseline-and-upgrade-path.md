# ADR 0005: Spring Boot 3.5.16 Baseline & Upgrade Path to Spring Boot 4.x / Java 25

## Status
Accepted

## Context
As of late 2026, Spring Boot 4.x (Spring Framework 7 / Jakarta EE 11) and Java 25 LTS are available, while Spring Boot `3.5.16` is the final open-source maintenance patch of the 3.x generation.

## Decision
Start Nexus on **Java 21 LTS + Spring Boot `3.5.16` + Spring Modulith `1.4.14` + Resilience4j `2.3.0`** for maximum ecosystem stability, predictable Testcontainers/SpringDoc compatibility, and broad enterprise hiring alignment (`Java 17+` requirements).

## Planned Upgrade Path
1. Keep Resilience4j isolated inside `distribution` so migrating retry/concurrency controls to Spring Framework 7's native `@Retryable` / `@ConcurrencyLimit` requires touching only one module.
2. Upgrade `spring-boot-starter-parent` → `4.2.x`, `spring-modulith` → `2.2.x`, `springdoc` → `3.x`, and JDK → `25 LTS` as a dedicated upgrade PR once full e2e chaos suites are green.
