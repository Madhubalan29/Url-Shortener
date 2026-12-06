package com.urlshortener.controller;

import com.urlshortener.dto.AnalyticsResponse;
import com.urlshortener.model.ApiKey;
import com.urlshortener.service.AnalyticsService;
import com.urlshortener.service.UrlService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/analytics")
@RequiredArgsConstructor
@Tag(name = "Analytics", description = "Click analytics for shortened URLs")
public class AnalyticsController {

    private final AnalyticsService analyticsService;
    private final UrlService urlService;

    /**
     * Get analytics for a short code — ownership-scoped.
     *
     * 404 (not 403) for codes the caller doesn't own, same reasoning as
     * {@code UrlController.getUrlDetails}: a 403 would let an attacker with
     * one valid key enumerate every short code in the system.
     */
    @GetMapping("/{shortCode}")
    @Operation(summary = "Get analytics", description = "Get click analytics for a URL you own")
    public ResponseEntity<AnalyticsResponse> getAnalytics(
            @PathVariable String shortCode,
            HttpServletRequest request) {

        ApiKey apiKey = (ApiKey) request.getAttribute("resolvedApiKey");
        if (!urlService.isOwnedBy(shortCode, apiKey.getId())) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(analyticsService.getAnalytics(shortCode));
    }
}
