package io.webvisitor.parser.orchestrator.adapter;

import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.contracts.events.NewPageEvent;
import io.webvisitor.contracts.events.StrategyUpdateEvent;
import io.webvisitor.parser.orchestrator.application.ParserOrchestratorService;
import io.webvisitor.parser.validator.domain.ParserEventPublisherPort;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

@Component
public class KafkaParserConsumers {

    private static final Logger log = LoggerFactory.getLogger(KafkaParserConsumers.class);

    private final ParserOrchestratorService orchestratorService;
    private final ParserEventPublisherPort eventPublisher;
    private final ObjectMapper objectMapper;

    public KafkaParserConsumers(
            ParserOrchestratorService orchestratorService,
            ParserEventPublisherPort eventPublisher,
            ObjectMapper objectMapper
    ) {
        this.orchestratorService = orchestratorService;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = Topics.STRATEGY_UPDATES,
            groupId = "${parser.strategy-cache-group-id:parser-strategy-cache-${random.uuid}}"
    )
    public void onStrategyUpdate(ConsumerRecord<String, String> record) {
        if (record.value() == null) {
            return;
        }
        StrategyUpdateEvent event;
        try {
            event = objectMapper.readValue(record.value(), StrategyUpdateEvent.class);
        } catch (JacksonException ex) {
            log.warn("Failed to deserialize strategy update for key {}", record.key(), ex);
            sendToDlq(record, Topics.STRATEGY_UPDATES, "STRATEGY_DESERIALIZATION_ERROR", ex);
            return;
        }
        try {
            orchestratorService.onStrategyUpdate(event);
        } catch (Exception ex) {
            log.warn("Failed to process strategy update for key {}", record.key(), ex);
            sendToDlq(record, Topics.STRATEGY_UPDATES, "STRATEGY_PROCESSING_ERROR", ex);
        }
    }

    @KafkaListener(topics = Topics.NEW_PAGES, groupId = "parser-workers-group")
    public void onNewPage(ConsumerRecord<String, String> record) {
        if (record.value() == null) {
            return;
        }
        NewPageEvent event;
        try {
            event = objectMapper.readValue(record.value(), NewPageEvent.class);
        } catch (JacksonException ex) {
            log.warn("Failed to deserialize new-page event for key {}", record.key(), ex);
            sendToDlq(record, Topics.NEW_PAGES, "NEW_PAGE_DESERIALIZATION_ERROR", ex);
            return;
        }
        try {
            orchestratorService.onNewPage(event);
        } catch (Exception ex) {
            log.warn("Failed to process new-page event for key {}", record.key(), ex);
            sendToDlq(record, Topics.NEW_PAGES, "NEW_PAGE_PROCESSING_ERROR", ex);
        }
    }

    private void sendToDlq(ConsumerRecord<String, String> record, String topic, String errorCode, Exception ex) {
        String traceId = extractTraceId(record);
        DlqEvent dlq = new DlqEvent(
                traceId,
                topic,
                "parser-service",
                errorCode,
                ex.getMessage(),
                Instant.now(),
                record.value()
        );
        eventPublisher.publishDlq(record.key(), dlq);
    }

    private static String extractTraceId(ConsumerRecord<String, String> record) {
        var header = record.headers().lastHeader(EventHeaders.TRACE_ID);
        if (header != null && header.value() != null) {
            return new String(header.value(), StandardCharsets.UTF_8);
        }
        return UUID.randomUUID().toString();
    }
}
