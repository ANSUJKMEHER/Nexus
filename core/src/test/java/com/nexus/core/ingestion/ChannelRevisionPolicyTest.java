package com.nexus.core.ingestion;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class ChannelRevisionPolicyTest {

    @Test
    void cancelBeforeCreateCreatesTombstoneAndLateCreateIsIgnored() {
        var first = ChannelRevisionPolicy.evaluate(
                ChannelRevisionPolicy.ExistingStatus.NONE, 0, null,
                ChannelRevisionPolicy.IncomingType.CANCEL, 3, "hash-cancel");
        assertEquals(ChannelRevisionPolicy.Decision.CREATE_CANCEL_TOMBSTONE, first);

        var lateCreate = ChannelRevisionPolicy.evaluate(
                ChannelRevisionPolicy.ExistingStatus.CANCELLED, 3, "hash-cancel",
                ChannelRevisionPolicy.IncomingType.CREATE, 1, "hash-create");
        assertEquals(ChannelRevisionPolicy.Decision.IGNORE_STALE, lateCreate);
    }

    @Test
    void cancelledStateIsTerminalEvenWithHigherRevisionModify() {
        var decision = ChannelRevisionPolicy.evaluate(
                ChannelRevisionPolicy.ExistingStatus.CANCELLED, 2, "hash-cancel",
                ChannelRevisionPolicy.IncomingType.MODIFY, 5, "hash-mod");
        assertEquals(ChannelRevisionPolicy.Decision.IGNORE_STALE, decision);
    }

    @Test
    void duplicateSameRevisionSamePayloadIsIgnored() {
        var decision = ChannelRevisionPolicy.evaluate(
                ChannelRevisionPolicy.ExistingStatus.ACTIVE, 2, "same-hash",
                ChannelRevisionPolicy.IncomingType.MODIFY, 2, "same-hash");
        assertEquals(ChannelRevisionPolicy.Decision.IGNORE_DUPLICATE_SAME_PAYLOAD, decision);
    }

    @Test
    void sameRevisionDifferentPayloadFlagsConflict() {
        var decision = ChannelRevisionPolicy.evaluate(
                ChannelRevisionPolicy.ExistingStatus.ACTIVE, 2, "hash-a",
                ChannelRevisionPolicy.IncomingType.MODIFY, 2, "hash-b");
        assertEquals(ChannelRevisionPolicy.Decision.FLAG_CONFLICT_SAME_REVISION, decision);
    }

    @Test
    void webhookSignatureRejectsExpiredOrTamperedPayloads() {
        Instant now = Instant.ofEpochSecond(1_700_000_000L);
        String body = "{\"externalEventId\":\"e1\"}";
        String sig = WebhookSignatureVerifier.sign("top-secret", now.getEpochSecond(), body);

        assertTrue(WebhookSignatureVerifier.verify("top-secret", String.valueOf(now.getEpochSecond()), sig, body, now, 300));
        assertFalse(WebhookSignatureVerifier.verify("top-secret", String.valueOf(now.getEpochSecond()), sig, body + " ", now, 300));
        assertFalse(WebhookSignatureVerifier.verify("wrong-secret", String.valueOf(now.getEpochSecond()), sig, body, now, 300));
        assertFalse(WebhookSignatureVerifier.verify("top-secret", String.valueOf(now.getEpochSecond() - 600),
                WebhookSignatureVerifier.sign("top-secret", now.getEpochSecond() - 600, body), body, now, 300));
    }
}
