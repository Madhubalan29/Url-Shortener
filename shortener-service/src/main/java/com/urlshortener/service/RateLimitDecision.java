package com.urlshortener.service;

/**
 * Result of a token-bucket check.
 *
 * {@link #allowed} is true when a token was deducted.
 * {@link #retryAfterSeconds} is the integer seconds until the next full
 * token is available — meaningful only when {@code allowed == false}.
 * {@link #remainingTokens} is the integer floor of the tokens left
 * AFTER this check (so an allowed caller sees capacity-1 on the first
 * request through an empty bucket).
 */
public record RateLimitDecision(boolean allowed, long retryAfterSeconds, long remainingTokens) {

    public static RateLimitDecision allowed(long remaining) {
        return new RateLimitDecision(true, 0, remaining);
    }

    public static RateLimitDecision denied(long retryAfterSeconds) {
        return new RateLimitDecision(false, Math.max(1, retryAfterSeconds), 0);
    }
}
