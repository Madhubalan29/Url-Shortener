package com.urlshortener.repository;

import com.urlshortener.model.UrlMapping;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface UrlMappingRepository extends JpaRepository<UrlMapping, Long> {

    Optional<UrlMapping> findByShortCodeAndIsActiveTrue(String shortCode);

    boolean existsByShortCode(String shortCode);

    Page<UrlMapping> findByApiKeyIdAndIsActiveTrueOrderByCreatedAtDesc(UUID apiKeyId, Pageable pageable);

    @Modifying
    @Query("UPDATE UrlMapping u SET u.clickCount = u.clickCount + :count WHERE u.shortCode = :shortCode")
    void incrementClickCount(@Param("shortCode") String shortCode, @Param("count") long count);

    @Modifying
    @Query("UPDATE UrlMapping u SET u.isActive = false WHERE u.expiresAt IS NOT NULL AND u.expiresAt < :now AND u.isActive = true")
    int deactivateExpiredUrls(@Param("now") Instant now);

    /**
     * Race-safe insert used by the shorten endpoint.
     *
     * The previous code did `existsByShortCode(..)` then `save(..)` — a
     * textbook check-then-act race: two parallel requests for the same
     * alias both see "free", one wins the unique index, the other returns
     * HTTP 500.
     *
     * With `ON CONFLICT (short_code) DO NOTHING` the race moves into the
     * database, which resolves it with the unique index. We get back the
     * affected-row count — 1 means the row we inserted, 0 means somebody
     * else won. The caller uses that to decide: alias → 409, random → retry.
     *
     * Native query so we can use Postgres' ON CONFLICT (JPQL has no
     * equivalent). Modifying + clearAutomatically so the persistence
     * context doesn't silently return the stale read.
     */
    @Modifying(clearAutomatically = true)
    @Query(value = """
        INSERT INTO url_mappings
            (short_code, long_url, created_at, expires_at, click_count, is_active, api_key_id)
        VALUES
            (:shortCode, :longUrl, :createdAt, :expiresAt, 0, TRUE, :apiKeyId)
        ON CONFLICT (short_code) DO NOTHING
        """, nativeQuery = true)
    int insertIfAbsent(
            @Param("shortCode") String shortCode,
            @Param("longUrl") String longUrl,
            @Param("createdAt") Instant createdAt,
            @Param("expiresAt") Instant expiresAt,
            @Param("apiKeyId") UUID apiKeyId
    );
}
