package io.webvisitor.controlplane.outbox.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventEntity;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventRepository;
import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxPublisherTest {

    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    @Test
    @SuppressWarnings("unchecked")
    void publishesPendingEventsWithHeadersAndMarksSent() {
        OutboxEventRepository repository = mock(OutboxEventRepository.class);
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        UUID eventId = UUID.randomUUID();
        OutboxEventEntity entity = new OutboxEventEntity(
                eventId,
                "STRATEGY",
                "t1:n1",
                Topics.STRATEGY_UPDATES,
                "t1:n1",
                Map.of("target_id", "t1", "node_id", "n1"),
                Instant.now()
        );
        when(repository.tryAcquirePublisherLock(OutboxPublisher.OUTBOX_PUBLISHER_LOCK_KEY)).thenReturn(true);
        when(repository.findPendingBatchForUpdate(50)).thenReturn(List.of(entity));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        OutboxPublisher publisher = new OutboxPublisher(repository, kafkaTemplate, objectMapper, meterRegistry, 50);
        int published = publisher.publishPendingBatch();

        assertEquals(1, published);
        assertEquals(OutboxEventEntity.STATUS_SENT, entity.getStatus());
        assertNotNull(entity.getSentAt());

        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        InOrder order = inOrder(repository, kafkaTemplate);
        order.verify(repository).tryAcquirePublisherLock(OutboxPublisher.OUTBOX_PUBLISHER_LOCK_KEY);
        order.verify(repository).findPendingBatchForUpdate(50);
        order.verify(kafkaTemplate).send(captor.capture());
        ProducerRecord<String, String> sentRecord = captor.getValue();
        assertEquals(Topics.STRATEGY_UPDATES, sentRecord.topic());
        assertEquals("t1:n1", sentRecord.key());
        assertEquals(
                eventId.toString(),
                new String(sentRecord.headers().lastHeader(EventHeaders.TRACE_ID).value(), StandardCharsets.UTF_8)
        );
        assertEquals(
                EventHeaders.CURRENT_SCHEMA_VERSION,
                new String(sentRecord.headers().lastHeader(EventHeaders.SCHEMA_VERSION).value(), StandardCharsets.UTF_8)
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void leavesEventPendingWhenKafkaSendFails() {
        OutboxEventRepository repository = mock(OutboxEventRepository.class);
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        OutboxEventEntity entity = new OutboxEventEntity(
                UUID.randomUUID(),
                "GRAPH",
                "t1",
                Topics.GRAPH_UPDATES,
                "t1",
                Map.of("target_id", "t1"),
                Instant.now()
        );
        when(repository.tryAcquirePublisherLock(OutboxPublisher.OUTBOX_PUBLISHER_LOCK_KEY)).thenReturn(true);
        when(repository.findPendingBatchForUpdate(50)).thenReturn(List.of(entity));
        CompletableFuture<SendResult<String, String>> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RuntimeException("Broker unavailable"));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(failedFuture);

        OutboxPublisher publisher = new OutboxPublisher(repository, kafkaTemplate, objectMapper, meterRegistry, 50);
        int published = publisher.publishPendingBatch();

        assertEquals(0, published);
        assertEquals(OutboxEventEntity.STATUS_PENDING, entity.getStatus());
        assertEquals(1, entity.getAttemptCount());
        assertNull(entity.getSentAt());
    }

    @Test
    @SuppressWarnings("unchecked")
    void preservesPerKeyOrderingOnFailureAndMarksPoisonPillFailedAfterMaxAttempts() {
        OutboxEventRepository repository = mock(OutboxEventRepository.class);
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        OutboxEventEntity v1 = new OutboxEventEntity(
                UUID.randomUUID(), "STRATEGY", "t1:n1", Topics.STRATEGY_UPDATES, "t1:n1",
                Map.of("version", 1), Instant.now()
        );
        OutboxEventEntity v2SameKey = new OutboxEventEntity(
                UUID.randomUUID(), "STRATEGY", "t1:n1", Topics.STRATEGY_UPDATES, "t1:n1",
                Map.of("version", 2), Instant.now()
        );
        OutboxEventEntity otherKey = new OutboxEventEntity(
                UUID.randomUUID(), "STRATEGY", "t2:n1", Topics.STRATEGY_UPDATES, "t2:n1",
                Map.of("version", 1), Instant.now()
        );

        when(repository.tryAcquirePublisherLock(OutboxPublisher.OUTBOX_PUBLISHER_LOCK_KEY)).thenReturn(true);
        when(repository.findPendingBatchForUpdate(50)).thenReturn(List.of(v1, v2SameKey, otherKey));
        when(repository.countByStatus(OutboxEventEntity.STATUS_PENDING)).thenReturn(2L);

        CompletableFuture<SendResult<String, String>> failed = new CompletableFuture<>();
        failed.completeExceptionally(new RuntimeException("transient failure"));
        CompletableFuture<SendResult<String, String>> ok = CompletableFuture.completedFuture(mock(SendResult.class));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(failed, ok);

        OutboxPublisher publisher = new OutboxPublisher(repository, kafkaTemplate, objectMapper, meterRegistry, 50, 2);
        int published = publisher.publishPendingBatch();

        // v1 failed -> v2SameKey MUST be skipped to preserve compacted topic order, while otherKey still publishes!
        assertEquals(1, published);
        assertEquals(OutboxEventEntity.STATUS_PENDING, v1.getStatus());
        assertEquals(1, v1.getAttemptCount());
        assertEquals(OutboxEventEntity.STATUS_PENDING, v2SameKey.getStatus());
        assertEquals(0, v2SameKey.getAttemptCount());
        assertEquals(OutboxEventEntity.STATUS_SENT, otherKey.getStatus());
        assertEquals(2.0, meterRegistry.get("visitor_outbox_pending_count").gauge().value());
        assertEquals(0.0, meterRegistry.counter("visitor_outbox_failed_total").count());

        // Second failure on v1 reaches maxAttempts=2 -> transitions to STATUS_FAILED and increments failed counter
        when(repository.findPendingBatchForUpdate(50)).thenReturn(List.of(v1));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(failed);
        publisher.publishPendingBatch();
        assertEquals(OutboxEventEntity.STATUS_FAILED, v1.getStatus());
        assertEquals(2, v1.getAttemptCount());
        assertEquals(1.0, meterRegistry.counter("visitor_outbox_failed_total").count());
    }

    @Test
    @SuppressWarnings("unchecked")
    void skipsPollingAndPreservesGaugeWhenAdvisoryLockIsBusy() {
        OutboxEventRepository repository = mock(OutboxEventRepository.class);
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        OutboxEventEntity entity = new OutboxEventEntity(
                UUID.randomUUID(), "GRAPH", "t1", Topics.GRAPH_UPDATES, "t1",
                Map.of("target_id", "t1"), Instant.now()
        );
        when(repository.tryAcquirePublisherLock(OutboxPublisher.OUTBOX_PUBLISHER_LOCK_KEY))
                .thenReturn(true, false);
        when(repository.findPendingBatchForUpdate(50)).thenReturn(List.of(entity));
        when(repository.countByStatus(OutboxEventEntity.STATUS_PENDING)).thenReturn(3L);
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        OutboxPublisher publisher = new OutboxPublisher(repository, kafkaTemplate, objectMapper, meterRegistry, 50);

        assertEquals(1, publisher.publishPendingBatch());
        assertEquals(3.0, meterRegistry.get("visitor_outbox_pending_count").gauge().value());

        // Second poll fails to acquire advisory lock -> returns 0 without querying or resetting gauge
        assertEquals(0, publisher.publishPendingBatch());
        assertEquals(3.0, meterRegistry.get("visitor_outbox_pending_count").gauge().value());
        verify(repository).findPendingBatchForUpdate(anyInt());
        verify(repository).countByStatus(OutboxEventEntity.STATUS_PENDING);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsNonPositiveConfigurationValues() {
        OutboxEventRepository repository = mock(OutboxEventRepository.class);
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        assertThrows(IllegalArgumentException.class, () ->
                new OutboxPublisher(repository, kafkaTemplate, objectMapper, meterRegistry, 0, 10, 15));
        assertThrows(IllegalArgumentException.class, () ->
                new OutboxPublisher(repository, kafkaTemplate, objectMapper, meterRegistry, 50, 0, 15));
        assertThrows(IllegalArgumentException.class, () ->
                new OutboxPublisher(repository, kafkaTemplate, objectMapper, meterRegistry, 50, 10, 0));
    }
}
