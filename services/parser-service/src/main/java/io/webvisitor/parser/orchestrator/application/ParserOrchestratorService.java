package io.webvisitor.parser.orchestrator.application;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.events.DlqEvent;
import io.webvisitor.contracts.events.NewPageEvent;
import io.webvisitor.contracts.events.StrategyUpdateEvent;
import io.webvisitor.parser.orchestrator.domain.ValkeyPageReaderPort;
import io.webvisitor.parser.validator.domain.OutputValidatorPort;
import io.webvisitor.parser.validator.domain.ParserEventPublisherPort;
import io.webvisitor.parser.validator.domain.TargetPolicyConfig;
import io.webvisitor.parser.vm.domain.ScriptExecutionRequest;
import io.webvisitor.parser.vm.domain.ScriptExecutionResult;
import io.webvisitor.parser.vm.domain.ScriptRunnerPort;
import io.webvisitor.valkey.PayloadCompressor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;

@Service
public class ParserOrchestratorService {

    private static final Logger log = LoggerFactory.getLogger(ParserOrchestratorService.class);

    private final StrategyCache strategyCache;
    private final TargetConfigCache targetConfigCache;
    private final ValkeyPageReaderPort valkeyPageReader;
    private final ScriptRunnerPort scriptRunner;
    private final OutputValidatorPort outputValidator;
    private final ParserEventPublisherPort eventPublisher;
    private final MeterRegistry meterRegistry;
    private final ObjectMapper objectMapper;

    public ParserOrchestratorService(
            StrategyCache strategyCache,
            TargetConfigCache targetConfigCache,
            ValkeyPageReaderPort valkeyPageReader,
            ScriptRunnerPort scriptRunner,
            OutputValidatorPort outputValidator,
            ParserEventPublisherPort eventPublisher,
            MeterRegistry meterRegistry,
            ObjectMapper objectMapper
    ) {
        this.strategyCache = strategyCache;
        this.targetConfigCache = targetConfigCache;
        this.valkeyPageReader = valkeyPageReader;
        this.scriptRunner = scriptRunner;
        this.outputValidator = outputValidator;
        this.eventPublisher = eventPublisher;
        this.meterRegistry = meterRegistry;
        this.objectMapper = objectMapper;
    }

    public void onStrategyUpdate(StrategyUpdateEvent event) {
        strategyCache.onStrategyUpdate(event);
    }

    public void onNewPage(NewPageEvent pageEvent) {
        Optional<StrategyCache.CachedStrategy> strategyOpt =
                strategyCache.getActive(pageEvent.targetId(), pageEvent.nodeId());
        if (strategyOpt.isEmpty()) {
            sendToDlq(pageEvent, "STRATEGY_NOT_FOUND",
                    "No active strategy cached for " + pageEvent.targetId() + ":" + pageEvent.nodeId());
            return;
        }
        StrategyCache.CachedStrategy strategy = strategyOpt.get();

        Optional<byte[]> storedBytesOpt = valkeyPageReader.readPage(pageEvent.valkeyKey());
        if (storedBytesOpt.isEmpty()) {
            sendToDlq(pageEvent, "VALKEY_KEY_EXPIRED",
                    "Raw payload not found in Valkey for key " + pageEvent.valkeyKey());
            return;
        }

        String rawContent;
        try {
            CompressionType compression = pageEvent.compression() != null
                    ? pageEvent.compression()
                    : CompressionType.NONE;
            byte[] rawBytes = PayloadCompressor.decompress(storedBytesOpt.get(), compression);
            rawContent = new String(rawBytes, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            sendToDlq(pageEvent, "DECOMPRESSION_ERROR", ex.getMessage());
            return;
        }

        ScriptExecutionResult vmResult = scriptRunner.execute(new ScriptExecutionRequest(
                pageEvent.targetId(),
                pageEvent.nodeId(),
                strategy.version(),
                strategy.scriptBody(),
                rawContent,
                pageEvent.contentType(),
                null,
                pageEvent.httpStatus()
        ));

        if (!vmResult.success()) {
            String reason = vmResult.errorReason() != null ? vmResult.errorReason() : "unknown";
            Counter.builder("visitor_vm_errors_total")
                    .tag("reason", reason)
                    .register(meterRegistry)
                    .increment();
            log.warn("GraalJS execution failed ({}) for target {} node {}: {}",
                    reason, pageEvent.targetId(), pageEvent.nodeId(), vmResult.errorMessage());
            sendToDlq(pageEvent, "VM_EXECUTION_ERROR", reason + ": " + vmResult.errorMessage());
            return;
        }

        TargetPolicyConfig policyConfig = targetConfigCache.getOrLoad(pageEvent.targetId());
        outputValidator.validateAndEmit(pageEvent, strategy.version(), vmResult, policyConfig);
    }

    private void sendToDlq(NewPageEvent pageEvent, String errorCode, String errorMessage) {
        DlqEvent dlq = new DlqEvent(
                pageEvent.traceId(),
                Topics.NEW_PAGES,
                "parser-service",
                errorCode,
                errorMessage,
                Instant.now(),
                safeSerialize(pageEvent)
        );
        eventPublisher.publishDlq(pageEvent.targetId() + ":" + pageEvent.nodeId(), dlq);
    }

    private String safeSerialize(NewPageEvent event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (Exception ex) {
            return String.valueOf(event);
        }
    }
}
