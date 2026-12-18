package io.webvisitor.parser.orchestrator.adapter;

import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.contracts.events.NewPageEvent;
import io.webvisitor.contracts.events.StrategyUpdateEvent;
import io.webvisitor.contracts.util.UuidV7;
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
            if (record.key() != null && !record.key().isBlank()) {
                orchestratorService.onStrategyTombstone(record.key());
            } else {
                log.warn("Ignoring strategy tombstone with null or blank key");
            }
            return;
        }
        StrategyUpdateEvent event;
        try {
            event = objectMapper.readValue(record.value(), StrategyUpdateEvent.class);
        } catch (JacksonException ex) {
            log.warn("Failed to deserialize strategy update for key {}", record.key(), ex);
            sendToDlq(record, null, Topics.STRATEGY_UPDATES, "STRATEGY_DESERIALIZATION_ERROR", ex);
            return;
        }
        try {
            if (event == null) {
                throw new IllegalArgumentException("StrategyUpdateEvent payload must not be null");
            }
            orchestratorService.onStrategyUpdate(event);
        } catch (IllegalArgumentException ex) {
            log.warn("Invalid strategy update for key {}: {}", record.key(), ex.getMessage());
            sendToDlq(record, null, Topics.STRATEGY_UPDATES, "STRATEGY_VALIDATION_ERROR", ex);
        }
    }

    @KafkaListener(topics = Topics.NEW_PAGES, groupId = "parser-workers-group")
    public void onNewPage(ConsumerRecord<String, String> record) {
        if (record.value() == null) {
            IllegalArgumentException ex = new IllegalArgumentException("NewPageEvent record value must not be null");
            log.warn("Invalid null new-page event for key {}", record.key());
            sendToDlq(record, null, Topics.NEW_PAGES, "NEW_PAGE_VALIDATION_ERROR", ex);
            return;
        }
        NewPageEvent event;
        try {
            event = objectMapper.readValue(record.value(), NewPageEvent.class);
        } catch (JacksonException ex) {
            log.warn("Failed to deserialize new-page event for key {}", record.key(), ex);
            sendToDlq(record, null, Topics.NEW_PAGES, "NEW_PAGE_DESERIALIZATION_ERROR", ex);
            return;
        }
        try {
            if (event == null) {
                throw new IllegalArgumentException("NewPageEvent payload must not be null");
            }
            orchestratorService.onNewPage(event);
        } catch (IllegalArgumentException ex) {
            log.warn("Invalid new-page event for key {}: {}", record.key(), ex.getMessage());
            String traceId = event != null ? event.traceId() : extractTraceId(record);
            sendToDlq(record, traceId, Topics.NEW_PAGES, "NEW_PAGE_VALIDATION_ERROR", ex);
        }
    }

    private void sendToDlq(
            ConsumerRecord<String, String> record,
            String eventTraceId,
            String topic,
            String errorCode,
            Exception ex
    ) {
        String traceId = (eventTraceId != null && !eventTraceId.isBlank())
                ? eventTraceId
                : extractTraceId(record);
        if (traceId == null || traceId.isBlank()) {
            traceId = UuidV7.randomUuidString();
        }
        String errorMessage = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        DlqEvent dlq = new DlqEvent(
                traceId,
                topic,
                "parser-service",
                errorCode,
                errorMessage,
                Instant.now(),
                record.value()
        );
        eventPublisher.publishDlq(record.key(), dlq);
    }

    private static String extractTraceId(ConsumerRecord<String, String> record) {
        var header = record.headers().lastHeader(EventHeaders.TRACE_ID);
        if (header != null && header.value() != null) {
            String decoded = new String(header.value(), StandardCharsets.UTF_8);
            return decoded.isBlank() ? null : decoded;
        }
        return UuidV7.randomUuidString();
    }
}
