package com.urlshortener.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * SHA-256 → lowercase hex. Used by the API-key auth path (compute the hash
 * of the incoming header to compare against the stored `key_hash`) and by
 * the key-creation endpoint (compute the hash to store).
 *
 * SHA-256 is intentional over bcrypt / argon2:
 *   - Keys are high-entropy random UUIDs, not low-entropy passwords, so
 *     a slow KDF buys nothing — an attacker with a DB dump cannot shortcut
 *     to the raw key without ~2^128 work.
 *   - Lookup happens on EVERY authenticated request. A slow KDF here is
 *     a self-DoS.
 * Matches the migration's `encode(digest(api_key, 'sha256'), 'hex')`.
 */
public final class ApiKeyHasher {

    private ApiKeyHasher() { /* utility */ }

    public static String sha256Hex(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // Every JRE ships SHA-256. If it ever isn't, we want the loud failure.
            throw new IllegalStateException("SHA-256 unavailable in this JVM", e);
        }
    }
}
