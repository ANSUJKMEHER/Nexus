package com.nexus.core.ingestion;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Constant-time HMAC-SHA256 webhook signature verifier with timestamp replay window protection.
 */
public final class WebhookSignatureVerifier {
    private WebhookSignatureVerifier() {}

    public static String sign(String secret, long epochSeconds, String rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] payload = (epochSeconds + "." + rawBody).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(mac.doFinal(payload));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 signature", e);
        }
    }

    public static boolean verify(String secret, String timestampHeader, String signatureHeader,
                                 String rawBody, Instant now, long maxSkewSeconds) {
        if (secret == null || secret.isBlank() || timestampHeader == null || signatureHeader == null) {
            return false;
        }
        long epoch;
        try {
            epoch = Long.parseLong(timestampHeader.trim());
        } catch (NumberFormatException e) {
            return false;
        }
        long skew = Math.abs(now.getEpochSecond() - epoch);
        if (skew > maxSkewSeconds) {
            return false;
        }
        String expected = sign(secret, epoch, rawBody);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signatureHeader.trim().toLowerCase().getBytes(StandardCharsets.UTF_8));
    }
}
