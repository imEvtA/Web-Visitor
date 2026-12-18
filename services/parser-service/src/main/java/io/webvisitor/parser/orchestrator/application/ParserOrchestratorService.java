package io.webvisitor.parser.orchestrator.application;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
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

import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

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

    public void onStrategyTombstone(String key) {
        strategyCache.removeByKey(key);
    }

    public void onNewPage(NewPageEvent pageEvent) {
        if (pageEvent == null) {
            throw new IllegalArgumentException("NewPageEvent must not be null");
        }
        if (pageEvent.traceId() == null || pageEvent.traceId().isBlank()) {
            throw new IllegalArgumentException("NewPageEvent.trace_id must not be null or blank");
        }
        if (pageEvent.valkeyKey() == null || pageEvent.valkeyKey().isBlank() || !pageEvent.valkeyKey().startsWith("page:")) {
            throw new IllegalArgumentException("NewPageEvent.valkey_key must be non-blank and start with 'page:'");
        }
        if (pageEvent.compression() == null) {
            throw new IllegalArgumentException("NewPageEvent.compression must not be null");
        }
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
            byte[] rawBytes = PayloadCompressor.decompress(storedBytesOpt.get(), pageEvent.compression());
            rawContent = new String(rawBytes, resolveCharset(pageEvent.contentType()));
        } catch (Exception ex) {
            String errorMessage = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            sendToDlq(pageEvent, "DECOMPRESSION_ERROR", errorMessage);
            return;
        }

        ScriptExecutionResult vmResult = scriptRunner.execute(new ScriptExecutionRequest(
                pageEvent.targetId(),
                pageEvent.nodeId(),
                strategy.version(),
                strategy.scriptBody(),
                rawContent,
                pageEvent.contentType(),
                pageEvent.url(),
                pageEvent.httpStatus()
        ));

        if (!vmResult.success()) {
            Timer.builder("visitor_parse_duration_seconds")
                    .tag("target", pageEvent.targetId())
                    .tag("node", pageEvent.nodeId())
                    .publishPercentileHistogram()
                    .register(meterRegistry)
                    .record(vmResult.durationNanos(), TimeUnit.NANOSECONDS);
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

    static Charset resolveCharset(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        String[] parts = contentType.split(";");
        for (int i = 1; i < parts.length; i++) {
            String param = parts[i].trim();
            int eq = param.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = param.substring(0, eq).trim();
            if (!"charset".equalsIgnoreCase(name)) {
                continue;
            }
            String value = param.substring(eq + 1).trim();
            if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'")))) {
                value = value.substring(1, value.length() - 1).trim();
            }
            if (value.isEmpty()) {
                return StandardCharsets.UTF_8;
            }
            try {
                return Charset.forName(value);
            } catch (IllegalCharsetNameException | UnsupportedCharsetException ex) {
                return StandardCharsets.UTF_8;
            }
        }
        return StandardCharsets.UTF_8;
    }

    private String safeSerialize(NewPageEvent event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (Exception ex) {
            return String.valueOf(event);
        }
    }
}
