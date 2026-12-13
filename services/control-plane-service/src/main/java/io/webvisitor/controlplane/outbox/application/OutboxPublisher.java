package io.webvisitor.controlplane.outbox.application;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventEntity;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventRepository;
import io.webvisitor.contracts.EventHeaders;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Polls pending outbox events and publishes them reliably to Redpanda.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final long SEND_TIMEOUT_SECONDS = 5L;

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final int batchSize;

    public OutboxPublisher(
            OutboxEventRepository outboxEventRepository,
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry,
            @Value("${control-plane.outbox.batch-size:50}") int batchSize
    ) {
        this.outboxEventRepository = outboxEventRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.batchSize = batchSize;

        Gauge.builder("visitor_outbox_pending_count", outboxEventRepository,
                        repo -> repo.countByStatus(OutboxEventEntity.STATUS_PENDING))
                .description("Number of pending outbox events waiting to be published")
                .register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${control-plane.outbox.poll-interval-ms:1000}")
    @Transactional
    public int publishPendingBatch() {
        List<OutboxEventEntity> batch = outboxEventRepository.findPendingBatchForUpdate(batchSize);
        if (batch.isEmpty()) {
            return 0;
        }

        int publishedCount = 0;
        for (OutboxEventEntity event : batch) {
            try {
                String json = objectMapper.writeValueAsString(event.getPayload());
                ProducerRecord<String, String> record = new ProducerRecord<>(
                        event.getTopic(),
                        event.getEventKey(),
                        json
                );
                record.headers().add(
                        EventHeaders.TRACE_ID,
                        event.getId().toString().getBytes(StandardCharsets.UTF_8)
                );
                record.headers().add(
                        EventHeaders.SCHEMA_VERSION,
                        EventHeaders.CURRENT_SCHEMA_VERSION.getBytes(StandardCharsets.UTF_8)
                );

                kafkaTemplate.send(record).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                event.markSent(Instant.now());
                outboxEventRepository.save(event);
                publishedCount++;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                log.warn("Outbox publishing interrupted for event {}", event.getId(), ex);
                break;
            } catch (Exception ex) {
                log.warn("Failed to publish outbox event {} to topic {}", event.getId(), event.getTopic(), ex);
            }
        }
        return publishedCount;
    }
}
