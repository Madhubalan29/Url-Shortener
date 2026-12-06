package com.urlshortener.analytics.repository;

import com.urlshortener.analytics.model.ClickAnalytics;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.UUID;

@Repository
public interface ClickAnalyticsRepository extends JpaRepository<ClickAnalytics, Long> {

    /**
     * Insert-or-ignore on event_id. Returns 1 when the row was actually
     * written, 0 when the event_id already existed (duplicate delivery).
     * The caller uses that return value to decide whether to also bump
     * url_mappings.click_count — a duplicate must NOT double-count.
     *
     * Native query because JPA has no ON CONFLICT equivalent. Columns
     * listed explicitly so a future JPA entity change doesn't silently
     * break this path.
     */
    @Modifying(clearAutomatically = true)
    @Query(value = """
        INSERT INTO click_analytics
            (event_id, short_code, clicked_at, ip_address, user_agent, referrer, device_type)
        VALUES
            (:eventId, :shortCode, :clickedAt, :ipAddress, :userAgent, :referrer, :deviceType)
        ON CONFLICT (event_id) DO NOTHING
        """, nativeQuery = true)
    int insertIfAbsent(
            @Param("eventId") UUID eventId,
            @Param("shortCode") String shortCode,
            @Param("clickedAt") Instant clickedAt,
            @Param("ipAddress") String ipAddress,
            @Param("userAgent") String userAgent,
            @Param("referrer") String referrer,
            @Param("deviceType") String deviceType
    );

    @Modifying
    @Query(value = "UPDATE url_mappings SET click_count = click_count + :count WHERE short_code = :shortCode",
           nativeQuery = true)
    void incrementClickCount(@Param("shortCode") String shortCode, @Param("count") long count);
}
