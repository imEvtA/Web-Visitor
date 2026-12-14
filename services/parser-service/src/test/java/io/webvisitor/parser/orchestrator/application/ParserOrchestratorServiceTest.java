package io.webvisitor.parser.orchestrator.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.enums.DeliveryMode;
import io.webvisitor.contracts.enums.EmitMode;
import io.webvisitor.contracts.enums.StrategyStatus;
import io.webvisitor.contracts.enums.ValidationMode;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.contracts.events.NewPageEvent;
import io.webvisitor.contracts.events.StrategyUpdateEvent;
import io.webvisitor.parser.orchestrator.domain.ControlPlaneClientPort;
import io.webvisitor.parser.orchestrator.domain.ValkeyPageReaderPort;
import io.webvisitor.parser.validator.application.DynamicSchemaValidator;
import io.webvisitor.parser.validator.application.OutputValidatorService;
import io.webvisitor.parser.validator.domain.ParserEventPublisherPort;
import io.webvisitor.parser.validator.domain.TargetPolicyConfig;
import io.webvisitor.parser.vm.graal.GraalJsScriptRunner;
import io.webvisitor.valkey.PayloadCompressor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ParserOrchestratorServiceTest {

    private final ObjectMapper objectMapper = JsonMapper.builder().build();
    private final GraalJsScriptRunner scriptRunner = new GraalJsScriptRunner(100_000, 500);

    @AfterEach
    void tearDown() {
        scriptRunner.shutdown();
    }

    @Test
    void processesLz4PageWithReferenceStrategyAndRoutesMissingKeyOrVmErrorToDlq() {
        ControlPlaneClientPort cpClient = mock(ControlPlaneClientPort.class);
        ValkeyPageReaderPort pageReader = mock(ValkeyPageReaderPort.class);
        ParserEventPublisherPort publisher = mock(ParserEventPublisherPort.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        StrategyCache strategyCache = new StrategyCache(cpClient);
        TargetConfigCache targetConfigCache = new TargetConfigCache(cpClient);
        OutputValidatorService validator = new OutputValidatorService(
                new DynamicSchemaValidator(objectMapper), publisher, meterRegistry, objectMapper
        );
        ParserOrchestratorService orchestrator = new ParserOrchestratorService(
                strategyCache, targetConfigCache, pageReader, scriptRunner, validator, publisher, meterRegistry, objectMapper
        );

        String js = "function parse(ctx) { var d = JSON.parse(ctx.raw); return { payload: d, transition: { ok: true } }; }";
        when(cpClient.fetchScriptBody("/internal/v1/strategies/t1/seats/versions/1")).thenReturn(Optional.of(js));
        when(cpClient.fetchTargetConfig("t1")).thenReturn(Optional.of(
                new TargetPolicyConfig("t1", "p1", ValidationMode.SYNC, EmitMode.SINGLE,
                        Map.of("type", "object", "required", List.of("price")))
        ));

        // 1. Load reference strategy
        orchestrator.onStrategyUpdate(new StrategyUpdateEvent(
                "t1", "seats", 1, StrategyStatus.ACTIVE, DeliveryMode.REFERENCE,
                null, "/internal/v1/strategies/t1/seats/versions/1", Instant.now()
        ));

        // 2. Process LZ4-compressed valid payload
        byte[] compressed = PayloadCompressor.compress("{\"price\":5000}".getBytes(StandardCharsets.UTF_8), CompressionType.LZ4);
        when(pageReader.readPage("page:t1:seats:tr1")).thenReturn(Optional.of(compressed));

        orchestrator.onNewPage(new NewPageEvent(
                "tr1", "t1", "seats", Instant.now(), 200, "application/json",
                "page:t1:seats:tr1", CompressionType.LZ4, "sha256:x"
        ));
        verify(publisher).publishParsedData(eq("t1"), any());
        verify(publisher).publishExec(eq("t1"), any());

        // 3. Expired Valkey key -> VALKEY_KEY_EXPIRED DLQ
        when(pageReader.readPage("page:t1:seats:expired")).thenReturn(Optional.empty());
        orchestrator.onNewPage(new NewPageEvent(
                "tr2", "t1", "seats", Instant.now(), 200, "application/json",
                "page:t1:seats:expired", CompressionType.NONE, "sha256:y"
        ));

        // 4. Missing strategy -> STRATEGY_NOT_FOUND DLQ
        orchestrator.onNewPage(new NewPageEvent(
                "tr3", "t1", "unknown-node", Instant.now(), 200, "application/json",
                "page:t1:unknown:tr3", CompressionType.NONE, "sha256:z"
        ));

        // 5. VM execution error -> VM_EXECUTION_ERROR DLQ + metric
        orchestrator.onStrategyUpdate(new StrategyUpdateEvent(
                "t1", "broken", 1, StrategyStatus.ACTIVE, DeliveryMode.INLINE,
                "function parse(ctx) { throw new Error('boom'); }", null, Instant.now()
        ));
        when(pageReader.readPage("page:t1:broken:tr4")).thenReturn(Optional.of("{}".getBytes(StandardCharsets.UTF_8)));
        orchestrator.onNewPage(new NewPageEvent(
                "tr4", "t1", "broken", Instant.now(), 200, "application/json",
                "page:t1:broken:tr4", CompressionType.NONE, "sha256:w"
        ));

        ArgumentCaptor<DlqEvent> dlqCaptor = ArgumentCaptor.forClass(DlqEvent.class);
        verify(publisher, times(3)).publishDlq(any(), dlqCaptor.capture());
        assertEquals("VALKEY_KEY_EXPIRED", dlqCaptor.getAllValues().get(0).errorCode());
        assertEquals("STRATEGY_NOT_FOUND", dlqCaptor.getAllValues().get(1).errorCode());
        assertEquals("VM_EXECUTION_ERROR", dlqCaptor.getAllValues().get(2).errorCode());
        assertEquals(1.0, meterRegistry.counter("visitor_vm_errors_total", "reason", "js_exception").count());
    }
}
