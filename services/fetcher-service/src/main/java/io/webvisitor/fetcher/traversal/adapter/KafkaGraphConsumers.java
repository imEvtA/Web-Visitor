package io.webvisitor.fetcher.traversal.adapter;

import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.contracts.events.ParsedDataEvent;
import io.webvisitor.contracts.util.UuidV7;
import io.webvisitor.fetcher.classifier.domain.EventPublisherPort;
import io.webvisitor.fetcher.traversal.application.GraphTraversalService;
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
public class KafkaGraphConsumers {

    private static final Logger log = LoggerFactory.getLogger(KafkaGraphConsumers.class);

    private final GraphTraversalService graphTraversalService;
    private final EventPublisherPort eventPublisherPort;
    private final ObjectMapper objectMapper;

    public KafkaGraphConsumers(
            GraphTraversalService graphTraversalService,
            EventPublisherPort eventPublisherPort,
            ObjectMapper objectMapper
    ) {
        this.graphTraversalService = graphTraversalService;
        this.eventPublisherPort = eventPublisherPort;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = Topics.GRAPH_UPDATES,
            groupId = "${fetcher.graph-cache-group-id:fetcher-graph-cache-${random.uuid}}"
    )
    public void onGraphUpdate(ConsumerRecord<String, String> record) {
        if (record.value() == null) {
            if (record.key() != null && !record.key().isBlank()) {
                graphTraversalService.onGraphTombstone(record.key());
            } else {
                log.warn("Ignoring graph tombstone with null or blank key at partition {} offset {}",
                        record.partition(), record.offset());
            }
            return;
        }
        GraphUpdateEvent event;
        try {
            event = objectMapper.readValue(record.value(), GraphUpdateEvent.class);
        } catch (JacksonException ex) {
            log.warn("Failed to deserialize graph update for key {}", record.key(), ex);
            sendToDlq(record, Topics.GRAPH_UPDATES, "GRAPH_DESERIALIZATION_ERROR", ex);
            return;
        }
        try {
            if (event == null) {
                throw new IllegalArgumentException("GraphUpdateEvent payload must not be null");
            }
            graphTraversalService.onGraphUpdate(event);
        } catch (IllegalArgumentException ex) {
            log.warn("Invalid graph update for key {}: {}", record.key(), ex.getMessage());
            sendToDlq(record, Topics.GRAPH_UPDATES, "GRAPH_VALIDATION_ERROR", ex);
        }
    }

    @KafkaListener(topics = Topics.PARSED_DATA, groupId = "fetcher-traversal-group")
    public void onParsedData(ConsumerRecord<String, String> record) {
        if (record.value() == null) {
            return;
        }
        ParsedDataEvent event;
        try {
            event = objectMapper.readValue(record.value(), ParsedDataEvent.class);
        } catch (JacksonException ex) {
            log.warn("Failed to deserialize parsed-data event for key {}", record.key(), ex);
            sendToDlq(record, Topics.PARSED_DATA, "PARSED_DATA_DESERIALIZATION_ERROR", ex);
            return;
        }
        try {
            if (event == null) {
                throw new IllegalArgumentException("ParsedDataEvent payload must not be null");
            }
            graphTraversalService.onParsedData(event);
        } catch (IllegalArgumentException ex) {
            log.warn("Invalid parsed-data event for key {}: {}", record.key(), ex.getMessage());
            sendToDlq(record, Topics.PARSED_DATA, "PARSED_DATA_VALIDATION_ERROR", ex);
        }
    }

    private void sendToDlq(ConsumerRecord<String, String> record, String topic, String errorCode, Exception ex) {
        String traceId = extractTraceId(record);
        String errorMessage = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        DlqEvent dlqEvent = new DlqEvent(
                traceId,
                topic,
                "fetcher-service",
                errorCode,
                errorMessage,
                Instant.now(),
                record.value()
        );
        eventPublisherPort.publishDlq(record.key(), dlqEvent);
    }

    static String extractTraceId(ConsumerRecord<?, ?> record) {
        var header = record.headers().lastHeader(EventHeaders.TRACE_ID);
        if (header != null && header.value() != null) {
            String traceId = new String(header.value(), StandardCharsets.UTF_8);
            if (!traceId.isBlank()) {
                return traceId;
            }
        }
        return UuidV7.randomUuidString();
    }
}
