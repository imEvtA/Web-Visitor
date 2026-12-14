package io.webvisitor.parser.validator.application;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.enums.EmitMode;
import io.webvisitor.contracts.enums.ParseSource;
import io.webvisitor.contracts.enums.ValidationMode;
import io.webvisitor.contracts.enums.ValidationStatus;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.contracts.events.ExecEvent;
import io.webvisitor.contracts.events.NewPageEvent;
import io.webvisitor.contracts.events.ParsedDataEvent;
import io.webvisitor.parser.validator.domain.OutputValidatorPort;
import io.webvisitor.parser.validator.domain.ParserEventPublisherPort;
import io.webvisitor.parser.validator.domain.TargetPolicyConfig;
import io.webvisitor.parser.vm.domain.ScriptExecutionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Validates VM output against dynamic {@code output_schema} (supporting {@code async} and {@code sync} modes),
 * expands {@code split_array} payloads, records Micrometer metrics, and emits to {@code parsed-data} / {@code exec}.
 */
@Service
public class OutputValidatorService implements OutputValidatorPort {

    private static final Logger log = LoggerFactory.getLogger(OutputValidatorService.class);
    private static final double VM_CONFIDENCE = 1.0;

    private final DynamicSchemaValidator schemaValidator;
    private final ParserEventPublisherPort eventPublisher;
    private final MeterRegistry meterRegistry;
    private final ObjectMapper objectMapper;

    public OutputValidatorService(
            DynamicSchemaValidator schemaValidator,
            ParserEventPublisherPort eventPublisher,
            MeterRegistry meterRegistry,
            ObjectMapper objectMapper
    ) {
        this.schemaValidator = schemaValidator;
        this.eventPublisher = eventPublisher;
        this.meterRegistry = meterRegistry;
        this.objectMapper = objectMapper;
    }

    @Override
    public void validateAndEmit(
            NewPageEvent pageEvent,
            int strategyVersion,
            ScriptExecutionResult vmResult,
            TargetPolicyConfig policyConfig
    ) {
        Timer.builder("visitor_parse_duration_seconds")
                .tag("target", pageEvent.targetId())
                .tag("node", pageEvent.nodeId())
                .register(meterRegistry)
                .record(vmResult.durationMs(), TimeUnit.MILLISECONDS);

        Instant now = Instant.now();
        if (vmResult.transition() != null && !vmResult.transition().isEmpty()) {
            ParsedDataEvent parsedDataEvent = new ParsedDataEvent(
                    pageEvent.traceId(),
                    pageEvent.targetId(),
                    pageEvent.nodeId(),
                    now,
                    strategyVersion,
                    ParseSource.VM,
                    VM_CONFIDENCE,
                    vmResult.transition()
            );
            eventPublisher.publishParsedData(pageEvent.targetId(), parsedDataEvent);
        }

        List<?> items = expandPayload(vmResult.payload(), policyConfig.emitMode());
        if (policyConfig.validationMode() == ValidationMode.ASYNC) {
            for (Object item : items) {
                ExecEvent execEvent = new ExecEvent(
                        pageEvent.traceId(),
                        pageEvent.targetId(),
                        policyConfig.policyId(),
                        now,
                        ParseSource.VM,
                        VM_CONFIDENCE,
                        ValidationStatus.PENDING_ASYNC,
                        item
                );
                eventPublisher.publishExec(pageEvent.targetId(), execEvent);
            }
            Thread.ofVirtual().start(() -> validateItemsAsync(pageEvent, items, policyConfig));
        } else {
            for (Object item : items) {
                List<String> errors = schemaValidator.validate(item, policyConfig.outputSchema());
                if (errors.isEmpty()) {
                    recordValidationMetric(pageEvent.targetId(), "valid");
                    ExecEvent execEvent = new ExecEvent(
                            pageEvent.traceId(),
                            pageEvent.targetId(),
                            policyConfig.policyId(),
                            now,
                            ParseSource.VM,
                            VM_CONFIDENCE,
                            ValidationStatus.VALID,
                            item
                    );
                    eventPublisher.publishExec(pageEvent.targetId(), execEvent);
                } else {
                    recordValidationMetric(pageEvent.targetId(), "invalid");
                    String errMsg = String.join("; ", errors);
                    log.warn("Sync schema validation failed for target {} node {}: {}",
                            pageEvent.targetId(), pageEvent.nodeId(), errMsg);
                    DlqEvent dlqEvent = new DlqEvent(
                            pageEvent.traceId(),
                            Topics.NEW_PAGES,
                            "parser-service",
                            "SCHEMA_VALIDATION_FAILED",
                            errMsg,
                            Instant.now(),
                            safeSerialize(item)
                    );
                    eventPublisher.publishDlq(pageEvent.targetId() + ":" + pageEvent.nodeId(), dlqEvent);
                }
            }
        }
    }

    private void validateItemsAsync(NewPageEvent pageEvent, List<?> items, TargetPolicyConfig policyConfig) {
        try {
            for (Object item : items) {
                List<String> errors = schemaValidator.validate(item, policyConfig.outputSchema());
                if (errors.isEmpty()) {
                    recordValidationMetric(pageEvent.targetId(), "valid");
                } else {
                    recordValidationMetric(pageEvent.targetId(), "invalid");
                    log.warn("Async schema validation failed for target {} node {} (trace {}): {}",
                            pageEvent.targetId(), pageEvent.nodeId(), pageEvent.traceId(), String.join("; ", errors));
                }
            }
        } catch (Exception ex) {
            log.warn("Async schema validation errored for target {} node {} (trace {}): {}",
                    pageEvent.targetId(), pageEvent.nodeId(), pageEvent.traceId(), ex.getMessage(), ex);
        }
    }

    private void recordValidationMetric(String targetId, String status) {
        Counter.builder("visitor_schema_validation_total")
                .tag("target", targetId)
                .tag("status", status)
                .register(meterRegistry)
                .increment();
    }

    private static List<?> expandPayload(Object payload, EmitMode emitMode) {
        if (emitMode == EmitMode.SPLIT_ARRAY && payload instanceof List<?> list) {
            return list;
        }
        if (payload == null) {
            return List.of();
        }
        return List.of(payload);
    }

    private String safeSerialize(Object item) {
        try {
            return objectMapper.writeValueAsString(item);
        } catch (Exception ex) {
            return String.valueOf(item);
        }
    }
}
