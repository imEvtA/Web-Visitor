package io.webvisitor.controlplane.outbox.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventEntity;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventRepository;
import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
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
        when(repository.findPendingBatchForUpdate(50)).thenReturn(List.of(entity));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        OutboxPublisher publisher = new OutboxPublisher(repository, kafkaTemplate, objectMapper, meterRegistry, 50);
        int published = publisher.publishPendingBatch();

        assertEquals(1, published);
        assertEquals(OutboxEventEntity.STATUS_SENT, entity.getStatus());
        assertNotNull(entity.getSentAt());

        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate).send(captor.capture());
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
        when(repository.findPendingBatchForUpdate(50)).thenReturn(List.of(entity));
        CompletableFuture<SendResult<String, String>> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RuntimeException("Broker unavailable"));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(failedFuture);

        OutboxPublisher publisher = new OutboxPublisher(repository, kafkaTemplate, objectMapper, meterRegistry, 50);
        int published = publisher.publishPendingBatch();

        assertEquals(0, published);
        assertEquals(OutboxEventEntity.STATUS_PENDING, entity.getStatus());
        assertNull(entity.getSentAt());
    }
}
