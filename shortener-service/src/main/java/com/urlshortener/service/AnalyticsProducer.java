package com.urlshortener.service;

import com.urlshortener.model.ClickEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Publishes click events to Kafka for async analytics processing.
 *
 * Fix 4 changes:
 *   - Count send failures via an atomic so operators can alert on a
 *     non-zero rate instead of discovering a Kafka outage via missing
 *     analytics days later.
 *   - The hot-path still ignores the future — redirect latency doesn't
 *     wait for the ack — but the producer itself now runs with
 *     max.block.ms=2000 (see KafkaConfig) so a dead Kafka can't stall
 *     the send call for 60 seconds.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AnalyticsProducer {

    private final KafkaTemplate<String, ClickEvent> kafkaTemplate;

    @Value("${app.kafka.click-topic}")
    private String clickTopic;

    private final AtomicLong sendFailures = new AtomicLong(0);

    public void publishClickEvent(String shortCode, String ipAddress, String userAgent, String referrer) {
        ClickEvent event = ClickEvent.builder()
                // eventId stamped here, at observation time. If Kafka
                // redelivers after a crash the id is unchanged, so the
                // consumer's ON CONFLICT (event_id) dedup collapses it.
                .eventId(UUID.randomUUID())
                .shortCode(shortCode)
                .clickedAt(Instant.now())
                .ipAddress(ipAddress)
                .userAgent(userAgent)
                .referrer(referrer)
                .build();

        try {
            CompletableFuture<SendResult<String, ClickEvent>> future =
                    kafkaTemplate.send(clickTopic, shortCode, event);

            future.whenComplete((result, ex) -> {
                if (ex != null) {
                    long now = sendFailures.incrementAndGet();
                    log.error("Kafka send failed for {} (total failures={}): {}",
                            shortCode, now, ex.getMessage());
                } else {
                    log.debug("Click event published for {} to partition {}",
                            shortCode, result.getRecordMetadata().partition());
                }
            });
        } catch (Exception syncFail) {
            // KafkaTemplate.send is nominally async, but a broker that can't
            // be reached and `max.block.ms` expiring will throw synchronously.
            // Count it and keep going — the redirect must not fail just
            // because analytics can't be published.
            long now = sendFailures.incrementAndGet();
            log.error("Kafka send threw synchronously for {} (total failures={}): {}",
                    shortCode, now, syncFail.getMessage());
        }
    }

    public long getSendFailureCount() {
        return sendFailures.get();
    }
}
