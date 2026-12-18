package io.webvisitor.controlplane.strategy.application;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.webvisitor.controlplane.common.ResourceNotFoundException;
import io.webvisitor.controlplane.outbox.application.OutboxService;
import io.webvisitor.controlplane.strategy.adapter.persistence.StrategyEntity;
import io.webvisitor.controlplane.strategy.adapter.persistence.StrategyRepository;
import io.webvisitor.controlplane.target.adapter.persistence.TargetEntity;
import io.webvisitor.controlplane.target.adapter.persistence.TargetRepository;
import io.webvisitor.controlplane.target.application.TargetService;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.enums.DeliveryMode;
import io.webvisitor.contracts.enums.StrategyStatus;
import io.webvisitor.contracts.events.StrategyUpdateEvent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class StrategyService {

    private static final String DEFAULT_STRATEGIES_API_PREFIX = "/internal/v1/strategies/";
    private static final Set<String> ALLOWED_AUTHORS = Set.of("MANUAL", "LLM_AGENT");

    private final TargetRepository targetRepository;
    private final StrategyRepository strategyRepository;
    private final OutboxService outboxService;
    private final Counter strategyUpdatesCounter;
    private final String strategiesApiPrefix;

    public StrategyService(
            TargetRepository targetRepository,
            StrategyRepository strategyRepository,
            OutboxService outboxService,
            MeterRegistry meterRegistry
    ) {
        this(targetRepository, strategyRepository, outboxService, meterRegistry, DEFAULT_STRATEGIES_API_PREFIX);
    }

    @Autowired
    public StrategyService(
            TargetRepository targetRepository,
            StrategyRepository strategyRepository,
            OutboxService outboxService,
            MeterRegistry meterRegistry,
            @Value("${control-plane.strategies-api-prefix:/internal/v1/strategies/}") String strategiesApiPrefix
    ) {
        if (strategiesApiPrefix == null || !strategiesApiPrefix.startsWith("/") || !strategiesApiPrefix.endsWith("/")) {
            throw new IllegalArgumentException(
                    "control-plane.strategies-api-prefix must start and end with '/', got: " + strategiesApiPrefix
            );
        }
        this.targetRepository = targetRepository;
        this.strategyRepository = strategyRepository;
        this.outboxService = outboxService;
        this.strategiesApiPrefix = strategiesApiPrefix;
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
        TargetService.validateIdentifier(targetId, "target id");
        TargetService.validateIdentifier(nodeId, "node_id");
        if (scriptBody == null || scriptBody.isBlank()) {
            throw new IllegalArgumentException("script_body must not be null or blank");
        }
        String author = resolveAndValidateAuthor(createdBy);

        // Acquire PESSIMISTIC_WRITE lock on target row to serialize concurrent version bumps.
        TargetEntity target = targetRepository.findByIdForUpdate(targetId)
                .orElseThrow(() -> new ResourceNotFoundException("Target not found: " + targetId));

        Instant now = Instant.now();
        strategyRepository.findByTargetIdAndNodeIdAndStatus(targetId, nodeId, StrategyStatus.ACTIVE)
                .ifPresent(existing -> {
                    existing.archive(now);
                    strategyRepository.saveAndFlush(existing);
                });

        int nextVersion = strategyRepository.findMaxVersion(targetId, nodeId) + 1;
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
                ? strategiesApiPrefix + targetId + "/" + nodeId + "/versions/" + created.getVersion()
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
        incrementUpdatesCounterAfterCommit();
        return created;
    }

    @Transactional(readOnly = true)
    public StrategyEntity getStrategyVersion(String targetId, String nodeId, int version) {
        TargetService.validateIdentifier(targetId, "target id");
        TargetService.validateIdentifier(nodeId, "node_id");
        if (version <= 0) {
            throw new IllegalArgumentException("strategy version must be > 0, got: " + version);
        }
        return strategyRepository.findByTargetIdAndNodeIdAndVersion(targetId, nodeId, version)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Strategy not found: " + targetId + "/" + nodeId + " v" + version
                ));
    }

    private void incrementUpdatesCounterAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    strategyUpdatesCounter.increment();
                }
            });
        } else {
            strategyUpdatesCounter.increment();
        }
    }

    private static String resolveAndValidateAuthor(String createdBy) {
        if (createdBy == null) {
            return "MANUAL";
        }
        if (createdBy.isBlank() || !ALLOWED_AUTHORS.contains(createdBy)) {
            throw new IllegalArgumentException(
                    "Invalid created_by '" + createdBy + "' (allowed: " + ALLOWED_AUTHORS + ")"
            );
        }
        return createdBy;
    }

    private static DeliveryMode resolveDeliveryMode(TargetEntity target) {
        Map<String, Object> policy = target.getPolicy();
        Object raw = policy != null ? policy.get("delivery_mode") : null;
        if (raw == null || "inline".equals(raw)) {
            return DeliveryMode.INLINE;
        }
        if ("reference".equals(raw)) {
            return DeliveryMode.REFERENCE;
        }
        throw new IllegalStateException("Unknown delivery_mode in target policy: " + raw);
    }
}
