package com.urlshortener.analytics.consumer;

import com.urlshortener.analytics.model.ClickEvent;
import com.urlshortener.analytics.repository.ClickAnalyticsRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Kafka consumer that processes click events and persists analytics.
 *
 * Fix 5 changes:
 *   - Idempotent writes via {@code insertIfAbsent(event_id ...)}. Duplicate
 *     Kafka deliveries after a rebalance or crash no longer produce
 *     duplicate rows or double-counts.
 *   - Batch listener. The old per-event listener issued 2 writes/event
 *     (the row + the counter bump). Batches amortise the counter bump:
 *     counts per short_code are summed and applied as one UPDATE per code.
 *     Single transaction per batch so a partial failure retries the whole
 *     batch — idempotency handles the duplicates that causes.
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
    public void consumeBatch(List<ClickEvent> events) {
        Map<String, Long> incrementsByShortCode = new HashMap<>();
    public void consumeClickEvent(ClickEvent event) {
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
            if (event == null || event.getEventId() == null) {
                // ErrorHandlingDeserializer (Fix 4) parks malformed records
                // on the DLT before we get here; a null here would indicate
                // a bug. Skip rather than crash the whole batch.
                log.warn("Skipping event with null id");
                continue;
            }
            String device = parseDeviceType(event.getUserAgent());
            int inserted = clickAnalyticsRepository.insertIfAbsent(
                    event.getEventId(),
                    event.getShortCode(),
                    event.getClickedAt(),
                    event.getIpAddress(),
                    event.getUserAgent(),
                    event.getReferrer(),
                    device
            );
            // Bump the counter only when we actually inserted a NEW row.
            // Duplicate delivery → 0 rows → no counter increment → no
            // double-counting.
            if (inserted == 1) {
                incrementsByShortCode.merge(event.getShortCode(), 1L, Long::sum);
            }
        }

        // One UPDATE per distinct short code per batch. For a batch of 100
        // clicks spread over 20 codes this is 20 writes instead of 100.
        incrementsByShortCode.forEach(clickAnalyticsRepository::incrementClickCount);

        if (!events.isEmpty()) {
            log.info("Processed batch: size={} unique_codes={}", events.size(), incrementsByShortCode.size());
        }
    }

    // ─── Device Detection ────────────────────────────────

    /**
     * Classify a User-Agent as bot / tablet / mobile / desktop.
     *
     * Order matters:
     *   bot    — checked FIRST so Googlebot-Mobile isn't labelled "mobile".
     *   tablet — iPad never says "tablet"; Android tablets drop "Mobile".
     *   mobile — iPhone, "Mobile", or generic Android.
     *   desktop — fallback.
     */
    static String parseDeviceType(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return "unknown";
        }
        String ua = userAgent.toLowerCase();
        if (ua.contains("bot") || ua.contains("crawler") || ua.contains("spider")) {
            return "bot";
        }
        if (ua.contains("ipad") || ua.contains("tablet")
                || (ua.contains("android") && !ua.contains("mobile"))) {
            return "tablet";
        }
        if (ua.contains("iphone") || ua.contains("mobile") || ua.contains("android")) {
            return "mobile";
        }
        return "desktop";
    }
}
