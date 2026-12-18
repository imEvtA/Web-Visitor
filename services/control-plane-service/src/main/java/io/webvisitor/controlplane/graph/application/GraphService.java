package io.webvisitor.controlplane.graph.application;

import io.webvisitor.controlplane.common.PolicyValidationException;
import io.webvisitor.controlplane.common.ResourceNotFoundException;
import io.webvisitor.controlplane.graph.adapter.persistence.EndpointGraphEntity;
import io.webvisitor.controlplane.graph.adapter.persistence.EndpointGraphRepository;
import io.webvisitor.controlplane.outbox.application.OutboxService;
import io.webvisitor.controlplane.target.adapter.persistence.TargetEntity;
import io.webvisitor.controlplane.target.adapter.persistence.TargetRepository;
import io.webvisitor.controlplane.target.application.TargetService;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.traversal.validation.GraphDefinitionValidator;
import io.webvisitor.traversal.validation.GraphValidationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Service
public class GraphService {

    private final TargetRepository targetRepository;
    private final EndpointGraphRepository graphRepository;
    private final OutboxService outboxService;
    private final GraphDefinitionValidator graphDefinitionValidator = new GraphDefinitionValidator();

    public GraphService(
            TargetRepository targetRepository,
            EndpointGraphRepository graphRepository,
            OutboxService outboxService
    ) {
        this.targetRepository = targetRepository;
        this.graphRepository = graphRepository;
        this.outboxService = outboxService;
    }

    @Transactional
    public EndpointGraphEntity createAndActivateGraph(String targetId, Map<String, Object> graphDefinition) {
        TargetService.validateIdentifier(targetId, "target id");
        if (graphDefinition == null) {
            throw new IllegalArgumentException("graph_definition must not be null");
        }
        // Acquire PESSIMISTIC_WRITE lock on target row to serialize version bumps & status updates.
        TargetEntity target = targetRepository.findByIdForUpdate(targetId)
                .orElseThrow(() -> new ResourceNotFoundException("Target not found: " + targetId));

        try {
            graphDefinitionValidator.validate(graphDefinition, target.getPolicy());
        } catch (GraphValidationException ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : "Invalid graph definition";
            throw new PolicyValidationException(msg, ex);
        }

        graphRepository.findByTargetIdAndActiveTrue(targetId).ifPresent(existing -> {
            existing.deactivate();
            graphRepository.saveAndFlush(existing);
        });

        int nextVersion = graphRepository.findMaxVersionByTargetId(targetId) + 1;
        Instant now = Instant.now();
        EndpointGraphEntity created = graphRepository.save(new EndpointGraphEntity(
                UUID.randomUUID(),
                targetId,
                nextVersion,
                true,
                graphDefinition,
                now
        ));

        GraphUpdateEvent event = new GraphUpdateEvent(
                targetId,
                created.getVersion(),
                target.getStatus(),
                target.getPolicy(),
                created.getGraphDefinition(),
                now
        );
        outboxService.enqueue("GRAPH", targetId, Topics.GRAPH_UPDATES, targetId, event);
        return created;
    }
}
