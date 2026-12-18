package io.webvisitor.fetcher.traversal.adapter;

import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.fetcher.classifier.domain.EventPublisherPort;
import io.webvisitor.fetcher.traversal.application.GraphTraversalService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class KafkaGraphConsumersTest {

    @Test
    void handlesTombstonesRoutesDeserializationToDlqAndPropagatesTransientErrors() {
        GraphTraversalService traversal = mock(GraphTraversalService.class);
        EventPublisherPort publisher = mock(EventPublisherPort.class);
        KafkaGraphConsumers consumers = new KafkaGraphConsumers(
                traversal, publisher, JsonMapper.builder().build()
        );

        // 1. Tombstone removes cached graph; blank tombstone key is ignored safely
        consumers.onGraphUpdate(new ConsumerRecord<>(Topics.GRAPH_UPDATES, 0, 0L, "t1", null));
        verify(traversal).onGraphTombstone("t1");
        consumers.onGraphUpdate(new ConsumerRecord<>(Topics.GRAPH_UPDATES, 0, 0L, "   ", null));
        verify(traversal, times(1)).onGraphTombstone(any());
        verify(publisher, never()).publishDlq(any(), any());

        // 2. Malformed JSON routes to DLQ
        consumers.onParsedData(new ConsumerRecord<>(Topics.PARSED_DATA, 0, 1L, "t1", "{not-json"));
        ArgumentCaptor<DlqEvent> dlqCaptor = ArgumentCaptor.forClass(DlqEvent.class);
        verify(publisher).publishDlq(eq("t1"), dlqCaptor.capture());
        assertEquals("PARSED_DATA_DESERIALIZATION_ERROR", dlqCaptor.getValue().errorCode());

        // 3. JSON "null" routes to DLQ as validation error (never NPE)
        consumers.onGraphUpdate(new ConsumerRecord<>(Topics.GRAPH_UPDATES, 0, 1L, "t1", "null"));
        verify(publisher, times(2)).publishDlq(eq("t1"), dlqCaptor.capture());
        assertEquals("GRAPH_VALIDATION_ERROR", dlqCaptor.getValue().errorCode());

        consumers.onParsedData(new ConsumerRecord<>(Topics.PARSED_DATA, 0, 1L, "t1", "null"));
        verify(publisher, times(3)).publishDlq(eq("t1"), dlqCaptor.capture());
        assertEquals("PARSED_DATA_VALIDATION_ERROR", dlqCaptor.getValue().errorCode());

        // 4. Transient infra exception propagates for Spring Kafka retry (NOT silently swallowed to DLQ)
        String validParsedJson = """
                {"trace_id":"tr-1","target_id":"t1","node_id":"n1",
                 "parsed_at":"2026-12-17T10:00:00Z","strategy_version":1,
                 "source":"vm","confidence":1.0,"transition_data":{}}
                """;
        doThrow(new RuntimeException("Valkey connection reset")).when(traversal).onParsedData(any());
        assertThrows(
                RuntimeException.class,
                () -> consumers.onParsedData(new ConsumerRecord<>(Topics.PARSED_DATA, 0, 2L, "t1", validParsedJson))
        );
    }

    @Test
    void errorHandlerRoutesExhaustedParsedDataToDlqAndSkipsDlqForGraphUpdates() {
        EventPublisherPort publisher = mock(EventPublisherPort.class);
        CommonErrorHandler handler = new KafkaConsumerErrorHandlerConfig().kafkaErrorHandler(publisher);

        ConsumerRecord<String, String> parsedRecord = new ConsumerRecord<>(
                Topics.PARSED_DATA, 0, 10L, "t1", "{\"trace_id\":\"tr-1\"}"
        );
        parsedRecord.headers().add(EventHeaders.TRACE_ID, "tr-1".getBytes(StandardCharsets.UTF_8));
        assertEquals(true, handler.seeksAfterHandling());

        ConsumerRecordRecoverer recoverer = KafkaConsumerErrorHandlerConfig.recoverer(publisher);
        recoverer.accept(parsedRecord, new RuntimeException("Valkey down"));

        ArgumentCaptor<DlqEvent> dlqCaptor = ArgumentCaptor.forClass(DlqEvent.class);
        verify(publisher).publishDlq(eq("t1"), dlqCaptor.capture());
        assertEquals("PROCESSING_RETRY_EXHAUSTED", dlqCaptor.getValue().errorCode());
        assertEquals("tr-1", dlqCaptor.getValue().traceId());
        assertEquals(Topics.PARSED_DATA, dlqCaptor.getValue().originalTopic());

        ConsumerRecord<String, String> graphRecord = new ConsumerRecord<>(
                Topics.GRAPH_UPDATES, 0, 11L, "t1", "{}"
        );
        recoverer.accept(graphRecord, new RuntimeException("Cache error"));
        verify(publisher, times(1)).publishDlq(any(), any());
    }
}
