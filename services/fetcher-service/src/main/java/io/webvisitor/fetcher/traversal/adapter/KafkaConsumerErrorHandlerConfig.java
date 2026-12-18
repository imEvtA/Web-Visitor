package io.webvisitor.fetcher.traversal.adapter;

import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.fetcher.classifier.domain.EventPublisherPort;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

import java.time.Instant;

/**
 * Configures Spring Kafka consumer retry/backoff and DLQ recovery for transient infrastructure failures.
 */
@Configuration
public class KafkaConsumerErrorHandlerConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaConsumerErrorHandlerConfig.class);

    @Bean
    CommonErrorHandler kafkaErrorHandler(EventPublisherPort eventPublisher) {
        ExponentialBackOff backOff = new ExponentialBackOff(500L, 2.0);
        backOff.setMaxInterval(5_000L);
        backOff.setMaxElapsedTime(15_000L);

        return new DefaultErrorHandler(recoverer(eventPublisher), backOff);
    }

    static ConsumerRecordRecoverer recoverer(EventPublisherPort eventPublisher) {
        return (ConsumerRecord<?, ?> record, Exception ex) -> {
            if (Topics.PARSED_DATA.equals(record.topic())) {
                log.error("Retries exhausted for {} record key={} partition={} offset={}; routing to DLQ",
                        record.topic(), record.key(), record.partition(), record.offset(), ex);
                Throwable root = ex.getCause() != null ? ex.getCause() : ex;
                String errorMessage = root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
                String key = record.key() != null ? String.valueOf(record.key()) : null;
                String payload = record.value() != null ? String.valueOf(record.value()) : null;
                DlqEvent dlqEvent = new DlqEvent(
                        KafkaGraphConsumers.extractTraceId(record),
                        record.topic(),
                        "fetcher-service",
                        "PROCESSING_RETRY_EXHAUSTED",
                        errorMessage,
                        Instant.now(),
                        payload
                );
                eventPublisher.publishDlq(key, dlqEvent);
            } else {
                log.error("Retries exhausted for {} record key={} partition={} offset={}",
                        record.topic(), record.key(), record.partition(), record.offset(), ex);
            }
        };
    }
}
