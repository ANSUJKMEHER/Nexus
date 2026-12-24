package com.nexus.distribution.sync;

import com.nexus.distribution.channel.ChannelAdapterRouter;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

import static org.junit.jupiter.api.Assertions.*;

class BackoffPolicyTest {

    @Test
    void jitteredBackoffStaysBoundedWithinCap() {
        for (int attempt = 1; attempt <= 10; attempt++) {
            long cap = BackoffPolicy.computeMaxCapMillis(attempt);
            long delay = BackoffPolicy.computeJitteredDelayMillis(attempt);
            assertTrue(delay >= cap / 2, "delay should be >= half cap");
            assertTrue(delay <= cap, "delay should be <= cap");
            assertTrue(cap <= 60_000L, "cap must never exceed 60s");
        }
    }

    @Test
    void classifiesRetryableVsNonRetryableHttpErrors() {
        assertTrue(ChannelAdapterRouter.isNonRetryable(
                HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "bad", null, null, null)));
        assertFalse(ChannelAdapterRouter.isNonRetryable(
                HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "429", null, null, null)));
        assertFalse(ChannelAdapterRouter.isNonRetryable(
                HttpClientErrorException.create(HttpStatus.REQUEST_TIMEOUT, "408", null, null, null)));
        assertFalse(ChannelAdapterRouter.isNonRetryable(new RuntimeException("connection reset")));
    }
}
