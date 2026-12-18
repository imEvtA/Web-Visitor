package io.webvisitor.parser.orchestrator.adapter;

import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.parser.orchestrator.application.ParserOrchestratorService;
import io.webvisitor.parser.orchestrator.domain.ControlPlaneUnavailableException;
import io.webvisitor.parser.validator.domain.ParserEventPublisherPort;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class KafkaParserConsumersTest {

    @Test
    void handlesTombstonesRoutesPermanentErrorsToDlqAndPropagatesTransientFailures() {
        ParserOrchestratorService orchestrator = mock(ParserOrchestratorService.class);
        ParserEventPublisherPort publisher = mock(ParserEventPublisherPort.class);
        KafkaParserConsumers consumers = new KafkaParserConsumers(
                orchestrator, publisher, JsonMapper.builder().build()
        );

        // 1. Tombstone evicts strategy
        consumers.onStrategyUpdate(new ConsumerRecord<>(Topics.STRATEGY_UPDATES, 0, 0L, "t1:n1", null));
        verify(orchestrator).onStrategyTombstone("t1:n1");
        verify(publisher, never()).publishDlq(any(), any());

        // 2. Deserialization failure -> DLQ
        consumers.onNewPage(new ConsumerRecord<>(Topics.NEW_PAGES, 0, 1L, "t1:n1", "{broken"));
        ArgumentCaptor<DlqEvent> dlqCaptor = ArgumentCaptor.forClass(DlqEvent.class);
        verify(publisher).publishDlq(eq("t1:n1"), dlqCaptor.capture());
        assertEquals("NEW_PAGE_DESERIALIZATION_ERROR", dlqCaptor.getValue().errorCode());

        // 3. Transient ControlPlane outage propagates for Kafka retry (NOT swallowed to DLQ)
        String validPage = """
                {"trace_id":"tr-9","target_id":"t1","node_id":"n1","url":"http://mock",
                 "fetched_at":"2026-12-17T10:00:00Z","http_status":200,
                 "content_type":"text/html","valkey_key":"page:t1:n1:tr-9",
                 "compression":"none","content_hash":"sha256:1"}
                """;
        doThrow(new ControlPlaneUnavailableException("503")).when(orchestrator).onNewPage(any());
        assertThrows(
                ControlPlaneUnavailableException.class,
                () -> consumers.onNewPage(new ConsumerRecord<>(Topics.NEW_PAGES, 0, 2L, "t1:n1", validPage))
        );
    }

    @Test
    void routesJsonNullNullValuesDeserializationErrorsAndIgnoresBlankTombstoneKeys() {
        ParserOrchestratorService orchestrator = mock(ParserOrchestratorService.class);
        ParserEventPublisherPort publisher = mock(ParserEventPublisherPort.class);
        KafkaParserConsumers consumers = new KafkaParserConsumers(
                orchestrator, publisher, JsonMapper.builder().build()
        );

        // Blank / null tombstone keys must not throw or call orchestrator
        consumers.onStrategyUpdate(new ConsumerRecord<>(Topics.STRATEGY_UPDATES, 0, 0L, "", null));
        consumers.onStrategyUpdate(new ConsumerRecord<>(Topics.STRATEGY_UPDATES, 0, 1L, "   ", null));
        consumers.onStrategyUpdate(new ConsumerRecord<>(Topics.STRATEGY_UPDATES, 0, 2L, null, null));
        verify(orchestrator, never()).onStrategyTombstone(any());
        verify(publisher, never()).publishDlq(any(), any());

        // Strategy deserialization error -> STRATEGY_DESERIALIZATION_ERROR
        consumers.onStrategyUpdate(new ConsumerRecord<>(Topics.STRATEGY_UPDATES, 0, 3L, "t1:n1", "{bad-json"));

        // Strategy JSON "null" -> STRATEGY_VALIDATION_ERROR (must not NPE)
        consumers.onStrategyUpdate(new ConsumerRecord<>(Topics.STRATEGY_UPDATES, 0, 4L, "t1:n1", "null"));

        // NewPage null value -> NEW_PAGE_VALIDATION_ERROR
        ConsumerRecord<String, String> nullNewPage = new ConsumerRecord<>(Topics.NEW_PAGES, 0, 5L, "t1:n1", null);
        nullNewPage.headers().add(EventHeaders.TRACE_ID, "   ".getBytes(StandardCharsets.UTF_8));
        consumers.onNewPage(nullNewPage);

        // NewPage JSON "null" -> NEW_PAGE_VALIDATION_ERROR (must not NPE in catch block)
        ConsumerRecord<String, String> jsonNullNewPage = new ConsumerRecord<>(Topics.NEW_PAGES, 0, 6L, "t1:n1", "null");
        jsonNullNewPage.headers().add(EventHeaders.TRACE_ID, "".getBytes(StandardCharsets.UTF_8));
        consumers.onNewPage(jsonNullNewPage);

        ArgumentCaptor<DlqEvent> dlqCaptor = ArgumentCaptor.forClass(DlqEvent.class);
        verify(publisher, times(4)).publishDlq(eq("t1:n1"), dlqCaptor.capture());
        List<DlqEvent> events = dlqCaptor.getAllValues();
        assertEquals("STRATEGY_DESERIALIZATION_ERROR", events.get(0).errorCode());
        assertEquals("STRATEGY_VALIDATION_ERROR", events.get(1).errorCode());
        assertEquals("NEW_PAGE_VALIDATION_ERROR", events.get(2).errorCode());
        assertEquals("NEW_PAGE_VALIDATION_ERROR", events.get(3).errorCode());
        for (DlqEvent dlq : events) {
            assertNotNull(dlq.traceId());
            assertFalse(dlq.traceId().isBlank());
        }
        verify(orchestrator, never()).onStrategyUpdate(any());
        verify(orchestrator, never()).onNewPage(any());
    }
}
