package io.webvisitor.controlplane.outbox.application;

import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventEntity;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventRepository;
import io.webvisitor.contracts.util.UuidV7;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;

/**
 * Enqueues domain events into {@code outbox_events} within the caller's database transaction.
 */
@Service
public class OutboxService {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;

    public OutboxService(OutboxEventRepository outboxEventRepository, ObjectMapper objectMapper) {
        this.outboxEventRepository = outboxEventRepository;
        this.objectMapper = objectMapper;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public OutboxEventEntity enqueue(
            String aggregateType,
            String aggregateId,
            String topic,
            String eventKey,
            Object eventPayload
    ) {
        Map<String, Object> payloadMap = objectMapper.convertValue(eventPayload, MAP_TYPE);
        OutboxEventEntity entity = new OutboxEventEntity(
                UuidV7.randomUuid(),
                aggregateType,
                aggregateId,
                topic,
                eventKey,
                payloadMap,
                Instant.now()
        );
        return outboxEventRepository.save(entity);
    }
}
