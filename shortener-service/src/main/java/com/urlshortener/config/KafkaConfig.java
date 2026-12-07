package com.urlshortener.config;

import com.urlshortener.model.ClickEvent;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.serializer.JsonSerializer;

import java.util.HashMap;
import java.util.Map;

@Configuration
public class KafkaConfig {

    @Value("${app.kafka.click-topic}")
    private String clickTopic;

    @Value("${spring.kafka.bootstrap-servers:localhost:9092}")
    private String bootstrapServers;

    @Bean
    public NewTopic clickEventsTopic() {
        return TopicBuilder.name(clickTopic)
                .partitions(3)
                .replicas(1)
                .build();
    }

    /**
     * Dead-letter topic used by the consumer's DefaultErrorHandler +
     * DeadLetterPublishingRecoverer (see analytics-consumer). We declare
     * it here so it exists before the producer side ever sends to it
     * from a reprocess script.
     */
    @Bean
    public NewTopic clickEventsDeadLetterTopic() {
        return TopicBuilder.name(clickTopic + ".DLT")
                .partitions(3)
                .replicas(1)
                .build();
    }

    /**
     * Producer configured for durability over throughput:
     *   - acks=all ensures the broker committed the record before we return.
     *     With one broker in this compose setup, acks=all is equivalent to
     *     acks=1 (there's only one in-sync replica). Production should run
     *     replication.factor=3 and min.insync.replicas=2 so acks=all
     *     actually survives one broker loss.
     *   - enable.idempotence=true suppresses duplicate records on retry
     *     when the producer side retries after a partial failure.
     *   - max.block.ms=2000 means a producer unable to reach Kafka will
     *     throw TimeoutException after 2s instead of the default 60s,
     *     so a Kafka outage doesn't stall the redirect hot path.
     *   - delivery.timeout.ms >= linger + request.timeout, bumped to match.
     */
    @Bean
    public ProducerFactory<String, ClickEvent> producerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 2000);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 5000);
        props.put(ProducerConfig.RETRIES_CONFIG, 3);
        return new DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    public KafkaTemplate<String, ClickEvent> kafkaTemplate(ProducerFactory<String, ClickEvent> pf) {
        return new KafkaTemplate<>(pf);
    }
}
