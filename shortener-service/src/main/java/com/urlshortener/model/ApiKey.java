package com.urlshortener.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "api_keys")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ApiKey {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    /**
     * SHA-256 of the raw key, hex-encoded (64 chars). The raw key is only
     * ever available at creation time; everywhere else — on every request,
     * in logs, in DB dumps — this is what we handle.
     */
    @Column(name = "key_hash", nullable = false, unique = true, length = 64)
    private String keyHash;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Column(name = "rate_limit", nullable = false)
    @Builder.Default
    private Integer rateLimit = 100;

    @Column(name = "created_at", nullable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Column(name = "is_active", nullable = false)
    @Builder.Default
    private Boolean isActive = true;
}
