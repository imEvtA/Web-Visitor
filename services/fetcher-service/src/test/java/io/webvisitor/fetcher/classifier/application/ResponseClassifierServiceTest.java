package io.webvisitor.fetcher.classifier.application;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.events.NewPageEvent;
import io.webvisitor.fetcher.classifier.domain.EventPublisherPort;
import io.webvisitor.fetcher.classifier.domain.ResponseClassification;
import io.webvisitor.fetcher.classifier.domain.ValkeyCachePort;
import io.webvisitor.fetcher.classifier.domain.ValkeyDedupPort;
import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import io.webvisitor.valkey.PayloadCompressor;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResponseClassifierServiceTest {

    @Test
    void classifiesValidBlockedAndTransientResponses() {
        assertEquals(
                ResponseClassification.VALID,
                ResponseClassifierService.classify(new FetchResponse(200, "application/json", "{}".getBytes(), 10, null))
        );
        assertEquals(
                ResponseClassification.BLOCKED,
                ResponseClassifierService.classify(new FetchResponse(429, "text/plain", new byte[0], 10, null))
        );
        assertEquals(
                ResponseClassification.BLOCKED,
                ResponseClassifierService.classify(new FetchResponse(403, "text/html", new byte[0], 10, null))
        );
        assertEquals(
                ResponseClassification.BLOCKED,
                ResponseClassifierService.classify(new FetchResponse(
                        200, "text/html;charset=UTF-8",
                        "<html><div class=\"cf-challenge\">Verify you are human</div></html>".getBytes(StandardCharsets.UTF_8),
                        10, null
                ))
        );
        assertEquals(
                ResponseClassification.TRANSIENT_ERROR,
                ResponseClassifierService.classify(new FetchResponse(503, "text/plain", new byte[0], 10, null))
        );
        assertEquals(
                ResponseClassification.TRANSIENT_ERROR,
                ResponseClassifierService.classify(new FetchResponse(0, null, new byte[0], 50, "Connection refused"))
        );
    }

    @Test
    void handlesDedupCompressionWriteOnceAckAndMetrics() {
        ValkeyCachePort cachePort = mock(ValkeyCachePort.class);
        ValkeyDedupPort dedupPort = mock(ValkeyDedupPort.class);
        EventPublisherPort publisherPort = mock(EventPublisherPort.class);
        PrometheusMeterRegistry meterRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

        ResponseClassifierService service = new ResponseClassifierService(
                cachePort, dedupPort, publisherPort, meterRegistry, 120, 86400
        );

        FetchRequest request = new FetchRequest("t1", "news", "trace-1", "http://mock/news", "GET", Map.of(), 1000);
        byte[] rawHtml = ("<ul>" + "<li>news item</li>".repeat(20) + "</ul>").getBytes(StandardCharsets.UTF_8);
        FetchResponse response = new FetchResponse(200, "text/html", rawHtml, 12, null);

        // 1. Dedup unchanged -> skips cache write and event publish
        when(dedupPort.isChangedAndUpdate(eq("dedup:t1:news"), any(), eq(Duration.ofSeconds(86400))))
                .thenReturn(false);
        var dedupSkipped = service.classifyAndHandle(request, response, true, CompressionType.LZ4);
        assertEquals(ResponseClassification.VALID, dedupSkipped.classification());
        assertEquals(false, dedupSkipped.dispatchedToParser());
        verify(cachePort, never()).writeOnce(any(), any(), any());
        verify(publisherPort, never()).publishNewPage(any(), any());
        assertEquals(1.0, meterRegistry.counter("visitor_dedup_skipped_total", "target", "t1", "node", "news").count());

        // 2. Dedup changed, but Write-Once ACK false -> does NOT publish NewPageEvent
        when(dedupPort.isChangedAndUpdate(eq("dedup:t1:news"), any(), eq(Duration.ofSeconds(86400))))
                .thenReturn(true);
        when(cachePort.writeOnce(eq("page:t1:news:trace-1"), any(), eq(Duration.ofSeconds(120))))
                .thenReturn(false);
        assertEquals(false, service.classifyAndHandle(request, response, true, CompressionType.LZ4).dispatchedToParser());
        verify(publisherPort, never()).publishNewPage(any(), any());

        // 3. Write-Once ACK true -> compresses with LZ4 and publishes NewPageEvent
        when(cachePort.writeOnce(eq("page:t1:news:trace-1"), any(), eq(Duration.ofSeconds(120))))
                .thenReturn(true);
        assertEquals(true, service.classifyAndHandle(request, response, true, CompressionType.LZ4).dispatchedToParser());

        ArgumentCaptor<byte[]> bytesCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(cachePort, org.mockito.Mockito.times(2))
                .writeOnce(eq("page:t1:news:trace-1"), bytesCaptor.capture(), eq(Duration.ofSeconds(120)));
        assertArrayEquals(rawHtml, PayloadCompressor.decompress(bytesCaptor.getValue(), CompressionType.LZ4));

        ArgumentCaptor<NewPageEvent> eventCaptor = ArgumentCaptor.forClass(NewPageEvent.class);
        verify(publisherPort).publishNewPage(eq("t1:news"), eventCaptor.capture());
        assertEquals(CompressionType.LZ4, eventCaptor.getValue().compression());
        assertEquals("page:t1:news:trace-1", eventCaptor.getValue().valkeyKey());
        assertEquals(3.0, meterRegistry.counter(
                "visitor_fetch_requests_total",
                "target", "t1", "node", "news", "classification", "VALID"
        ).count());
        org.junit.jupiter.api.Assertions.assertTrue(
                meterRegistry.scrape().contains("visitor_fetch_latency_seconds_bucket"),
                "Expected Prometheus scrape output to contain visitor_fetch_latency_seconds_bucket"
        );
    }
}
