package io.webvisitor.fetcher.classifier.application;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.events.NewPageEvent;
import io.webvisitor.fetcher.classifier.adapter.ValkeyDedupAdapter;
import io.webvisitor.fetcher.classifier.domain.EventPublisherPort;
import io.webvisitor.fetcher.classifier.domain.ResponseClassification;
import io.webvisitor.fetcher.classifier.domain.ValkeyCachePort;
import io.webvisitor.fetcher.classifier.domain.ValkeyDedupPort;
import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import io.webvisitor.valkey.PayloadCompressor;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResponseClassifierServiceTest {

    private static FetchRequest req(String targetId, String nodeId, String traceId, String url) {
        return new FetchRequest(targetId, nodeId, traceId, url, "GET", Map.of(), 1000, null, null, null, false);
    }

    private static FetchResponse resp(int status, String contentType, byte[] body, long latencyMs, String error) {
        return new FetchResponse(status, contentType, body, latencyMs, error, null, null, null);
    }

    @Test
    void classifiesValidBlockedAndTransientResponses() {
        assertEquals(
                ResponseClassification.VALID,
                ResponseClassifierService.classify(resp(200, "application/json", "{}".getBytes(), 10, null), Set.of())
        );
        assertEquals(
                ResponseClassification.BLOCKED,
                ResponseClassifierService.classify(resp(429, "text/plain", new byte[0], 10, null), Set.of())
        );
        assertEquals(
                ResponseClassification.BLOCKED,
                ResponseClassifierService.classify(resp(403, "text/html", new byte[0], 10, null), Set.of())
        );
        assertEquals(
                ResponseClassification.BLOCKED,
                ResponseClassifierService.classify(resp(
                        200, "text/html;charset=UTF-8",
                        "<html><div class=\"cf-challenge\">Verify you are human</div></html>".getBytes(StandardCharsets.UTF_8),
                        10, null
                ), Set.of())
        );
        assertEquals(
                ResponseClassification.TRANSIENT_ERROR,
                ResponseClassifierService.classify(resp(503, "text/plain", new byte[0], 10, null), Set.of())
        );
        assertEquals(
                ResponseClassification.TRANSIENT_ERROR,
                ResponseClassifierService.classify(resp(0, null, new byte[0], 50, "Connection refused"), Set.of())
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

        FetchRequest request = req("t1", "news", "trace-1", "http://mock/news");
        byte[] rawHtml = ("<ul>" + "<li>news item</li>".repeat(20) + "</ul>").getBytes(StandardCharsets.UTF_8);
        FetchResponse response = resp(200, "text/html", rawHtml, 12, null);

        // 1. Dedup unchanged -> skips cache write and event publish
        when(dedupPort.isDuplicate(eq("dedup:t1:news"), any())).thenReturn(true);
        var dedupSkipped = service.classifyAndHandle(request, response, true, CompressionType.LZ4, null, Set.of());
        assertEquals(ResponseClassification.VALID, dedupSkipped.classification());
        assertEquals(false, dedupSkipped.dispatchedToParser());
        verify(cachePort, never()).writeOnce(any(), any(), any());
        verify(publisherPort, never()).publishNewPage(any(), any());
        verify(dedupPort, never()).isChangedAndUpdate(any(), any(), any());
        assertEquals(1.0, meterRegistry.counter("visitor_dedup_skipped_total", "target", "t1", "node", "news").count());

        // 2. Dedup changed, but Write-Once ACK false -> does NOT publish NewPageEvent and does NOT commit dedup hash
        when(dedupPort.isDuplicate(eq("dedup:t1:news"), any())).thenReturn(false);
        when(cachePort.writeOnce(eq("page:t1:news:trace-1"), any(), eq(Duration.ofSeconds(120))))
                .thenReturn(false);
        assertEquals(false, service.classifyAndHandle(request, response, true, CompressionType.LZ4, null, Set.of()).dispatchedToParser());
        verify(publisherPort, never()).publishNewPage(any(), any());
        verify(dedupPort, never()).isChangedAndUpdate(any(), any(), any());

        // 3. Write-Once ACK true -> compresses with LZ4, publishes NewPageEvent, THEN commits dedup hash
        when(cachePort.writeOnce(eq("page:t1:news:trace-1"), any(), eq(Duration.ofSeconds(120))))
                .thenReturn(true);
        when(dedupPort.isChangedAndUpdate(eq("dedup:t1:news"), any(), eq(Duration.ofSeconds(86400))))
                .thenReturn(true);
        assertEquals(true, service.classifyAndHandle(request, response, true, CompressionType.LZ4, null, Set.of()).dispatchedToParser());

        var order = org.mockito.Mockito.inOrder(cachePort, publisherPort, dedupPort);
        order.verify(cachePort).writeOnce(eq("page:t1:news:trace-1"), any(), eq(Duration.ofSeconds(120)));
        order.verify(publisherPort).publishNewPage(eq("t1:news"), any());
        order.verify(dedupPort).isChangedAndUpdate(eq("dedup:t1:news"), any(), eq(Duration.ofSeconds(86400)));

        ArgumentCaptor<byte[]> bytesCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(cachePort, org.mockito.Mockito.times(2))
                .writeOnce(eq("page:t1:news:trace-1"), bytesCaptor.capture(), eq(Duration.ofSeconds(120)));
        assertArrayEquals(rawHtml, PayloadCompressor.decompress(bytesCaptor.getValue(), CompressionType.LZ4));

        ArgumentCaptor<NewPageEvent> eventCaptor = ArgumentCaptor.forClass(NewPageEvent.class);
        verify(publisherPort).publishNewPage(eq("t1:news"), eventCaptor.capture());
        assertEquals(CompressionType.LZ4, eventCaptor.getValue().compression());
        assertEquals("page:t1:news:trace-1", eventCaptor.getValue().valkeyKey());
        assertEquals("http://mock/news", eventCaptor.getValue().url());
        assertEquals(3.0, meterRegistry.counter(
                "visitor_fetch_requests_total",
                "target", "t1", "node", "news", "classification", "VALID"
        ).count());
        org.junit.jupiter.api.Assertions.assertTrue(
                meterRegistry.scrape().contains("visitor_fetch_latency_seconds_bucket"),
                "Expected Prometheus scrape output to contain visitor_fetch_latency_seconds_bucket"
        );
    }

    @Test
    void doesNotCommitDedupHashWhenKafkaPublishFails() {
        ValkeyCachePort cachePort = mock(ValkeyCachePort.class);
        ValkeyDedupPort dedupPort = mock(ValkeyDedupPort.class);
        EventPublisherPort publisherPort = mock(EventPublisherPort.class);
        ResponseClassifierService service = new ResponseClassifierService(
                cachePort, dedupPort, publisherPort, new PrometheusMeterRegistry(PrometheusConfig.DEFAULT), 120, 86400
        );

        when(dedupPort.isDuplicate(any(), any())).thenReturn(false);
        when(cachePort.writeOnce(any(), any(), any())).thenReturn(true);
        org.mockito.Mockito.doThrow(new IllegalStateException("Kafka timeout"))
                .when(publisherPort).publishNewPage(any(), any());

        FetchRequest request = req("t1", "news", "trace-2", "http://mock/news");
        FetchResponse response = resp(200, "text/html", "<html>fresh</html>".getBytes(StandardCharsets.UTF_8), 5, null);

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> service.classifyAndHandle(request, response, true, CompressionType.NONE, null, Set.of())
        );
        verify(dedupPort, never()).isChangedAndUpdate(any(), any(), any());
    }

    @Test
    void doesNotScanNullContentTypeAsHtmlChallenge() {
        FetchResponse response = resp(
                200,
                null,
                "verify you are human".getBytes(StandardCharsets.UTF_8),
                5,
                null
        );
        assertEquals(ResponseClassification.VALID, ResponseClassifierService.classify(response, Set.of()));
    }

    @Test
    void rejectsNonPositiveTtlInClassifierAndDedupAdapter() {
        ValkeyCachePort cachePort = mock(ValkeyCachePort.class);
        ValkeyDedupPort dedupPort = mock(ValkeyDedupPort.class);
        EventPublisherPort publisherPort = mock(EventPublisherPort.class);
        PrometheusMeterRegistry meterRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

        assertThrows(IllegalArgumentException.class, () -> new ResponseClassifierService(
                cachePort, dedupPort, publisherPort, meterRegistry, 0, 86400
        ));
        assertThrows(IllegalArgumentException.class, () -> new ResponseClassifierService(
                cachePort, dedupPort, publisherPort, meterRegistry, 120, 0
        ));

        ValkeyDedupAdapter adapter = new ValkeyDedupAdapter(mock(StringRedisTemplate.class));
        assertThrows(IllegalArgumentException.class, () -> adapter.isChangedAndUpdate("dedup:t1:n1", "sha256:aaa", null));
        assertThrows(IllegalArgumentException.class, () -> adapter.isChangedAndUpdate("dedup:t1:n1", "sha256:aaa", Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> adapter.isChangedAndUpdate("dedup:t1:n1", "sha256:aaa", Duration.ofMillis(500)));
    }
}
