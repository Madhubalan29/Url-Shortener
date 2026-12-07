package com.urlshortener.analytics.replay;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Drain `url-clicks.DLT` back into `url-clicks` once the root cause is fixed.
 *
 * Run with `--spring.profiles.active=replay`. Reads all messages visible
 * on the DLT from the start, publishes each to the main topic preserving
 * the record key, and exits. Not wired as a scheduled job — it's a
 * deliberate human-driven action.
 *
 * The replay producer uses `acks=all, enable.idempotence=true` so a
 * mid-flight failure can't duplicate records; Fix 5's event_id dedup
 * means a re-run of this script is also safe end-to-end.
 */
@Component
@Profile("replay")
public class ReplayFromDlt implements ApplicationRunner {

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    @Value("${app.kafka.click-topic}")
    private String clickTopic;

    // Uses the byte[]→byte[] template declared for the DLT recoverer so
    // we can forward DLT bytes to the main topic unchanged.
    private final KafkaTemplate<byte[], byte[]> replayKafkaTemplate;

    public ReplayFromDlt(KafkaTemplate<byte[], byte[]> replayKafkaTemplate) {
        this.replayKafkaTemplate = replayKafkaTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        String dltTopic = clickTopic + ".DLT";
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        // Unique group so we read from the DLT's beginning regardless of
        // any prior replay runs.
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "dlt-replay-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);

        int republished = 0;
        try (Consumer<String, byte[]> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(Collections.singletonList(dltTopic));
            long idleRounds = 0;
            while (idleRounds < 3) {
                ConsumerRecords<String, byte[]> batch = consumer.poll(Duration.ofSeconds(2));
                if (batch.isEmpty()) {
                    idleRounds++;
                    continue;
                }
                idleRounds = 0;
                for (ConsumerRecord<String, byte[]> record : batch) {
                    // Republish the raw payload byte-for-byte on the main
                    // topic. The main consumer's ErrorHandlingDeserializer
                    // decides whether it's now well-formed.
                    byte[] key = record.key() == null ? null
                            : record.key().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    replayKafkaTemplate.send(clickTopic, key, record.value());
                    republished++;
                }
                replayKafkaTemplate.flush();
            }
        }
        System.out.println("[dlt-replay] republished " + republished + " records from " + dltTopic);
    }
}
