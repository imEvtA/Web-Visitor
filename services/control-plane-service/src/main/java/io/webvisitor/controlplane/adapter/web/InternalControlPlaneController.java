package io.webvisitor.controlplane.adapter.web;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.webvisitor.controlplane.graph.adapter.persistence.EndpointGraphEntity;
import io.webvisitor.controlplane.graph.application.GraphService;
import io.webvisitor.controlplane.strategy.adapter.persistence.StrategyEntity;
import io.webvisitor.controlplane.strategy.application.StrategyService;
import io.webvisitor.controlplane.target.adapter.persistence.TargetEntity;
import io.webvisitor.controlplane.target.application.TargetService;
import io.webvisitor.contracts.enums.StrategyStatus;
import io.webvisitor.contracts.enums.TargetStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Internal Stage 1 administrative REST API for managing targets, graphs, and JS strategies.
 */
@RestController
@RequestMapping("/internal/v1")
public class InternalControlPlaneController {

    private final TargetService targetService;
    private final GraphService graphService;
    private final StrategyService strategyService;

    public InternalControlPlaneController(
            TargetService targetService,
            GraphService graphService,
            StrategyService strategyService
    ) {
        this.targetService = targetService;
        this.graphService = graphService;
        this.strategyService = strategyService;
    }

    @PostMapping("/targets")
    @ResponseStatus(HttpStatus.CREATED)
    public TargetResponse createTarget(@Valid @RequestBody CreateTargetRequest request) {
        TargetEntity created = targetService.createTarget(
                request.id(),
                request.name(),
                request.status(),
                request.policy(),
                request.outputSchema()
        );
        return TargetResponse.from(created);
    }

    @GetMapping("/targets/{targetId}")
    public TargetResponse getTarget(@PathVariable("targetId") String targetId) {
        return TargetResponse.from(targetService.getTarget(targetId));
    }

    @PatchMapping("/targets/{targetId}/status")
    public TargetResponse updateTargetStatus(
            @PathVariable("targetId") String targetId,
            @Valid @RequestBody UpdateTargetStatusRequest request
    ) {
        return TargetResponse.from(targetService.updateStatus(targetId, request.status()));
    }

    @PostMapping("/targets/{targetId}/graphs")
    @ResponseStatus(HttpStatus.CREATED)
    public GraphResponse createGraph(
            @PathVariable("targetId") String targetId,
            @Valid @RequestBody CreateGraphRequest request
    ) {
        EndpointGraphEntity created = graphService.createAndActivateGraph(targetId, request.graphDefinition());
        return GraphResponse.from(created);
    }

    @PostMapping("/targets/{targetId}/strategies")
    @ResponseStatus(HttpStatus.CREATED)
    public StrategyResponse createStrategy(
            @PathVariable("targetId") String targetId,
            @Valid @RequestBody CreateStrategyRequest request
    ) {
        StrategyEntity created = strategyService.createAndActivateStrategy(
                targetId,
                request.nodeId(),
                request.scriptBody(),
                request.createdBy()
        );
        return StrategyResponse.from(created);
    }

    @GetMapping("/strategies/{targetId}/{nodeId}/versions/{version}")
    public StrategyResponse getStrategyVersion(
            @PathVariable("targetId") String targetId,
            @PathVariable("nodeId") String nodeId,
            @PathVariable("version") int version
    ) {
        return StrategyResponse.from(strategyService.getStrategyVersion(targetId, nodeId, version));
    }

    public record CreateTargetRequest(
            @NotBlank @Size(max = 128) @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._-]*$") String id,
            @NotBlank @Size(max = 255) String name,
            TargetStatus status,
            @NotNull Map<String, Object> policy,
            @JsonProperty("output_schema") @NotNull Map<String, Object> outputSchema
    ) {
    }

    public record UpdateTargetStatusRequest(@NotNull TargetStatus status) {
    }

    public record CreateGraphRequest(
            @JsonProperty("graph_definition") @NotNull Map<String, Object> graphDefinition
    ) {
    }

    public record CreateStrategyRequest(
            @JsonProperty("node_id") @NotBlank @Size(max = 128) @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._-]*$") String nodeId,
            @JsonProperty("script_body") @NotBlank String scriptBody,
            @JsonProperty("created_by") @Size(max = 32) String createdBy
    ) {
    }

    public record TargetResponse(
            String id,
            String name,
            TargetStatus status,
            Map<String, Object> policy,
            @JsonProperty("output_schema") Map<String, Object> outputSchema,
            @JsonProperty("lock_version") int lockVersion,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt
    ) {
        static TargetResponse from(TargetEntity entity) {
            return new TargetResponse(
                    entity.getId(),
                    entity.getName(),
                    entity.getStatus(),
                    entity.getPolicy(),
                    entity.getOutputSchema(),
                    entity.getLockVersion(),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt()
            );
        }
    }

    public record GraphResponse(
            UUID id,
            @JsonProperty("target_id") String targetId,
            int version,
            @JsonProperty("is_active") boolean active,
            @JsonProperty("graph_definition") Map<String, Object> graphDefinition,
            @JsonProperty("created_at") Instant createdAt
    ) {
        static GraphResponse from(EndpointGraphEntity entity) {
            return new GraphResponse(
                    entity.getId(),
                    entity.getTargetId(),
                    entity.getVersion(),
                    entity.isActive(),
                    entity.getGraphDefinition(),
                    entity.getCreatedAt()
            );
        }
    }

    public record StrategyResponse(
            UUID id,
            @JsonProperty("target_id") String targetId,
            @JsonProperty("node_id") String nodeId,
            int version,
            StrategyStatus status,
            String language,
            @JsonProperty("script_body") String scriptBody,
            @JsonProperty("created_by") String createdBy,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt
    ) {
        static StrategyResponse from(StrategyEntity entity) {
            return new StrategyResponse(
                    entity.getId(),
                    entity.getTargetId(),
                    entity.getNodeId(),
                    entity.getVersion(),
                    entity.getStatus(),
                    entity.getLanguage(),
                    entity.getScriptBody(),
                    entity.getCreatedBy(),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt()
            );
        }
    }
}
