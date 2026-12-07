package com.urlshortener.repository;

import com.urlshortener.model.ApiKey;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface ApiKeyRepository extends JpaRepository<ApiKey, UUID> {

    /**
     * Lookup by hex-encoded SHA-256 hash of the raw API key.
     * The raw key never reaches the database.
     */
    Optional<ApiKey> findByKeyHashAndIsActiveTrue(String keyHash);
}
