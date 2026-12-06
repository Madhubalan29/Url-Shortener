package com.urlshortener.dto;

import jakarta.validation.constraints.*;
import lombok.*;
import org.hibernate.validator.constraints.URL;

/**
 * Request body for `POST /api/v1/shorten`.
 *
 * Constraints here translate into 400 responses via GlobalExceptionHandler's
 * validation handler, instead of the 500 we used to get when Postgres
 * rejected a 100k-char URL or an insane TTL.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ShortenRequest {

    @NotBlank(message = "longUrl is required")
    @Size(max = 2048, message = "longUrl must be at most 2048 characters")
    // Only http/https — `file:`, `javascript:`, `ftp:`, data URIs etc are rejected.
    // @URL also runs; it checks structural validity but accepts other schemes.
    @Pattern(
        regexp = "^https?://.+",
        flags = Pattern.Flag.CASE_INSENSITIVE,
        message = "longUrl must start with http:// or https://"
    )
    @URL(message = "longUrl must be a valid URL")
    private String longUrl;

    /**
     * Optional custom alias. If present must match the column size and the
     * Nginx short-code regex ([A-Za-z0-9]{3,10}); UrlService also rejects
     * a small set of reserved words so a caller can't take over
     * `/api`, `/swagger`, `/v3`, `/health`.
     */
    @Pattern(
        regexp = "^[A-Za-z0-9]{3,10}$",
        message = "customAlias must be 3–10 characters, letters and digits only"
    )
    private String customAlias;

    /**
     * Optional TTL in days. Server caps at 10 years so a bogus
     * `Integer.MAX_VALUE` doesn't trip Postgres' timestamp range and
     * come back as a 500.
     */
    @Min(value = 1, message = "ttlDays must be at least 1")
    @Max(value = 3650, message = "ttlDays must be at most 3650")
    private Integer ttlDays;
}
