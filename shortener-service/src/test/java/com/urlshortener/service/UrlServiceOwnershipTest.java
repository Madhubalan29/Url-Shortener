package com.urlshortener.service;

import com.urlshortener.model.UrlMapping;
import com.urlshortener.repository.UrlMappingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("UrlService ownership gating — Fix 1 regression tests")
class UrlServiceOwnershipTest {

    @Mock private UrlMappingRepository urlMappingRepository;
    @Mock private CacheService cacheService;
    @Mock private AnalyticsProducer analyticsProducer;

    @InjectMocks private UrlService urlService;

    private UUID keyA;
    private UUID keyB;

    @BeforeEach
    void setUp() {
        keyA = UUID.randomUUID();
        keyB = UUID.randomUUID();
    }

    @Test
    @DisplayName("getUrlDetailsForOwner: key B asking for key A's link returns empty (→ 404)")
    void detailsHiddenFromOtherOwner() {
        when(urlMappingRepository.findByShortCodeAndIsActiveTrue("abcd")).thenReturn(Optional.of(
                UrlMapping.builder().shortCode("abcd").longUrl("https://example.com")
                        .apiKeyId(keyA).isActive(true).build()));

        Optional<?> asOwner = urlService.getUrlDetailsForOwner("abcd", keyA);
        Optional<?> asStranger = urlService.getUrlDetailsForOwner("abcd", keyB);

        assertTrue(asOwner.isPresent(), "owner should see their own link");
        assertTrue(asStranger.isEmpty(),  "non-owner must not be able to tell the code exists");
    }

    @Test
    @DisplayName("getUrlDetailsForOwner: missing short code is indistinguishable from not-owned")
    void detailsMissingLooksTheSameAsNotOwned() {
        when(urlMappingRepository.findByShortCodeAndIsActiveTrue("nope")).thenReturn(Optional.empty());

        assertTrue(urlService.getUrlDetailsForOwner("nope", keyA).isEmpty(),
                "a missing code must give the same answer shape as 'exists but not yours'");
    }

    @Test
    @DisplayName("isOwnedBy: returns true only for the real owner")
    void isOwnedByAnswersBoth() {
        when(urlMappingRepository.findByShortCodeAndIsActiveTrue("abcd")).thenReturn(Optional.of(
                UrlMapping.builder().shortCode("abcd").apiKeyId(keyA).isActive(true).build()));

        assertTrue(urlService.isOwnedBy("abcd", keyA));
        assertFalse(urlService.isOwnedBy("abcd", keyB));
    }

    @Test
    @DisplayName("isOwnedBy: unknown code → false")
    void isOwnedByUnknown() {
        when(urlMappingRepository.findByShortCodeAndIsActiveTrue("ghost")).thenReturn(Optional.empty());

        assertFalse(urlService.isOwnedBy("ghost", keyA));
    }
}
