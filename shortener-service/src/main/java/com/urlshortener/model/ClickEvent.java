package com.urlshortener.model;

import lombok.*;
import java.time.Instant;
import java.util.UUID;

/**
 * DTO for Kafka click events. Serialised as JSON to the `url-clicks` topic.
 *
 * {@code eventId} is Fix 5's idempotency key: it's generated when the click
 * is observed (not when it's consumed) so a Kafka redelivery after a
 * crash-and-restart carries the same id as the original send, and the
 * consumer's `ON CONFLICT (event_id) DO NOTHING` can collapse the duplicate.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ClickEvent {

    /** Idempotency key. Required — producer refuses to send a null. */
    private UUID eventId;

    private String shortCode;
    private Instant clickedAt;
    private String ipAddress;
    private String userAgent;
    private String referrer;
}
