package io.webvisitor.parser.orchestrator.adapter;

import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.contracts.util.UuidV7;
import io.webvisitor.parser.validator.domain.ParserEventPublisherPort;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

/**
 * Configures Spring Kafka consumer retry with exponential backoff and DLQ recovery
 * so transient failures (e.g. control-plane / Valkey outages) do not cause infinite redelivery loops.
 */
@Configuration
public class KafkaConsumerErrorHandlerConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaConsumerErrorHandlerConfig.class);

    @Bean
    public CommonErrorHandler kafkaErrorHandler(ParserEventPublisherPort eventPublisher) {
        ExponentialBackOff backOff = new ExponentialBackOff(500L, 2.0);
        backOff.setMaxInterval(5_000L);
        backOff.setMaxElapsedTime(15_000L);
        return new DefaultErrorHandler(createRecoverer(eventPublisher), backOff);
    }

    static ConsumerRecordRecoverer createRecoverer(ParserEventPublisherPort eventPublisher) {
        return (record, exception) -> {
            if (Topics.NEW_PAGES.equals(record.topic())) {
                String traceId = extractTraceId(record);
                String key = record.key() != null ? String.valueOf(record.key()) : null;
                String payload = record.value() != null ? String.valueOf(record.value()) : null;
                String errorMessage = exception != null && exception.getMessage() != null
                        ? exception.getMessage()
                        : (exception != null ? exception.getClass().getSimpleName() : "Retry exhausted");
                DlqEvent dlq = new DlqEvent(
                        traceId,
                        Topics.NEW_PAGES,
                        "parser-service",
                        "PROCESSING_RETRY_EXHAUSTED",
                        errorMessage,
                        Instant.now(),
                        payload
                );
                eventPublisher.publishDlq(key, dlq);
                log.error("Exhausted retries for {} key {} (traceId={}); routed to DLQ",
                        record.topic(), key, traceId, exception);
            } else if (Topics.STRATEGY_UPDATES.equals(record.topic())) {
                log.error("Exhausted retries for {} key {}; skipping record",
                        record.topic(), record.key(), exception);
            } else {
                log.error("Exhausted retries for topic {} key {}",
                        record.topic(), record.key(), exception);
            }
        };
    }

    private static String extractTraceId(ConsumerRecord<?, ?> record) {
        var header = record.headers().lastHeader(EventHeaders.TRACE_ID);
        if (header != null && header.value() != null) {
            String decoded = new String(header.value(), StandardCharsets.UTF_8);
            if (!decoded.isBlank()) {
                return decoded;
            }
        }
        return UuidV7.randomUuidString();
    }
}
