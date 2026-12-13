package io.webvisitor.fetcher.http.adapter;

import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import io.webvisitor.fetcher.http.domain.HttpClientPort;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Executors;

/**
 * Stateless HTTP/Network Engine backed by {@link HttpClient} and Java 25 Virtual Threads.
 */
@Component
public class JavaHttpEngine implements HttpClientPort {

    private static final long DEFAULT_TIMEOUT_MS = 5_000L;

    private final HttpClient httpClient;

    public JavaHttpEngine() {
        this.httpClient = HttpClient.newBuilder()
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Override
    public FetchResponse execute(FetchRequest request) {
        long startNanos = System.nanoTime();
        try {
            long timeout = request.timeoutMs() > 0 ? request.timeoutMs() : DEFAULT_TIMEOUT_MS;
            String method = (request.method() == null || request.method().isBlank())
                    ? "GET"
                    : request.method().toUpperCase();

            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(request.url()))
                    .timeout(Duration.ofMillis(timeout))
                    .method(method, HttpRequest.BodyPublishers.noBody());

            if (request.headers() != null) {
                request.headers().forEach(builder::header);
            }

            HttpResponse<byte[]> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            long latencyMs = elapsedMs(startNanos);
            String contentType = response.headers().firstValue("Content-Type").orElse("application/octet-stream");
            byte[] body = response.body() != null ? response.body() : new byte[0];
            return new FetchResponse(response.statusCode(), contentType, body, latencyMs, null);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos), "Interrupted");
        } catch (IOException | IllegalArgumentException ex) {
            return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos), ex.getMessage());
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
