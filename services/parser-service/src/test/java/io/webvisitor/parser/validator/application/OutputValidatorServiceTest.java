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
import io.webvisitor.parser.validator.domain.ParserEventPublisherPort;
import io.webvisitor.parser.validator.domain.TargetPolicyConfig;
import io.webvisitor.parser.vm.domain.ScriptExecutionResult;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class OutputValidatorServiceTest {

    private final DynamicSchemaValidator schemaValidator = new DynamicSchemaValidator(JsonMapper.builder().build());

    @Test
    void asyncSplitArrayEmitsPendingEventsImmediatelyAndRunsValidationAsync() throws InterruptedException {
        ParserEventPublisherPort publisher = mock(ParserEventPublisherPort.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        OutputValidatorService service = new OutputValidatorService(
                schemaValidator, publisher, meterRegistry, JsonMapper.builder().build()
        );

        NewPageEvent pageEvent = new NewPageEvent(
                "trace-1", "t1", "seats", Instant.now(), 200, "application/json",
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
    void syncModeBlocksInvalidPayloadAndRoutesToDlq() {
        ParserEventPublisherPort publisher = mock(ParserEventPublisherPort.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        OutputValidatorService service = new OutputValidatorService(
                schemaValidator, publisher, meterRegistry, JsonMapper.builder().build()
        );

        NewPageEvent pageEvent = new NewPageEvent(
                "trace-2", "t2", "news", Instant.now(), 200, "text/html",
                "page:t2:news:trace-2", CompressionType.NONE, "sha256:2"
        );
        TargetPolicyConfig policy = new TargetPolicyConfig(
                "t2", "strict", ValidationMode.SYNC, EmitMode.SINGLE,
                Map.of("type", "object", "required", List.of("title"))
        );

        service.validateAndEmit(pageEvent, 1, ScriptExecutionResult.ok(Map.of("other", 123), Map.of(), 2), policy);

        verify(publisher, never()).publishExec(any(), any());
        ArgumentCaptor<DlqEvent> dlqCaptor = ArgumentCaptor.forClass(DlqEvent.class);
        verify(publisher).publishDlq(eq("t2:news"), dlqCaptor.capture());
        assertEquals("SCHEMA_VALIDATION_FAILED", dlqCaptor.getValue().errorCode());
        assertEquals(1.0, meterRegistry.counter("visitor_schema_validation_total", "target", "t2", "status", "invalid").count());
    }
}
