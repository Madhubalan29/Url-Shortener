package com.urlshortener.analytics.config;

import com.urlshortener.analytics.model.ClickEvent;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.*;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.util.backoff.ExponentialBackOff;

import java.util.HashMap;
import java.util.Map;

/**
 * Fix 4 wires three things together:
 *
 *   1. `ErrorHandlingDeserializer` wraps `JsonDeserializer`. A malformed
 *      message (bad JSON, trusted-package violation, anything the
 *      deserializer throws on) is caught here, and the listener receives
 *      a record with `null` payload + a deserialization-exception header.
 *      Without this, the broken record crashes the consumer BEFORE our
 *      code runs, so Spring can't route it to a DLT — it just stalls the
 *      partition.
 *
 *   2. A `DefaultErrorHandler` with a `DeadLetterPublishingRecoverer`
 *      and an exponential back-off: three attempts starting at 1s and
 *      doubling, then publish to `url-clicks.DLT`.
 *
 *   3. A dedicated DLT producer (String serializer on the key, String
 *      serializer on the value) so the recoverer doesn't try to re-use
 *      the JsonSerializer for payloads that may already be byte arrays
 *      straight from the poison record.
 */
@Configuration
public class KafkaConsumerConfig {

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    @Value("${spring.kafka.consumer.group-id}")
    private String groupId;

    @Bean
    public ConsumerFactory<String, ClickEvent> consumerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 100);

        // Delegate deserializers that ErrorHandlingDeserializer wraps.
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
        props.put(ErrorHandlingDeserializer.KEY_DESERIALIZER_CLASS, StringDeserializer.class);
        props.put(ErrorHandlingDeserializer.VALUE_DESERIALIZER_CLASS, JsonDeserializer.class);
        props.put(JsonDeserializer.TRUSTED_PACKAGES, "com.urlshortener.*");
        props.put(JsonDeserializer.VALUE_DEFAULT_TYPE, ClickEvent.class.getName());
        props.put(JsonDeserializer.USE_TYPE_INFO_HEADERS, false);

        return new DefaultKafkaConsumerFactory<>(props);
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, ClickEvent> kafkaListenerContainerFactory(
            KafkaTemplate<byte[], byte[]> dltTemplate) {

        ConcurrentKafkaListenerContainerFactory<String, ClickEvent> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory());
        factory.setConcurrency(3); // Match Kafka partition count
        // Fix 5: batch mode — ClickEventConsumer.consumeBatch takes List<ClickEvent>.
        // max-poll-records (100, set on the consumer) is the ceiling per batch.
        factory.setBatchListener(true);
        factory.setConcurrency(3);

        // Exponential back-off: 1s, 2s, 4s then DLT. Keeps transient DB
        // blips from flooding the DLT while a truly broken event parks
        // quickly for human review.
        ExponentialBackOff backOff = new ExponentialBackOff(1_000L, 2.0);
        backOff.setMaxAttempts(3);

        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(dltTemplate,
                (record, ex) -> new org.apache.kafka.common.TopicPartition(
                        record.topic() + ".DLT", record.partition()));

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, backOff);
        // Deserialization failures are not retryable — park on the DLT immediately.
        errorHandler.addNotRetryableExceptions(
                org.springframework.kafka.support.serializer.DeserializationException.class);
        factory.setCommonErrorHandler(errorHandler);
        return factory;
    }

    /**
     * Byte[] producer for the DLT: whatever the poison payload was, we
     * want it on the dead-letter topic unchanged so an operator can
     * inspect the raw bytes.
     */
    @Bean
    public ProducerFactory<byte[], byte[]> dltProducerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, org.apache.kafka.common.serialization.ByteArraySerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, org.apache.kafka.common.serialization.ByteArraySerializer.class);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        return new DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    public KafkaTemplate<byte[], byte[]> dltKafkaTemplate(ProducerFactory<byte[], byte[]> dltProducerFactory) {
        return new KafkaTemplate<>(dltProducerFactory);
    }

    // ReplayFromDlt reuses the byte[]→byte[] dltKafkaTemplate above to
    // forward raw bytes back to the main topic. No separate replay
    // template needed; each extra bean is one more thing to misconfigure.
}
