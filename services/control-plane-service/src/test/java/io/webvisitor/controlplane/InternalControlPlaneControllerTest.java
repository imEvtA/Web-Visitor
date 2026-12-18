package io.webvisitor.controlplane;

import io.webvisitor.controlplane.adapter.web.InternalControlPlaneController;
import io.webvisitor.controlplane.common.ConflictException;
import io.webvisitor.controlplane.common.GlobalExceptionHandler;
import io.webvisitor.controlplane.common.PolicyValidationException;
import io.webvisitor.controlplane.common.ResourceNotFoundException;
import io.webvisitor.controlplane.graph.adapter.persistence.EndpointGraphEntity;
import io.webvisitor.controlplane.graph.application.GraphService;
import io.webvisitor.controlplane.strategy.adapter.persistence.StrategyEntity;
import io.webvisitor.controlplane.strategy.application.StrategyService;
import io.webvisitor.controlplane.target.adapter.persistence.TargetEntity;
import io.webvisitor.controlplane.target.application.TargetService;
import io.webvisitor.contracts.enums.StrategyStatus;
import io.webvisitor.contracts.enums.TargetStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class InternalControlPlaneControllerTest {

    private TargetService targetService;
    private GraphService graphService;
    private StrategyService strategyService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        targetService = mock(TargetService.class);
        graphService = mock(GraphService.class);
        strategyService = mock(StrategyService.class);
        InternalControlPlaneController controller =
                new InternalControlPlaneController(targetService, graphService, strategyService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void supportsAllSixInternalEndpointsAndErrorStatuses() throws Exception {
        Instant now = Instant.parse("2026-12-14T00:00:00Z");
        TargetEntity target = new TargetEntity(
                "t1",
                "Tickets",
                TargetStatus.ACTIVE,
                Map.of("validation_mode", "async"),
                Map.of("type", "object"),
                now
        );
        when(targetService.createTarget(eq("t1"), eq("Tickets"), any(), any(), any())).thenReturn(target);
        when(targetService.getTarget("t1")).thenReturn(target);
        when(targetService.updateStatus("t1", TargetStatus.PAUSED)).thenReturn(
                new TargetEntity("t1", "Tickets", TargetStatus.PAUSED, target.getPolicy(), target.getOutputSchema(), now)
        );

        mockMvc.perform(post("/internal/v1/targets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "id": "t1",
                                  "name": "Tickets",
                                  "policy": { "validation_mode": "async" },
                                  "output_schema": { "type": "object" }
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("t1"));

        mockMvc.perform(get("/internal/v1/targets/t1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        mockMvc.perform(patch("/internal/v1/targets/t1/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PAUSED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));

        EndpointGraphEntity graph = new EndpointGraphEntity(
                UUID.randomUUID(),
                "t1",
                1,
                true,
                Map.of("nodes", Map.of()),
                now
        );
        when(graphService.createAndActivateGraph(eq("t1"), any())).thenReturn(graph);
        mockMvc.perform(post("/internal/v1/targets/t1/graphs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"graph_definition\":{\"nodes\":{}}}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.is_active").value(true));

        StrategyEntity strategy = new StrategyEntity(
                UUID.randomUUID(),
                "t1",
                "seats",
                1,
                StrategyStatus.ACTIVE,
                "JS",
                "function parse(ctx){return {};}",
                "MANUAL",
                now
        );
        when(strategyService.createAndActivateStrategy(eq("t1"), eq("seats"), any(), any())).thenReturn(strategy);
        when(strategyService.getStrategyVersion("t1", "seats", 1)).thenReturn(strategy);

        mockMvc.perform(post("/internal/v1/targets/t1/strategies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"node_id\":\"seats\",\"script_body\":\"function parse(ctx){return {};}\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(1));

        mockMvc.perform(get("/internal/v1/strategies/t1/seats/versions/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.script_body").value("function parse(ctx){return {};}"));

        when(targetService.createTarget(eq("bad"), any(), any(), any(), any()))
                .thenThrow(new PolicyValidationException("Incompatible options"));
        mockMvc.perform(post("/internal/v1/targets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"bad\",\"name\":\"Bad\",\"policy\":{},\"output_schema\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Incompatible options"));

        when(targetService.getTarget("missing")).thenThrow(new ResourceNotFoundException("Not found"));
        mockMvc.perform(get("/internal/v1/targets/missing"))
                .andExpect(status().isNotFound());

        when(targetService.createTarget(eq("dup"), any(), any(), any(), any()))
                .thenThrow(new ConflictException("Already exists"));
        mockMvc.perform(post("/internal/v1/targets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"dup\",\"name\":\"Dup\",\"policy\":{},\"output_schema\":{}}"))
                .andExpect(status().isConflict());

        // Invalid identifier with ':' or dot-traversal '.' / '..' rejected with 400 Bad Request
        mockMvc.perform(post("/internal/v1/targets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"bad:id\",\"name\":\"Bad\",\"policy\":{},\"output_schema\":{}}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/internal/v1/targets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\".\",\"name\":\"Dot\",\"policy\":{},\"output_schema\":{}}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/internal/v1/targets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"..\",\"name\":\"DotDot\",\"policy\":{},\"output_schema\":{}}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/internal/v1/targets/t1/strategies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"node_id\":\".\",\"script_body\":\"function parse(ctx){return {};}\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/internal/v1/targets/t1/strategies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"node_id\":\"..\",\"script_body\":\"function parse(ctx){return {};}\"}"))
                .andExpect(status().isBadRequest());

        // Malformed JSON -> 400 Bad Request
        mockMvc.perform(post("/internal/v1/targets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Malformed JSON request body"));

        // Null exception message must NOT cause NPE 500
        when(targetService.getTarget("nullmsg")).thenThrow(new ResourceNotFoundException(null));
        mockMvc.perform(get("/internal/v1/targets/nullmsg"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("Resource not found"));
    }
}
