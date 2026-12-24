package com.nexus.distribution.sync;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Exponential backoff with full jitter to avoid retry storms when a failed OTA recovers.
 */
public final class BackoffPolicy {
    private static final long BASE_MILLIS = 1_000L;
    private static final long MAX_MILLIS = 60_000L;

    private BackoffPolicy() {}

    public static long computeJitteredDelayMillis(int attemptCount) {
        long exp = BASE_MILLIS * (1L << Math.min(Math.max(0, attemptCount - 1), 10));
        long capped = Math.min(exp, MAX_MILLIS);
        long half = capped / 2;
        return half + ThreadLocalRandom.current().nextLong(Math.max(1, capped - half));
    }

    public static long computeMaxCapMillis(int attemptCount) {
        long exp = BASE_MILLIS * (1L << Math.min(Math.max(0, attemptCount - 1), 10));
        return Math.min(exp, MAX_MILLIS);
    }
}
