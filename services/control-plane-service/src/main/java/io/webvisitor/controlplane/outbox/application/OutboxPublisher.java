package io.webvisitor.controlplane.outbox.application;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventEntity;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventRepository;
import io.webvisitor.contracts.EventHeaders;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Polls pending outbox events and publishes them reliably to Redpanda, preserving per-key ordering
 * on compacted topics and transitioning poison-pill records to {@code FAILED} after {@code maxAttempts}.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    static final long OUTBOX_PUBLISHER_LOCK_KEY = 42_081_001L;
    private static final long DEFAULT_SEND_TIMEOUT_SECONDS = 15L;
    private static final int DEFAULT_MAX_ATTEMPTS = 10;

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final int batchSize;
    private final int maxAttempts;
    private final long sendTimeoutSeconds;
    private final AtomicLong pendingCountGauge = new AtomicLong(0L);
    private final Counter failedOutboxCounter;

    public OutboxPublisher(
            OutboxEventRepository outboxEventRepository,
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry,
            int batchSize
    ) {
        this(
                outboxEventRepository,
                kafkaTemplate,
                objectMapper,
                meterRegistry,
                batchSize,
                DEFAULT_MAX_ATTEMPTS,
                DEFAULT_SEND_TIMEOUT_SECONDS
        );
    }

    public OutboxPublisher(
            OutboxEventRepository outboxEventRepository,
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry,
            int batchSize,
            int maxAttempts
    ) {
        this(
                outboxEventRepository,
                kafkaTemplate,
                objectMapper,
                meterRegistry,
                batchSize,
                maxAttempts,
                DEFAULT_SEND_TIMEOUT_SECONDS
        );
    }

    @Autowired
    public OutboxPublisher(
            OutboxEventRepository outboxEventRepository,
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry,
            @Value("${control-plane.outbox.batch-size:50}") int batchSize,
            @Value("${control-plane.outbox.max-attempts:10}") int maxAttempts,
            @Value("${control-plane.outbox.send-timeout-seconds:15}") long sendTimeoutSeconds
    ) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("control-plane.outbox.batch-size must be > 0, got: " + batchSize);
        }
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("control-plane.outbox.max-attempts must be > 0, got: " + maxAttempts);
        }
        if (sendTimeoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "control-plane.outbox.send-timeout-seconds must be > 0, got: " + sendTimeoutSeconds
            );
        }
        this.outboxEventRepository = outboxEventRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.batchSize = batchSize;
        this.maxAttempts = maxAttempts;
        this.sendTimeoutSeconds = sendTimeoutSeconds;

        Gauge.builder("visitor_outbox_pending_count", pendingCountGauge, AtomicLong::get)
                .description("Number of pending outbox events waiting to be published")
                .register(meterRegistry);
        this.failedOutboxCounter = Counter.builder("visitor_outbox_failed_total")
                .description("Total number of outbox events that exhausted retries and transitioned to FAILED")
                .register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${control-plane.outbox.poll-interval-ms:1000}")
    @Transactional
    public int publishPendingBatch() {
        if (!outboxEventRepository.tryAcquirePublisherLock(OUTBOX_PUBLISHER_LOCK_KEY)) {
            return 0;
        }
        List<OutboxEventEntity> batch = outboxEventRepository.findPendingBatchForUpdate(batchSize);
        if (batch.isEmpty()) {
            pendingCountGauge.set(0L);
            return 0;
        }

        int publishedCount = 0;
        Set<String> blockedKeys = new HashSet<>();

        for (OutboxEventEntity event : batch) {
            String orderingKey = event.getTopic() + "|" + event.getEventKey();
            if (blockedKeys.contains(orderingKey)) {
                // Preserve strict per-key ordering for compacted topics when an earlier event for this key failed.
                continue;
            }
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

                kafkaTemplate.send(record).get(sendTimeoutSeconds, TimeUnit.SECONDS);
                event.markSent(Instant.now());
                outboxEventRepository.save(event);
                publishedCount++;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                log.warn("Outbox publishing interrupted for event {}", event.getId(), ex);
                break;
            } catch (Exception ex) {
                String errMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                String previousStatus = event.getStatus();
                event.recordFailure(errMsg, maxAttempts);
                outboxEventRepository.save(event);
                if (!OutboxEventEntity.STATUS_FAILED.equals(previousStatus)
                        && OutboxEventEntity.STATUS_FAILED.equals(event.getStatus())) {
                    failedOutboxCounter.increment();
                }
                blockedKeys.add(orderingKey);
                log.warn("Failed to publish outbox event {} (attempt {}/{}) to topic {}: {}",
                        event.getId(), event.getAttemptCount(), maxAttempts, event.getTopic(), errMsg);
            }
        }
        pendingCountGauge.set(outboxEventRepository.countByStatus(OutboxEventEntity.STATUS_PENDING));
        return publishedCount;
    }
}
