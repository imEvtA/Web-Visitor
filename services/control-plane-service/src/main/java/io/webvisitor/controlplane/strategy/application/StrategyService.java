package io.webvisitor.controlplane.strategy.application;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.webvisitor.controlplane.common.ResourceNotFoundException;
import io.webvisitor.controlplane.outbox.application.OutboxService;
import io.webvisitor.controlplane.strategy.adapter.persistence.StrategyEntity;
import io.webvisitor.controlplane.strategy.adapter.persistence.StrategyRepository;
import io.webvisitor.controlplane.target.adapter.persistence.TargetEntity;
import io.webvisitor.controlplane.target.adapter.persistence.TargetRepository;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.enums.DeliveryMode;
import io.webvisitor.contracts.enums.StrategyStatus;
import io.webvisitor.contracts.events.StrategyUpdateEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

@Service
public class StrategyService {

    private final TargetRepository targetRepository;
    private final StrategyRepository strategyRepository;
    private final OutboxService outboxService;
    private final Counter strategyUpdatesCounter;

    public StrategyService(
            TargetRepository targetRepository,
            StrategyRepository strategyRepository,
            OutboxService outboxService,
            MeterRegistry meterRegistry
    ) {
        this.targetRepository = targetRepository;
        this.strategyRepository = strategyRepository;
        this.outboxService = outboxService;
        this.strategyUpdatesCounter = Counter.builder("visitor_strategy_updates_total")
                .description("Total number of strategy activations published")
                .register(meterRegistry);
    }

    @Transactional
    public StrategyEntity createAndActivateStrategy(
            String targetId,
            String nodeId,
            String scriptBody,
            String createdBy
    ) {
        TargetEntity target = targetRepository.findById(targetId)
                .orElseThrow(() -> new ResourceNotFoundException("Target not found: " + targetId));

        Instant now = Instant.now();
        strategyRepository.findByTargetIdAndNodeIdAndStatus(targetId, nodeId, StrategyStatus.ACTIVE)
                .ifPresent(existing -> {
                    existing.archive(now);
                    strategyRepository.saveAndFlush(existing);
                });

        int nextVersion = strategyRepository.findMaxVersion(targetId, nodeId) + 1;
        String author = (createdBy == null || createdBy.isBlank()) ? "MANUAL" : createdBy;
        StrategyEntity created = strategyRepository.save(new StrategyEntity(
                UUID.randomUUID(),
                targetId,
                nodeId,
                nextVersion,
                StrategyStatus.ACTIVE,
                "JS",
                scriptBody,
                author,
                now
        ));

        DeliveryMode deliveryMode = resolveDeliveryMode(target);
        String eventBody = deliveryMode == DeliveryMode.INLINE ? created.getScriptBody() : null;
        String eventUri = deliveryMode == DeliveryMode.REFERENCE
                ? "/internal/v1/strategies/" + targetId + "/" + nodeId + "/versions/" + created.getVersion()
                : null;

        String eventKey = targetId + ":" + nodeId;
        StrategyUpdateEvent event = new StrategyUpdateEvent(
                targetId,
                nodeId,
                created.getVersion(),
                created.getStatus(),
                deliveryMode,
                eventBody,
                eventUri,
                now
        );
        outboxService.enqueue("STRATEGY", eventKey, Topics.STRATEGY_UPDATES, eventKey, event);
        strategyUpdatesCounter.increment();
        return created;
    }

    @Transactional(readOnly = true)
    public StrategyEntity getStrategyVersion(String targetId, String nodeId, int version) {
        return strategyRepository.findByTargetIdAndNodeIdAndVersion(targetId, nodeId, version)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Strategy not found: " + targetId + "/" + nodeId + " v" + version
                ));
    }

    private static DeliveryMode resolveDeliveryMode(TargetEntity target) {
        Object raw = target.getPolicy().get("delivery_mode");
        if ("reference".equals(raw)) {
            return DeliveryMode.REFERENCE;
        }
        return DeliveryMode.INLINE;
    }
}
