package io.webvisitor.fetcher.classifier.adapter;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.events.DlqEvent;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KafkaEventPublisherTest {

    @Test
    @SuppressWarnings("unchecked")
    void publishesDlqWithHeadersAndIncrementsMetricOnlyOnSuccess() {
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        KafkaEventPublisher publisher = new KafkaEventPublisher(
                kafkaTemplate, JsonMapper.builder().build(), meterRegistry
        );

        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        DlqEvent dlq = new DlqEvent(
                "trace-dlq-1", Topics.PARSED_DATA, "fetcher-service",
                "PARSED_DATA_DESERIALIZATION_ERROR", "bad json", Instant.now(), "{bad"
        );
        publisher.publishDlq("t1", dlq);

        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate).send(captor.capture());
        ProducerRecord<String, String> record = captor.getValue();
        assertEquals(Topics.DLQ, record.topic());
        assertEquals("t1", record.key());
        assertEquals("trace-dlq-1", new String(record.headers().lastHeader(EventHeaders.TRACE_ID).value(), StandardCharsets.UTF_8));
        assertEquals("1", new String(record.headers().lastHeader(EventHeaders.SCHEMA_VERSION).value(), StandardCharsets.UTF_8));
        assertEquals(1.0, meterRegistry.counter(
                "visitor_dlq_messages_total",
                "service", "fetcher-service",
                "error_code", "PARSED_DATA_DESERIALIZATION_ERROR"
        ).count());

        // Failed send must NOT increment DLQ counter
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("broker down")));
        assertThrows(IllegalStateException.class, () -> publisher.publishDlq("t1", dlq));
        assertEquals(1.0, meterRegistry.counter(
                "visitor_dlq_messages_total",
                "service", "fetcher-service",
                "error_code", "PARSED_DATA_DESERIALIZATION_ERROR"
        ).count());
    }
}
