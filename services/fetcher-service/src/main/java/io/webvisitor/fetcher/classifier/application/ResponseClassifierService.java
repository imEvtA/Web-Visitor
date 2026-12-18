package io.webvisitor.fetcher.classifier.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.events.NewPageEvent;
import io.webvisitor.fetcher.classifier.domain.EventPublisherPort;
import io.webvisitor.fetcher.classifier.domain.ResponseClassification;
import io.webvisitor.fetcher.classifier.domain.ResponseClassifierPort;
import io.webvisitor.fetcher.classifier.domain.ValkeyCachePort;
import io.webvisitor.fetcher.classifier.domain.ValkeyDedupPort;
import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import io.webvisitor.valkey.PayloadCompressor;
import io.webvisitor.valkey.ValkeyKeys;

@Service
public class ResponseClassifierService implements ResponseClassifierPort {

    private static final Logger log = LoggerFactory.getLogger(ResponseClassifierService.class);
    private static final int MAX_CHALLENGE_SCAN_BYTES = 64 * 1024;
    private static final List<String> CHALLENGE_MARKERS = List.of(
            "cf-challenge",
            "just a moment...",
            "verify you are human"
    );

    private final ValkeyCachePort valkeyCachePort;
    private final ValkeyDedupPort valkeyDedupPort;
    private final EventPublisherPort eventPublisherPort;
    private final MeterRegistry meterRegistry;
    private final Duration pageTtl;
    private final Duration dedupTtl;

    public ResponseClassifierService(
            ValkeyCachePort valkeyCachePort,
            ValkeyDedupPort valkeyDedupPort,
            EventPublisherPort eventPublisherPort,
            MeterRegistry meterRegistry,
            @Value("${fetcher.cache.page-ttl-seconds:120}") long pageTtlSeconds,
            @Value("${fetcher.dedup.ttl-seconds:86400}") long dedupTtlSeconds
    ) {
        if (pageTtlSeconds <= 0) {
            throw new IllegalArgumentException("fetcher.cache.page-ttl-seconds must be > 0, got: " + pageTtlSeconds);
        }
        if (dedupTtlSeconds <= 0) {
            throw new IllegalArgumentException("fetcher.dedup.ttl-seconds must be > 0, got: " + dedupTtlSeconds);
        }
        this.valkeyCachePort = valkeyCachePort;
        this.valkeyDedupPort = valkeyDedupPort;
        this.eventPublisherPort = eventPublisherPort;
        this.meterRegistry = meterRegistry;
        this.pageTtl = Duration.ofSeconds(pageTtlSeconds);
        this.dedupTtl = Duration.ofSeconds(dedupTtlSeconds);
    }

    @Override
    public ClassificationOutcome classifyAndHandle(
            FetchRequest request,
            FetchResponse response,
            boolean dedupEnabled,
            CompressionType compressionType
    ) {
        return classifyAndHandle(request, response, dedupEnabled, compressionType, null, Set.of());
    }

    @Override
    public ClassificationOutcome classifyAndHandle(
            FetchRequest request,
            FetchResponse response,
            boolean dedupEnabled,
            CompressionType compressionType,
            String requestHash,
            Set<Integer> allowedHttpStatuses
    ) {
        ResponseClassification classification = classify(response, allowedHttpStatuses);

        Counter.builder("visitor_fetch_requests_total")
                .tag("target", request.targetId())
                .tag("node", request.nodeId())
                .tag("classification", classification.name())
                .register(meterRegistry)
                .increment();

        Timer.builder("visitor_fetch_latency_seconds")
                .tag("target", request.targetId())
                .tag("node", request.nodeId())
                .publishPercentileHistogram()
                .register(meterRegistry)
                .record(response.latencyMs(), TimeUnit.MILLISECONDS);

        if (classification != ResponseClassification.VALID) {
            return new ClassificationOutcome(classification, false);
        }

        byte[] rawBody = response.body() != null ? response.body() : new byte[0];
        String contentHash = sha256Hex(rawBody);

        String dedupKey = null;
        if (dedupEnabled) {
            dedupKey = (requestHash != null && !requestHash.isBlank())
                    ? ValkeyKeys.dedupKey(request.targetId(), request.nodeId(), requestHash)
                    : ValkeyKeys.dedupKey(request.targetId(), request.nodeId());
        }
        if (dedupEnabled && valkeyDedupPort.isDuplicate(dedupKey, contentHash)) {
            Counter.builder("visitor_dedup_skipped_total")
                    .tag("target", request.targetId())
                    .tag("node", request.nodeId())
                    .register(meterRegistry)
                    .increment();
            return new ClassificationOutcome(ResponseClassification.VALID, false);
        }

        CompressionType compression = compressionType != null ? compressionType : CompressionType.NONE;
        byte[] storedPayload = PayloadCompressor.compress(rawBody, compression);
        String valkeyKey = ValkeyKeys.pageKey(request.targetId(), request.nodeId(), request.traceId());

        boolean ack = valkeyCachePort.writeOnce(valkeyKey, storedPayload, pageTtl);
        if (!ack) {
            log.warn("Write-Once ACK was false for key {}; skipping NewPageEvent publication", valkeyKey);
            return new ClassificationOutcome(ResponseClassification.VALID, false);
        }

        DistributionSummary.builder("visitor_valkey_write_bytes")
                .tag("target", request.targetId())
                .tag("node", request.nodeId())
                .register(meterRegistry)
                .record(storedPayload.length);

        NewPageEvent event = new NewPageEvent(
                request.traceId(),
                request.targetId(),
                request.nodeId(),
                request.url(),
                Instant.now(),
                response.statusCode(),
                response.contentType(),
                valkeyKey,
                compression,
                contentHash
        );
        eventPublisherPort.publishNewPage(request.targetId() + ":" + request.nodeId(), event);

        if (dedupEnabled) {
            try {
                valkeyDedupPort.isChangedAndUpdate(dedupKey, contentHash, dedupTtl);
            } catch (Exception ex) {
                log.warn("Failed to commit dedup hash for key {} after publish: {}", dedupKey, ex.getMessage());
            }
        }
        return new ClassificationOutcome(ResponseClassification.VALID, true);
    }

    public static ResponseClassification classify(FetchResponse response) {
        return classify(response, Set.of());
    }

    public static ResponseClassification classify(FetchResponse response, Set<Integer> allowedHttpStatuses) {
        if (response.networkError() != null || response.statusCode() == 0) {
            return ResponseClassification.TRANSIENT_ERROR;
        }
        int status = response.statusCode();
        if (allowedHttpStatuses != null && !allowedHttpStatuses.isEmpty()) {
            if (!allowedHttpStatuses.contains(status)) {
                return ResponseClassification.TRANSIENT_ERROR;
            }
            if (isHtmlChallenge(response.contentType(), response.body())) {
                return ResponseClassification.BLOCKED;
            }
            return ResponseClassification.VALID;
        }
        if (status >= 500) {
            return ResponseClassification.TRANSIENT_ERROR;
        }
        if (status == 403 || status == 429) {
            return ResponseClassification.BLOCKED;
        }
        if (status >= 200 && status < 300) {
            if (isHtmlChallenge(response.contentType(), response.body())) {
                return ResponseClassification.BLOCKED;
            }
            return ResponseClassification.VALID;
        }
        return ResponseClassification.TRANSIENT_ERROR;
    }

    private static boolean isHtmlChallenge(String contentType, byte[] body) {
        if (body == null || body.length == 0) {
            return false;
        }
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains("html")) {
            return false;
        }
        int scanLen = Math.min(body.length, MAX_CHALLENGE_SCAN_BYTES);
        String text = new String(body, 0, scanLen, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
        for (String marker : CHALLENGE_MARKERS) {
            if (text.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return "sha256:" + HexFormat.of().formatHex(digest.digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
