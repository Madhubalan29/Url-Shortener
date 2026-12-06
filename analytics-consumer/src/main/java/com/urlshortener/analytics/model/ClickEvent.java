package com.urlshortener.analytics.model;

import lombok.*;
import java.time.Instant;
import java.util.UUID;

/**
 * Kafka click event DTO — must match the producer's ClickEvent.
 * eventId is Fix 5's idempotency key; see shortener-service for the
 * rationale.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ClickEvent {

    private UUID eventId;
    private String shortCode;
    private Instant clickedAt;
    private String ipAddress;
    private String userAgent;
    private String referrer;
}
