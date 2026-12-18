package io.webvisitor.fetcher.classifier.adapter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.contracts.events.NewPageEvent;
import io.webvisitor.fetcher.classifier.domain.EventPublisherPort;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public class KafkaEventPublisher implements EventPublisherPort {

    private static final long SEND_TIMEOUT_SECONDS = 5L;

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    public KafkaEventPublisher(
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    @Override
    public void publishNewPage(String key, NewPageEvent event) {
        send(Topics.NEW_PAGES, key, event.traceId(), event);
    }

    @Override
    public void publishDlq(String key, DlqEvent event) {
        send(Topics.DLQ, key, event.traceId(), event);
        Counter.builder("visitor_dlq_messages_total")
                .tag("service", "fetcher-service")
                .tag("error_code", event.errorCode() != null ? event.errorCode() : "UNKNOWN")
                .register(meterRegistry)
                .increment();
    }

    private void send(String topic, String key, String traceId, Object payload) {
        String json = objectMapper.writeValueAsString(payload);
        ProducerRecord<String, String> record = new ProducerRecord<>(topic, key, json);
        if (traceId != null) {
            record.headers().add(EventHeaders.TRACE_ID, traceId.getBytes(StandardCharsets.UTF_8));
        }
        record.headers().add(
                EventHeaders.SCHEMA_VERSION,
                EventHeaders.CURRENT_SCHEMA_VERSION.getBytes(StandardCharsets.UTF_8)
        );
        try {
            kafkaTemplate.send(record).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing to " + topic, ex);
        } catch (ExecutionException | TimeoutException ex) {
            throw new IllegalStateException("Failed to publish event to " + topic, ex);
        }
    }
}
