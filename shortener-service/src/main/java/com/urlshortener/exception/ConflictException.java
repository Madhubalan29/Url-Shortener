package com.urlshortener.exception;

/**
 * Thrown when an insert would violate a uniqueness constraint we can map
 * to a 409 Conflict (e.g. a custom alias that another writer just took).
 * Distinct from {@link IllegalArgumentException} (→ 400) because the
 * request itself was well-formed; it just lost a race.
 */
public class ConflictException extends RuntimeException {
    public ConflictException(String message) {
        super(message);
    }
}
