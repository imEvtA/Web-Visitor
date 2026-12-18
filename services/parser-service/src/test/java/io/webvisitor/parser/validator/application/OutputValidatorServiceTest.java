package io.webvisitor.parser.validator.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.enums.EmitMode;
import io.webvisitor.contracts.enums.ValidationMode;
import io.webvisitor.contracts.enums.ValidationStatus;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.contracts.events.ExecEvent;
import io.webvisitor.contracts.events.NewPageEvent;
import io.webvisitor.contracts.events.ParsedDataEvent;
import io.webvisitor.parser.orchestrator.application.StrategyCache;
import io.webvisitor.parser.orchestrator.domain.ControlPlaneClientPort;
import io.webvisitor.parser.validator.domain.ParserEventPublisherPort;
import io.webvisitor.parser.validator.domain.TargetPolicyConfig;
import io.webvisitor.parser.vm.domain.ScriptExecutionResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class OutputValidatorServiceTest {

    private final DynamicSchemaValidator schemaValidator = new DynamicSchemaValidator(JsonMapper.builder().build());
    private final List<OutputValidatorService> createdServices = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (OutputValidatorService service : createdServices) {
            service.shutdown();
        }
        createdServices.clear();
    }

    private OutputValidatorService track(OutputValidatorService service) {
        createdServices.add(service);
        return service;
    }

    @Test
    void asyncSplitArrayEmitsPendingEventsImmediatelyAndRunsValidationAsync() throws InterruptedException {
        ParserEventPublisherPort publisher = mock(ParserEventPublisherPort.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        OutputValidatorService service = track(new OutputValidatorService(
                schemaValidator, publisher, meterRegistry, JsonMapper.builder().build()
        ));

        NewPageEvent pageEvent = new NewPageEvent(
                "trace-1", "t1", "seats", "https://mock/api/events/1/seats", Instant.now(), 200, "application/json",
                "page:t1:seats:trace-1", CompressionType.NONE, "sha256:1"
        );
        ScriptExecutionResult vmResult = ScriptExecutionResult.ok(
                List.of(Map.of("sector", "A1", "price", 1000), Map.of("sector", "VIP", "price", 5000)),
                Map.of("has_next_page", true, "next_cursor", "p2"),
                4
        );
        TargetPolicyConfig policy = new TargetPolicyConfig(
                "t1", "sniper", ValidationMode.ASYNC, EmitMode.SPLIT_ARRAY,
                Map.of("type", "object", "required", List.of("sector", "price"))
        );

        service.validateAndEmit(pageEvent, 2, vmResult, policy);

        verify(publisher).publishParsedData(eq("t1"), any(ParsedDataEvent.class));
        ArgumentCaptor<ExecEvent> execCaptor = ArgumentCaptor.forClass(ExecEvent.class);
        verify(publisher, times(2)).publishExec(eq("t1"), execCaptor.capture());
        assertEquals(ValidationStatus.PENDING_ASYNC, execCaptor.getAllValues().get(0).validationStatus());

        // Wait briefly for Virtual Thread validation metric
        long deadline = System.currentTimeMillis() + 2_000L;
        while (meterRegistry.counter("visitor_schema_validation_total", "target", "t1", "status", "valid").count() < 2.0
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(2.0, meterRegistry.counter("visitor_schema_validation_total", "target", "t1", "status", "valid").count());
    }

    @Test
    void syncModeBlocksInvalidPayloadEmitsValidPayloadAndRoutesInvalidToDlq() {
        ParserEventPublisherPort publisher = mock(ParserEventPublisherPort.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        OutputValidatorService service = track(new OutputValidatorService(
                schemaValidator, publisher, meterRegistry, JsonMapper.builder().build()
        ));

        NewPageEvent pageEvent = new NewPageEvent(
                "trace-2", "t2", "news", "https://mock/news", Instant.now(), 200, "text/html",
                "page:t2:news:trace-2", CompressionType.NONE, "sha256:2"
        );
        TargetPolicyConfig policy = new TargetPolicyConfig(
                "t2", "strict", ValidationMode.SYNC, EmitMode.SINGLE,
                Map.of("type", "object", "required", List.of("title"))
        );

        service.validateAndEmit(pageEvent, 1, ScriptExecutionResult.ok(Map.of("other", 123), Map.of(), 2), policy);

        ArgumentCaptor<ParsedDataEvent> parsedCaptor = ArgumentCaptor.forClass(ParsedDataEvent.class);
        verify(publisher).publishParsedData(eq("t2"), parsedCaptor.capture());
        assertEquals(Map.of(), parsedCaptor.getValue().transitionData());

        verify(publisher, never()).publishExec(any(), any());
        ArgumentCaptor<DlqEvent> dlqCaptor = ArgumentCaptor.forClass(DlqEvent.class);
        verify(publisher).publishDlq(eq("t2:news"), dlqCaptor.capture());
        assertEquals("SCHEMA_VALIDATION_FAILED", dlqCaptor.getValue().errorCode());
        assertTrue(
                dlqCaptor.getValue().originalPayload().contains("\"valkey_key\":\"page:t2:news:trace-2\""),
                "DLQ originalPayload should contain original NewPageEvent JSON for replayability"
        );
        assertEquals(1.0, meterRegistry.counter("visitor_schema_validation_total", "target", "t2", "status", "invalid").count());

        // SYNC valid payload -> emits ValidationStatus.VALID and increments valid counter
        service.validateAndEmit(pageEvent, 1, ScriptExecutionResult.ok(Map.of("title", "Breaking"), Map.of(), 2), policy);
        ArgumentCaptor<ExecEvent> execCaptor = ArgumentCaptor.forClass(ExecEvent.class);
        verify(publisher).publishExec(eq("t2"), execCaptor.capture());
        assertEquals(ValidationStatus.VALID, execCaptor.getValue().validationStatus());
        assertEquals(Map.of("title", "Breaking"), execCaptor.getValue().payload());
        assertEquals(1.0, meterRegistry.counter("visitor_schema_validation_total", "target", "t2", "status", "valid").count());
    }

    @Test
    void detectsEmptySplitArrayAndNullPayloadsAndMarksStrategyDegradedAtomicallyInAsyncMode() throws InterruptedException {
        ParserEventPublisherPort publisher = mock(ParserEventPublisherPort.class);
        io.micrometer.prometheusmetrics.PrometheusMeterRegistry meterRegistry =
                new io.micrometer.prometheusmetrics.PrometheusMeterRegistry(
                        io.micrometer.prometheusmetrics.PrometheusConfig.DEFAULT
                );
        StrategyCache strategyCache = new StrategyCache(mock(ControlPlaneClientPort.class));
        OutputValidatorService service = track(new OutputValidatorService(
                schemaValidator, publisher, strategyCache, meterRegistry, JsonMapper.builder().build()
        ));

        NewPageEvent pageEvent = new NewPageEvent(
                "trace-3", "t3", "events", "https://mock/events", Instant.now(), 200, "text/html",
                "page:t3:events:trace-3", CompressionType.NONE, "sha256:3"
        );
        TargetPolicyConfig syncSplitPolicy = new TargetPolicyConfig(
                "t3", "strict", ValidationMode.SYNC, EmitMode.SPLIT_ARRAY,
                Map.of("type", "object", "required", List.of("id"))
        );

        // Empty split_array with schema must fail validation and go to DLQ
        service.validateAndEmit(pageEvent, 1, ScriptExecutionResult.ok(List.of(), Map.of(), 1), syncSplitPolicy);
        verify(publisher).publishDlq(eq("t3:events"), any(DlqEvent.class));
        assertEquals(1.0, meterRegistry.counter("visitor_schema_validation_total", "target", "t3", "status", "invalid").count());

        // Async mode repeated invalid payloads for v2 mark strategy degraded atomically (counter increments only once)
        TargetPolicyConfig asyncPolicy = new TargetPolicyConfig(
                "t3", "fast", ValidationMode.ASYNC, EmitMode.SINGLE,
                Map.of("type", "object", "required", List.of("id"))
        );
        for (int i = 0; i < 4; i++) {
            service.validateAndEmit(pageEvent, 2, ScriptExecutionResult.ok(Map.of("bad", true), Map.of(), 1), asyncPolicy);
        }

        long deadline = System.currentTimeMillis() + 2_000L;
        while (meterRegistry.counter("visitor_schema_validation_total", "target", "t3", "status", "invalid").count() < 5.0
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(strategyCache.isDegraded("t3", "events", 2));
        assertEquals(5.0, meterRegistry.counter("visitor_schema_validation_total", "target", "t3", "status", "invalid").count());
        assertEquals(1.0, meterRegistry.counter("visitor_strategy_degraded_total", "target", "t3", "node", "events").count());
        assertTrue(
                meterRegistry.scrape().contains("visitor_parse_duration_seconds_bucket"),
                "Expected Prometheus scrape to include parse duration histogram buckets"
        );

        // Newer version v3 can still transition once when invalid
        service.validateAndEmit(pageEvent, 3, ScriptExecutionResult.ok(null, Map.of(), 1), asyncPolicy);
        deadline = System.currentTimeMillis() + 2_000L;
        while (!strategyCache.isDegraded("t3", "events", 3) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(strategyCache.isDegraded("t3", "events", 3));
        assertEquals(2.0, meterRegistry.counter("visitor_strategy_degraded_total", "target", "t3", "node", "events").count());
    }
}
