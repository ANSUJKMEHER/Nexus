package com.nexus.core.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;

/**
 * PostgreSQL-backed idempotency key ledger.
 * Distinguishes:
 * - COMPLETED + matching hash -> replay stored response
 * - COMPLETED + mismatched hash -> 422 Unprocessable Entity (client key reuse bug)
 * - IN_PROGRESS -> 409 Conflict (concurrent duplicate request)
 */
@Service
public class IdempotencyService {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;

    public IdempotencyService(JdbcClient jdbc, ObjectMapper mapper, Clock clock) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
    }

    public record CachedResponse(int status, String bodyJson) {}

    public Optional<CachedResponse> claimOrReplay(String scope, String key, String requestHash) {
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        Instant expiresAt = now.plus(Duration.ofHours(24));
        try {
            jdbc.sql("""
                    INSERT INTO core.idempotency_key (scope, idem_key, request_hash, status, created_at, expires_at)
                    VALUES (:scope, :key, :hash, 'IN_PROGRESS', :now, :exp)
                    """)
                    .param("scope", scope)
                    .param("key", key)
                    .param("hash", requestHash)
                    .param("now", Timestamp.from(now))
                    .param("exp", Timestamp.from(expiresAt))
                    .update();
            return Optional.empty();
        } catch (DuplicateKeyException dup) {
            var existing = jdbc.sql("""
                    SELECT request_hash, status, response_status, response_body::text AS body_text
                    FROM core.idempotency_key
                    WHERE scope = :scope AND idem_key = :key
                    """)
                    .param("scope", scope)
                    .param("key", key)
                    .query((rs, rowNum) -> new ExistingKey(
                            rs.getString("request_hash"),
                            rs.getString("status"),
                            (Integer) rs.getObject("response_status"),
                            rs.getString("body_text")))
                    .single();

            if (!existing.requestHash().equals(requestHash)) {
                throw NexusException.unprocessable("IDEMPOTENCY_HASH_MISMATCH",
                        "Idempotency-Key was already used with a different request payload.");
            }
            if ("IN_PROGRESS".equals(existing.status())) {
                throw NexusException.conflict("IDEMPOTENCY_IN_PROGRESS",
                        "A request with this Idempotency-Key is currently executing.");
            }
            return Optional.of(new CachedResponse(existing.responseStatus(), existing.bodyText()));
        }
    }

    public void complete(String scope, String key, int httpStatus, Object responseBody) {
        if (key == null || key.isBlank()) {
            return;
        }
        try {
            String json = mapper.writeValueAsString(responseBody);
            jdbc.sql("""
                    UPDATE core.idempotency_key
                    SET status = 'COMPLETED', response_status = :status, response_body = CAST(:body AS jsonb)
                    WHERE scope = :scope AND idem_key = :key
                    """)
                    .param("status", httpStatus)
                    .param("body", json)
                    .param("scope", scope)
                    .param("key", key)
                    .update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize idempotency response", e);
        }
    }

    public static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public String hashObject(Object value) {
        try {
            return sha256(mapper.writeValueAsString(value));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to hash request payload", e);
        }
    }

    private record ExistingKey(String requestHash, String status, Integer responseStatus, String bodyText) {}
}
