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
import io.webvisitor.parser.validator.domain.StrategyHealthPort;
import io.webvisitor.parser.validator.domain.TargetPolicyConfig;
import io.webvisitor.parser.vm.domain.ScriptExecutionResult;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Validates VM output against dynamic {@code output_schema} (supporting {@code async} and {@code sync} modes),
 * expands {@code split_array} payloads, records Micrometer metrics, tracks strategy degradation, and emits
 * to {@code parsed-data} / {@code exec}.
 */
@Service
public class OutputValidatorService implements OutputValidatorPort {

    private static final Logger log = LoggerFactory.getLogger(OutputValidatorService.class);
    private static final double VM_CONFIDENCE = 1.0;
    private static final StrategyHealthPort NOOP_HEALTH = new StrategyHealthPort() {
        @Override
        public boolean markDegraded(String targetId, String nodeId, int strategyVersion, String reason) {
            return true;
        }

        @Override
        public boolean isDegraded(String targetId, String nodeId, int strategyVersion) {
            return false;
        }
    };

    private final DynamicSchemaValidator schemaValidator;
    private final ParserEventPublisherPort eventPublisher;
    private final StrategyHealthPort strategyHealthPort;
    private final MeterRegistry meterRegistry;
    private final ObjectMapper objectMapper;
    private final ExecutorService asyncValidationExecutor = Executors.newVirtualThreadPerTaskExecutor();

    @Autowired
    public OutputValidatorService(
            DynamicSchemaValidator schemaValidator,
            ParserEventPublisherPort eventPublisher,
            StrategyHealthPort strategyHealthPort,
            MeterRegistry meterRegistry,
            ObjectMapper objectMapper
    ) {
        this.schemaValidator = Objects.requireNonNull(schemaValidator, "schemaValidator must not be null");
        this.eventPublisher = Objects.requireNonNull(eventPublisher, "eventPublisher must not be null");
        this.strategyHealthPort = Objects.requireNonNull(strategyHealthPort, "strategyHealthPort must not be null");
        this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public OutputValidatorService(
            DynamicSchemaValidator schemaValidator,
            ParserEventPublisherPort eventPublisher,
            MeterRegistry meterRegistry,
            ObjectMapper objectMapper
    ) {
        this(schemaValidator, eventPublisher, NOOP_HEALTH, meterRegistry, objectMapper);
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
                .publishPercentileHistogram()
                .register(meterRegistry)
                .record(vmResult.durationNanos(), TimeUnit.NANOSECONDS);

        Instant now = Instant.now();
        Map<String, Object> transitionData = vmResult.transition() != null ? vmResult.transition() : Map.of();
        ParsedDataEvent parsedDataEvent = new ParsedDataEvent(
                pageEvent.traceId(),
                pageEvent.targetId(),
                pageEvent.nodeId(),
                now,
                strategyVersion,
                ParseSource.VM,
                VM_CONFIDENCE,
                transitionData
        );
        eventPublisher.publishParsedData(pageEvent.targetId(), parsedDataEvent);

        JsonNode compiledSchema = schemaValidator.compileSchema(policyConfig.outputSchema());
        boolean hasSchema = compiledSchema != null;
        ValidationMode validationMode = policyConfig.validationMode();
        EmitMode emitMode = policyConfig.emitMode();

        Object rawPayload = vmResult.payload();
        List<?> items = expandPayload(rawPayload, emitMode);

        if (items.isEmpty()) {
            if (!hasSchema) {
                return;
            }
            String reason = rawPayload == null
                    ? "$: payload is null"
                    : "$: split_array payload is empty";
            if (validationMode == ValidationMode.ASYNC) {
                asyncValidationExecutor.execute(() -> {
                    try {
                        recordValidationMetric(pageEvent.targetId(), "invalid");
                        markStrategyDegraded(pageEvent, strategyVersion, reason);
                    } catch (Exception ex) {
                        log.warn("Async schema validation errored for target {} node {} (trace {}): {}",
                                pageEvent.targetId(), pageEvent.nodeId(), pageEvent.traceId(), ex.getMessage(), ex);
                    }
                });
            } else {
                recordValidationMetric(pageEvent.targetId(), "invalid");
                publishSchemaDlq(pageEvent, reason);
            }
            return;
        }

        if (validationMode == ValidationMode.ASYNC) {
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
            asyncValidationExecutor.execute(() ->
                    validateItemsAsync(pageEvent, strategyVersion, items, compiledSchema)
            );
        } else {
            for (Object item : items) {
                List<String> errors = schemaValidator.validate(item, compiledSchema);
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
                    publishSchemaDlq(pageEvent, errMsg);
                }
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        asyncValidationExecutor.close();
    }

    private void validateItemsAsync(
            NewPageEvent pageEvent,
            int strategyVersion,
            List<?> items,
            JsonNode compiledSchema
    ) {
        try {
            for (Object item : items) {
                List<String> errors = schemaValidator.validate(item, compiledSchema);
                if (errors.isEmpty()) {
                    recordValidationMetric(pageEvent.targetId(), "valid");
                } else {
                    recordValidationMetric(pageEvent.targetId(), "invalid");
                    String errMsg = String.join("; ", errors);
                    log.warn("Async schema validation failed for target {} node {} (trace {}): {}",
                            pageEvent.targetId(), pageEvent.nodeId(), pageEvent.traceId(), errMsg);
                    markStrategyDegraded(pageEvent, strategyVersion, errMsg);
                }
            }
        } catch (Exception ex) {
            log.warn("Async schema validation errored for target {} node {} (trace {}): {}",
                    pageEvent.targetId(), pageEvent.nodeId(), pageEvent.traceId(), ex.getMessage(), ex);
        }
    }

    private void markStrategyDegraded(NewPageEvent pageEvent, int strategyVersion, String reason) {
        boolean newlyDegraded = strategyHealthPort.markDegraded(
                pageEvent.targetId(), pageEvent.nodeId(), strategyVersion, reason
        );
        if (newlyDegraded) {
            Counter.builder("visitor_strategy_degraded_total")
                    .tag("target", pageEvent.targetId())
                    .tag("node", pageEvent.nodeId())
                    .register(meterRegistry)
                    .increment();
        }
    }

    private void publishSchemaDlq(NewPageEvent pageEvent, String errMsg) {
        DlqEvent dlqEvent = new DlqEvent(
                pageEvent.traceId(),
                Topics.NEW_PAGES,
                "parser-service",
                "SCHEMA_VALIDATION_FAILED",
                errMsg,
                Instant.now(),
                safeSerialize(pageEvent)
        );
        eventPublisher.publishDlq(pageEvent.targetId() + ":" + pageEvent.nodeId(), dlqEvent);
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
