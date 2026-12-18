package io.webvisitor.parser.orchestrator.adapter;

import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.parser.validator.domain.ParserEventPublisherPort;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class KafkaConsumerErrorHandlerConfigTest {

    @Test
    void buildsDefaultErrorHandlerAndRecoversExhaustedNewPagesToDlq() {
        ParserEventPublisherPort publisher = mock(ParserEventPublisherPort.class);
        KafkaConsumerErrorHandlerConfig config = new KafkaConsumerErrorHandlerConfig();
        CommonErrorHandler handler = config.kafkaErrorHandler(publisher);
        assertInstanceOf(DefaultErrorHandler.class, handler);

        ConsumerRecordRecoverer recoverer = KafkaConsumerErrorHandlerConfig.createRecoverer(publisher);

        ConsumerRecord<String, String> pageRecord = new ConsumerRecord<>(Topics.NEW_PAGES, 0, 1L, "t1:n1", "{\"a\":1}");
        pageRecord.headers().add(EventHeaders.TRACE_ID, "tr-err-1".getBytes(StandardCharsets.UTF_8));
        recoverer.accept(pageRecord, new RuntimeException("control-plane down"));

        ArgumentCaptor<DlqEvent> dlqCaptor = ArgumentCaptor.forClass(DlqEvent.class);
        verify(publisher).publishDlq(eq("t1:n1"), dlqCaptor.capture());
        assertEquals("tr-err-1", dlqCaptor.getValue().traceId());
        assertEquals(Topics.NEW_PAGES, dlqCaptor.getValue().originalTopic());
        assertEquals("PROCESSING_RETRY_EXHAUSTED", dlqCaptor.getValue().errorCode());
        assertNotNull(dlqCaptor.getValue().errorMessage());
        assertFalse(dlqCaptor.getValue().errorMessage().isBlank());

        ConsumerRecord<String, String> strategyRecord = new ConsumerRecord<>(Topics.STRATEGY_UPDATES, 0, 2L, "t1:n1", "{}");
        recoverer.accept(strategyRecord, new RuntimeException("transient"));
        verify(publisher, times(1)).publishDlq(any(), any());
    }
}
