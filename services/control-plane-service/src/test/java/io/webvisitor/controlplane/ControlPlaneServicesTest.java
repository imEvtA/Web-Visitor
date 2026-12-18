package io.webvisitor.controlplane;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.webvisitor.controlplane.common.ConflictException;
import io.webvisitor.controlplane.common.PolicyValidationException;
import io.webvisitor.controlplane.graph.adapter.persistence.EndpointGraphEntity;
import io.webvisitor.controlplane.graph.adapter.persistence.EndpointGraphRepository;
import io.webvisitor.controlplane.graph.application.GraphService;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventEntity;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventRepository;
import io.webvisitor.controlplane.outbox.application.OutboxService;
import io.webvisitor.controlplane.strategy.adapter.persistence.StrategyEntity;
import io.webvisitor.controlplane.strategy.adapter.persistence.StrategyRepository;
import io.webvisitor.controlplane.strategy.application.StrategyService;
import io.webvisitor.controlplane.target.adapter.persistence.TargetEntity;
import io.webvisitor.controlplane.target.adapter.persistence.TargetRepository;
import io.webvisitor.controlplane.target.application.TargetService;
import io.webvisitor.controlplane.target.domain.PolicyValidator;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.enums.DeliveryMode;
import io.webvisitor.contracts.enums.StrategyStatus;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.contracts.events.StrategyUpdateEvent;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ControlPlaneServicesTest {

    @Test
    void targetServiceValidatesPolicyRejectsDuplicatesAndPublishesStatusUpdate() {
        TargetRepository targetRepository = mock(TargetRepository.class);
        EndpointGraphRepository graphRepository = mock(EndpointGraphRepository.class);
        OutboxService outboxService = mock(OutboxService.class);
        TargetService service = new TargetService(
                targetRepository,
                graphRepository,
                new PolicyValidator(),
                outboxService
        );

        assertThrows(PolicyValidationException.class, () -> service.createTarget(
                "bad",
                "Bad",
                TargetStatus.ACTIVE,
                Map.of("validation_mode", "async", "fallback", "sync_retry"),
                Map.of("type", "object")
        ));

        when(targetRepository.existsById("t1")).thenReturn(true);
        assertThrows(ConflictException.class, () -> service.createTarget(
                "t1",
                "Target 1",
                TargetStatus.ACTIVE,
                Map.of("validation_mode", "async"),
                Map.of("type", "object")
        ));

        TargetEntity existing = new TargetEntity(
                "t1",
                "Target 1",
                TargetStatus.ACTIVE,
                Map.of("validation_mode", "async"),
                Map.of("type", "object"),
                Instant.now()
        );
        EndpointGraphEntity activeGraph = new EndpointGraphEntity(
                UUID.randomUUID(),
                "t1",
                3,
                true,
                Map.of("nodes", List.of("events-html")),
                Instant.now()
        );
        when(targetRepository.findByIdForUpdate("t1")).thenReturn(Optional.of(existing));
        when(targetRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(graphRepository.findByTargetIdAndActiveTrue("t1")).thenReturn(Optional.of(activeGraph));

        assertThrows(IllegalArgumentException.class, () -> service.createTarget(
                "bad:colon", "Bad", TargetStatus.ACTIVE, Map.of(), Map.of()
        ));
        assertThrows(IllegalArgumentException.class, () -> service.createTarget(
                ".", "Dot", TargetStatus.ACTIVE, Map.of(), Map.of()
        ));
        assertThrows(IllegalArgumentException.class, () -> service.createTarget(
                "..", "DotDot", TargetStatus.ACTIVE, Map.of(), Map.of()
        ));
        assertThrows(IllegalArgumentException.class, () -> service.createTarget(
                ".hidden", "Hidden", TargetStatus.ACTIVE, Map.of(), Map.of()
        ));
        assertThrows(IllegalArgumentException.class, () -> service.getTarget(".."));

        TargetEntity updated = service.updateStatus("t1", TargetStatus.PAUSED);
        assertEquals(TargetStatus.PAUSED, updated.getStatus());

        ArgumentCaptor<GraphUpdateEvent> eventCaptor = ArgumentCaptor.forClass(GraphUpdateEvent.class);
        verify(outboxService).enqueue(eq("TARGET"), eq("t1"), eq(Topics.GRAPH_UPDATES), eq("t1"), eventCaptor.capture());
        assertEquals(TargetStatus.PAUSED, eventCaptor.getValue().targetStatus());
        assertEquals(3, eventCaptor.getValue().graphVersion());

        // Updating status without an active graph succeeds without enqueuing an outbox event
        when(graphRepository.findByTargetIdAndActiveTrue("t1")).thenReturn(Optional.empty());
        TargetEntity resumed = service.updateStatus("t1", TargetStatus.ACTIVE);
        assertEquals(TargetStatus.ACTIVE, resumed.getStatus());
        verify(outboxService, times(1)).enqueue(any(), any(), any(), any(), any());
    }

    @Test
    void graphServiceDeactivatesPreviousGraphFlushesAndEnqueuesOutbox() {
        TargetRepository targetRepository = mock(TargetRepository.class);
        EndpointGraphRepository graphRepository = mock(EndpointGraphRepository.class);
        OutboxService outboxService = mock(OutboxService.class);
        GraphService service = new GraphService(targetRepository, graphRepository, outboxService);

        TargetEntity target = new TargetEntity(
                "t1",
                "Target 1",
                TargetStatus.ACTIVE,
                Map.of("validation_mode", "sync"),
                Map.of("type", "object"),
                Instant.now()
        );
        EndpointGraphEntity previous = new EndpointGraphEntity(
                UUID.randomUUID(),
                "t1",
                1,
                true,
                Map.of("nodes", List.of(Map.of("id", "old", "url", "http://mock:8089/old", "root", true))),
                Instant.now()
        );
        when(targetRepository.findByIdForUpdate("t1")).thenReturn(Optional.of(target));
        when(graphRepository.findByTargetIdAndActiveTrue("t1")).thenReturn(Optional.of(previous));
        when(graphRepository.findMaxVersionByTargetId("t1")).thenReturn(1);
        when(graphRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        assertThrows(PolicyValidationException.class, () -> service.createAndActivateGraph(
                "t1",
                Map.of(
                        "nodes", List.of(
                                Map.of("id", "root", "url", "http://mock:8089/root", "root", true, "terminal", true),
                                Map.of("id", "child", "url", "http://mock:8089/child")
                        ),
                        "transitions", List.of(Map.of("from", "root", "to", "child"))
                )
        ));

        EndpointGraphEntity created = service.createAndActivateGraph(
                "t1",
                Map.of("nodes", List.of(Map.of("id", "new", "url", "http://mock:8089/new", "root", true)))
        );

        assertFalse(previous.isActive());
        verify(graphRepository).saveAndFlush(previous);
        assertEquals(2, created.getVersion());
        verify(outboxService).enqueue(eq("GRAPH"), eq("t1"), eq(Topics.GRAPH_UPDATES), eq("t1"), any(GraphUpdateEvent.class));

        // Target policy max_concurrency and task_timeout_ms override graph_definition
        TargetEntity strictPolicyTarget = new TargetEntity(
                "t-strict",
                "Strict Policy Target",
                TargetStatus.ACTIVE,
                Map.of("validation_mode", "sync", "max_concurrency", 2, "task_timeout_ms", 2_000),
                Map.of("type", "object"),
                Instant.now()
        );
        when(targetRepository.findByIdForUpdate("t-strict")).thenReturn(Optional.of(strictPolicyTarget));
        when(graphRepository.findByTargetIdAndActiveTrue("t-strict")).thenReturn(Optional.empty());
        when(graphRepository.findMaxVersionByTargetId("t-strict")).thenReturn(0);

        assertThrows(PolicyValidationException.class, () -> service.createAndActivateGraph(
                "t-strict",
                Map.of(
                        "max_concurrency", 8,
                        "nodes", List.of(Map.of("id", "root", "url", "http://mock:8089/root", "root", true, "max_concurrency", 4))
                )
        ));
        assertThrows(PolicyValidationException.class, () -> service.createAndActivateGraph(
                "t-strict",
                Map.of(
                        "task_timeout_ms", 5_000,
                        "nodes", List.of(Map.of("id", "root", "url", "http://mock:8089/root", "root", true, "timeout_ms", 3_000))
                )
        ));
    }

    @Test
    void strategyServiceArchivesPreviousSupportsInlineAndReferenceAndIncrementsMetric() {
        TargetRepository targetRepository = mock(TargetRepository.class);
        StrategyRepository strategyRepository = mock(StrategyRepository.class);
        OutboxService outboxService = mock(OutboxService.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        StrategyService service = new StrategyService(targetRepository, strategyRepository, outboxService, meterRegistry);

        TargetEntity inlineTarget = new TargetEntity(
                "t-inline",
                "Inline",
                TargetStatus.ACTIVE,
                Map.of("delivery_mode", "inline"),
                Map.of("type", "object"),
                Instant.now()
        );
        StrategyEntity oldActive = new StrategyEntity(
                UUID.randomUUID(),
                "t-inline",
                "seats-api",
                1,
                StrategyStatus.ACTIVE,
                "JS",
                "old",
                "MANUAL",
                Instant.now()
        );
        when(targetRepository.findByIdForUpdate("t-inline")).thenReturn(Optional.of(inlineTarget));
        when(strategyRepository.findByTargetIdAndNodeIdAndStatus("t-inline", "seats-api", StrategyStatus.ACTIVE))
                .thenReturn(Optional.of(oldActive));
        when(strategyRepository.findMaxVersion("t-inline", "seats-api")).thenReturn(1);
        when(strategyRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        StrategyEntity inlineCreated = service.createAndActivateStrategy(
                "t-inline",
                "seats-api",
                "function parse(ctx){return {};}",
                null
        );

        assertEquals(StrategyStatus.ARCHIVED, oldActive.getStatus());
        verify(strategyRepository).saveAndFlush(oldActive);
        assertEquals(2, inlineCreated.getVersion());
        assertEquals("MANUAL", inlineCreated.getCreatedBy());

        ArgumentCaptor<StrategyUpdateEvent> eventCaptor = ArgumentCaptor.forClass(StrategyUpdateEvent.class);
        verify(outboxService).enqueue(
                eq("STRATEGY"),
                eq("t-inline:seats-api"),
                eq(Topics.STRATEGY_UPDATES),
                eq("t-inline:seats-api"),
                eventCaptor.capture()
        );
        assertEquals(DeliveryMode.INLINE, eventCaptor.getValue().deliveryMode());
        assertNotNull(eventCaptor.getValue().scriptBody());
        assertNull(eventCaptor.getValue().scriptUri());

        // Reference mode
        TargetEntity refTarget = new TargetEntity(
                "t-ref",
                "Ref",
                TargetStatus.ACTIVE,
                Map.of("delivery_mode", "reference"),
                Map.of("type", "object"),
                Instant.now()
        );
        when(targetRepository.findByIdForUpdate("t-ref")).thenReturn(Optional.of(refTarget));
        when(strategyRepository.findByTargetIdAndNodeIdAndStatus("t-ref", "news", StrategyStatus.ACTIVE))
                .thenReturn(Optional.empty());
        when(strategyRepository.findMaxVersion("t-ref", "news")).thenReturn(0);

        assertThrows(IllegalArgumentException.class, () -> service.createAndActivateStrategy(
                "t-ref", "bad:node", "function parse(ctx){return {};}", "MANUAL"
        ));
        assertThrows(IllegalArgumentException.class, () -> service.createAndActivateStrategy(
                "t-ref", ".", "function parse(ctx){return {};}", "MANUAL"
        ));
        assertThrows(IllegalArgumentException.class, () -> service.createAndActivateStrategy(
                "t-ref", "..", "function parse(ctx){return {};}", "MANUAL"
        ));
        assertThrows(IllegalArgumentException.class, () -> service.createAndActivateStrategy(
                "t-ref", "news", "function parse(ctx){return {};}", "   "
        ));
        assertThrows(IllegalArgumentException.class, () -> service.createAndActivateStrategy(
                "t-ref", "news", "function parse(ctx){return {};}", ""
        ));
        assertThrows(IllegalArgumentException.class, () -> service.createAndActivateStrategy(
                "t-ref", "news", "function parse(ctx){return {};}", "UNKNOWN_AUTHOR"
        ));

        TargetEntity badDeliveryTarget = new TargetEntity(
                "t-bad-delivery",
                "BadDelivery",
                TargetStatus.ACTIVE,
                Map.of("delivery_mode", "s3"),
                Map.of("type", "object"),
                Instant.now()
        );
        when(targetRepository.findByIdForUpdate("t-bad-delivery")).thenReturn(Optional.of(badDeliveryTarget));
        when(strategyRepository.findByTargetIdAndNodeIdAndStatus("t-bad-delivery", "news", StrategyStatus.ACTIVE))
                .thenReturn(Optional.empty());
        when(strategyRepository.findMaxVersion("t-bad-delivery", "news")).thenReturn(0);
        assertThrows(IllegalStateException.class, () -> service.createAndActivateStrategy(
                "t-bad-delivery", "news", "function parse(ctx){return {};}", "MANUAL"
        ));

        service.createAndActivateStrategy("t-ref", "news", "function parse(ctx){return {};}", "LLM_AGENT");
        verify(strategyRepository, times(1)).saveAndFlush(any());
        verify(outboxService).enqueue(
                eq("STRATEGY"),
                eq("t-ref:news"),
                eq(Topics.STRATEGY_UPDATES),
                eq("t-ref:news"),
                eventCaptor.capture()
        );
        StrategyUpdateEvent refEvent = eventCaptor.getValue();
        assertEquals(DeliveryMode.REFERENCE, refEvent.deliveryMode());
        assertNull(refEvent.scriptBody());
        assertEquals("/internal/v1/strategies/t-ref/news/versions/1", refEvent.scriptUri());
        assertEquals(2.0, meterRegistry.counter("visitor_strategy_updates_total").count());
    }

    @Test
    void outboxServiceGeneratesUuidV7Identifiers() {
        OutboxEventRepository repository = mock(OutboxEventRepository.class);
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        OutboxService outboxService = new OutboxService(repository, JsonMapper.builder().build());

        OutboxEventEntity saved = outboxService.enqueue(
                "TARGET",
                "t1",
                Topics.GRAPH_UPDATES,
                "t1",
                Map.of("target_id", "t1")
        );

        assertEquals(7, saved.getId().version());
        assertEquals(2, saved.getId().variant());
        verify(repository, never()).countByStatus(any());
    }
}
