package com.urlshortener.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("ApiKeyHasher")
class ApiKeyHasherTest {

    @Test
    @DisplayName("Produces the lowercase hex of sha256, length 64")
    void matchesKnownVector() {
        // "abc" → ba7816bf... is a canonical NIST sha256 test vector. If this
        // regresses, something has swapped the hash function.
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                ApiKeyHasher.sha256Hex("abc"));
    }

    @Test
    @DisplayName("Output is the same shape the V3 Flyway migration writes")
    void shapeMatchesMigration() {
        String hex = ApiKeyHasher.sha256Hex("usk_deadbeef");
        assertEquals(64, hex.length());
        assertTrue(hex.matches("[0-9a-f]{64}"),
                "Postgres `encode(digest(...),'hex')` gives lowercase hex; Java must match");
    }

    @Test
    @DisplayName("null → null (lets callers handle missing input)")
    void nullStaysNull() {
        assertNull(ApiKeyHasher.sha256Hex(null));
    }
}
