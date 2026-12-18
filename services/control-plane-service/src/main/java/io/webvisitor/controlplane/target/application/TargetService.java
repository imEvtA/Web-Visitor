package io.webvisitor.controlplane.target.application;

import io.webvisitor.controlplane.common.ConflictException;
import io.webvisitor.controlplane.common.ResourceNotFoundException;
import io.webvisitor.controlplane.graph.adapter.persistence.EndpointGraphRepository;
import io.webvisitor.controlplane.outbox.application.OutboxService;
import io.webvisitor.controlplane.target.adapter.persistence.TargetEntity;
import io.webvisitor.controlplane.target.adapter.persistence.TargetRepository;
import io.webvisitor.controlplane.target.domain.PolicyValidator;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.regex.Pattern;

@Service
public class TargetService {

    public static final Pattern SAFE_IDENTIFIER_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");

    private final TargetRepository targetRepository;
    private final EndpointGraphRepository graphRepository;
    private final PolicyValidator policyValidator;
    private final OutboxService outboxService;

    public TargetService(
            TargetRepository targetRepository,
            EndpointGraphRepository graphRepository,
            PolicyValidator policyValidator,
            OutboxService outboxService
    ) {
        this.targetRepository = targetRepository;
        this.graphRepository = graphRepository;
        this.policyValidator = policyValidator;
        this.outboxService = outboxService;
    }

    @Transactional
    public TargetEntity createTarget(
            String id,
            String name,
            TargetStatus initialStatus,
            Map<String, Object> policy,
            Map<String, Object> outputSchema
    ) {
        validateIdentifier(id, "target id");
        if (name == null || name.isBlank() || name.length() > 255) {
            throw new IllegalArgumentException("target name must be 1..255 non-blank characters");
        }
        policyValidator.validate(policy, outputSchema);
        if (targetRepository.existsById(id)) {
            throw new ConflictException("Target already exists: " + id);
        }
        TargetStatus status = initialStatus != null ? initialStatus : TargetStatus.ACTIVE;
        TargetEntity entity = new TargetEntity(id, name, status, policy, outputSchema, Instant.now());
        return targetRepository.save(entity);
    }

    @Transactional(readOnly = true)
    public TargetEntity getTarget(String id) {
        validateIdentifier(id, "target id");
        return targetRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Target not found: " + id));
    }

    @Transactional
    public TargetEntity updateStatus(String id, TargetStatus newStatus) {
        validateIdentifier(id, "target id");
        if (newStatus == null) {
            throw new IllegalArgumentException("status must not be null");
        }
        // Acquire PESSIMISTIC_WRITE lock on target row to serialize with concurrent graph activations.
        TargetEntity target = targetRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Target not found: " + id));
        Instant now = Instant.now();
        target.setStatus(newStatus, now);
        TargetEntity saved = targetRepository.save(target);

        graphRepository.findByTargetIdAndActiveTrue(id).ifPresent(activeGraph -> {
            GraphUpdateEvent event = new GraphUpdateEvent(
                    id,
                    activeGraph.getVersion(),
                    saved.getStatus(),
                    saved.getPolicy(),
                    activeGraph.getGraphDefinition(),
                    now
            );
            outboxService.enqueue("TARGET", id, Topics.GRAPH_UPDATES, id, event);
        });
        return saved;
    }

    public static void validateIdentifier(String value, String fieldName) {
        if (value == null || !SAFE_IDENTIFIER_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    fieldName + " must match " + SAFE_IDENTIFIER_PATTERN.pattern() + ", got: " + value
            );
        }
    }
}
