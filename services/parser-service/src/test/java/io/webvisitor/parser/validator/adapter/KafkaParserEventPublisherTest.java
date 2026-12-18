package io.webvisitor.parser.validator.adapter;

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

class KafkaParserEventPublisherTest {

    @Test
    @SuppressWarnings("unchecked")
    void publishesDlqWithHeadersAndIncrementsMetricOnlyAfterSendSucceeds() {
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        KafkaParserEventPublisher publisher = new KafkaParserEventPublisher(
                kafkaTemplate, JsonMapper.builder().build(), meterRegistry
        );

        DlqEvent dlq = new DlqEvent(
                "trace-1", Topics.NEW_PAGES, "parser-service",
                "VALKEY_KEY_EXPIRED", "missing", Instant.now(), "{}"
        );

        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("broker down")));
        assertThrows(IllegalStateException.class, () -> publisher.publishDlq("t1:n1", dlq));
        assertEquals(0.0, meterRegistry.counter(
                "visitor_dlq_messages_total",
                "service", "parser-service",
                "error_code", "VALKEY_KEY_EXPIRED"
        ).count());

        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        publisher.publishDlq("t1:n1", dlq);

        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, org.mockito.Mockito.times(2)).send(captor.capture());
        ProducerRecord<String, String> record = captor.getValue();
        assertEquals(Topics.DLQ, record.topic());
        assertEquals("t1:n1", record.key());
        assertEquals("trace-1", new String(record.headers().lastHeader(EventHeaders.TRACE_ID).value(), StandardCharsets.UTF_8));
        assertEquals("1", new String(record.headers().lastHeader(EventHeaders.SCHEMA_VERSION).value(), StandardCharsets.UTF_8));
        assertEquals(1.0, meterRegistry.counter(
                "visitor_dlq_messages_total",
                "service", "parser-service",
                "error_code", "VALKEY_KEY_EXPIRED"
        ).count());
    }
}
