package com.urlshortener.analytics.consumer;

import com.urlshortener.analytics.model.ClickAnalytics;
import com.urlshortener.analytics.model.ClickEvent;
import com.urlshortener.analytics.repository.ClickAnalyticsRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Kafka consumer that processes click events and persists analytics.
 *
 * Design decisions:
 * - Single-event listener today; a batch variant is drafted in the git history.
 * - Device detection: parses User-Agent to extract device type.
 * - Click count update: increments the denormalised click_count on url_mappings.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ClickEventConsumer {

    private final ClickAnalyticsRepository clickAnalyticsRepository;

    @KafkaListener(
        topics = "${app.kafka.click-topic}",
        groupId = "${spring.kafka.consumer.group-id}",
        containerFactory = "kafkaListenerContainerFactory"
    )
    @Transactional
    public void consumeClickEvent(ClickEvent event) {
        try {
            String deviceType = parseDeviceType(event.getUserAgent());

            ClickAnalytics analytics = ClickAnalytics.builder()
        // The old swallow-all try/catch is intentionally gone. With it,
        // a half-finished @Transactional run could still commit the first
        // write and lose the second (nothing propagated to the tx manager).
        // Now exceptions bubble up to the container, which hands them to
        // DefaultErrorHandler (see KafkaConsumerConfig): exponential
        // back-off → DLT on the fourth failure. A malformed message is
        // caught earlier by ErrorHandlingDeserializer and goes straight
        // to the DLT without even reaching this method.
        String deviceType = parseDeviceType(event.getUserAgent());

        ClickAnalytics analytics = ClickAnalytics.builder()
                .shortCode(event.getShortCode())
                .clickedAt(event.getClickedAt())
                .ipAddress(event.getIpAddress())
                .userAgent(event.getUserAgent())
                .referrer(event.getReferrer())
                .deviceType(deviceType)
                .build();

        clickAnalyticsRepository.save(analytics);
        clickAnalyticsRepository.incrementClickCount(event.getShortCode(), 1);

        log.debug("Processed click event for: {} (device: {})", event.getShortCode(), deviceType);
    }

    /**
     * Batch listener for higher throughput (alternative to single-event listener).
     * Uncomment this and comment out the single listener above to use batch mode.
     */
    /*
    @KafkaListener(
        topics = "${app.kafka.click-topic}",
        groupId = "${spring.kafka.consumer.group-id}",
        batch = "true"
    )
    @Transactional
    public void consumeClickEventBatch(List<ClickEvent> events) {
        List<ClickAnalytics> batch = new ArrayList<>();
        Map<String, Long> clickCounts = new HashMap<>();

        for (ClickEvent event : events) {
            String deviceType = parseDeviceType(event.getUserAgent());

            batch.add(ClickAnalytics.builder()
                    .shortCode(event.getShortCode())
                    .clickedAt(event.getClickedAt())
                    .ipAddress(event.getIpAddress())
                    .userAgent(event.getUserAgent())
                    .referrer(event.getReferrer())
                    .deviceType(deviceType)
                    .build();

            clickAnalyticsRepository.save(analytics);
            clickAnalyticsRepository.incrementClickCount(event.getShortCode(), 1);

            log.debug("Processed click event for: {} (device: {})", event.getShortCode(), deviceType);
        } catch (Exception e) {
            // Known-broken: this swallow-all means a failed event is silently lost
            // and @Transactional can't roll back. Fix 4 replaces this with a
            // DefaultErrorHandler + DLT so we actually retry and eventually park
            // bad events for a human. Intentionally kept for Fix 0 scope.
            log.error("Failed to process click event for {}: {}", event.getShortCode(), e.getMessage(), e);
                    .build());

            clickCounts.merge(event.getShortCode(), 1L, Long::sum);
        }
    }

    // ─── Device Detection ────────────────────────────────

    /**
     * Classify a User-Agent as bot / tablet / mobile / desktop.
     *
     * Order matters:
     *   bot    – checked FIRST so Googlebot-Mobile isn't labelled "mobile"
     *            just because its UA happens to contain the word "Mobile".
     *   tablet – iPad never says "tablet" and Android tablets usually drop
     *            the "Mobile" token; both are handled here.
     *   mobile – iPhone, "Mobile", or generic Android.
     *   desktop – everything else.
     *
     * Package-private + static so the unit test can exercise each branch
     * without standing up a Spring context.
     */
    static String parseDeviceType(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return "unknown";
        }

        String ua = userAgent.toLowerCase();

        // 1. Bots first — Googlebot-Mobile would otherwise fall into "mobile".
        if (ua.contains("bot") || ua.contains("crawler") || ua.contains("spider")) {
            return "bot";
        }

        // 2. Tablets: iPad never advertises "mobile"; Android tablets drop "mobile".
        if (ua.contains("ipad") || ua.contains("tablet")
                || (ua.contains("android") && !ua.contains("mobile"))) {
            return "tablet";
        }

        // 3. Mobile phones.
        if (ua.contains("iphone") || ua.contains("mobile") || ua.contains("android")) {
            return "mobile";
        }

        // 4. Fall back to desktop.
        return "desktop";
    }
}
