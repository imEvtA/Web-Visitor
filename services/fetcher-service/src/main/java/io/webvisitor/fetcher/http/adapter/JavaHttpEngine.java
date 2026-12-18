package io.webvisitor.fetcher.http.adapter;

import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import io.webvisitor.fetcher.http.domain.HttpClientPort;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Stateless HTTP/Network Engine backed by {@link HttpClient} and Java 25 Virtual Threads,
 * with bounded response body reads, safe redirect validation, and clean lifecycle shutdown.
 */
@Component
public class JavaHttpEngine implements HttpClientPort, AutoCloseable {

    private static final long DEFAULT_TIMEOUT_MS = 5_000L;
    private static final int DEFAULT_MAX_RESPONSE_BYTES = 10 * 1024 * 1024;
    private static final int DEFAULT_MAX_REDIRECTS = 5;
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);
    private static final Set<String> SENSITIVE_HEADERS = Set.of("authorization", "cookie", "proxy-authorization");

    private final ExecutorService executor;
    private final HttpClient httpClient;
    private final int maxResponseBytes;
    private final int maxRedirects;
    private final boolean allowCrossOriginRedirects;

    public JavaHttpEngine() {
        this(DEFAULT_MAX_RESPONSE_BYTES, DEFAULT_MAX_REDIRECTS, false);
    }

    @Autowired
    public JavaHttpEngine(
            @Value("${fetcher.http.max-response-bytes:10485760}") int maxResponseBytes,
            @Value("${fetcher.http.max-redirects:5}") int maxRedirects,
            @Value("${fetcher.http.allow-cross-origin-redirects:false}") boolean allowCrossOriginRedirects
    ) {
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes must be > 0, got: " + maxResponseBytes);
        }
        if (maxRedirects < 0) {
            throw new IllegalArgumentException("maxRedirects must be >= 0, got: " + maxRedirects);
        }
        this.maxResponseBytes = maxResponseBytes;
        this.maxRedirects = maxRedirects;
        this.allowCrossOriginRedirects = allowCrossOriginRedirects;
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.httpClient = HttpClient.newBuilder()
                .executor(this.executor)
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public FetchResponse execute(FetchRequest request) {
        long startNanos = System.nanoTime();
        try {
            if (request == null || request.url() == null || request.url().isBlank()) {
                throw new IllegalArgumentException("FetchRequest and request.url() must not be null or blank");
            }
            long totalTimeoutMs = request.timeoutMs() > 0 ? request.timeoutMs() : DEFAULT_TIMEOUT_MS;
            long deadlineNanos = startNanos + Duration.ofMillis(totalTimeoutMs).toNanos();

            URI initialUri = validateHttpUri(URI.create(request.url()));
            URI currentUri = initialUri;
            boolean originChanged = false;
            String method = (request.method() == null || request.method().isBlank())
                    ? "GET"
                    : request.method().toUpperCase(Locale.ROOT);

            for (int redirectCount = 0; redirectCount <= maxRedirects; redirectCount++) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos), "Request timeout exceeded");
                }
                HttpRequest.Builder builder = HttpRequest.newBuilder()
                        .uri(currentUri)
                        .timeout(Duration.ofNanos(remainingNanos))
                        .method(method, HttpRequest.BodyPublishers.noBody());

                boolean stripSensitiveHeaders = allowCrossOriginRedirects && originChanged;
                if (request.headers() != null) {
                    request.headers().forEach((name, value) -> {
                        if (name == null || value == null) {
                            return;
                        }
                        if (stripSensitiveHeaders && SENSITIVE_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                            return;
                        }
                        builder.header(name, value);
                    });
                }

                CompletableFuture<HttpResponse<byte[]>> responseFuture = httpClient.sendAsync(
                        builder.build(),
                        boundedBodyHandler()
                );
                HttpResponse<byte[]> response;
                try {
                    response = responseFuture.get(remainingNanos, TimeUnit.NANOSECONDS);
                } catch (TimeoutException ex) {
                    responseFuture.cancel(true);
                    return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos), "Request timeout exceeded");
                } catch (InterruptedException ex) {
                    responseFuture.cancel(true);
                    throw ex;
                }

                int status = response.statusCode();
                if (REDIRECT_STATUSES.contains(status)) {
                    String location = response.headers().firstValue("Location").orElse(null);
                    if (location == null || location.isBlank()) {
                        return new FetchResponse(status, contentType(response), new byte[0], elapsedMs(startNanos), null);
                    }
                    if (redirectCount >= maxRedirects) {
                        return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos),
                                "Too many redirects (max " + maxRedirects + ")");
                    }
                    URI nextUri = validateHttpUri(currentUri.resolve(location));
                    if (!allowCrossOriginRedirects && !isAllowedSameOriginRedirect(currentUri, nextUri)) {
                        return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos),
                                "Cross-origin redirect blocked: " + nextUri);
                    }
                    if (!isSameOrigin(initialUri, nextUri)) {
                        originChanged = true;
                    }
                    currentUri = nextUri;
                    if (status == 303 || ((status == 301 || status == 302) && !"GET".equals(method) && !"HEAD".equals(method))) {
                        method = "GET";
                    }
                    continue;
                }

                byte[] body = response.body() != null ? response.body() : new byte[0];
                return new FetchResponse(status, contentType(response), body, elapsedMs(startNanos), null);
            }
            return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos), "Too many redirects");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos), "Interrupted");
        } catch (UncheckedIOException | CompletionException | ExecutionException | CancellationException | IllegalArgumentException ex) {
            Throwable root = (ex instanceof ExecutionException
                    || ex instanceof CompletionException
                    || ex instanceof UncheckedIOException) && ex.getCause() != null
                    ? ex.getCause()
                    : ex;
            String message = root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
            return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos), message);
        }
    }

    @PreDestroy
    @Override
    public void close() {
        httpClient.close();
        executor.close();
    }

    private HttpResponse.BodyHandler<byte[]> boundedBodyHandler() {
        return responseInfo -> {
            if (REDIRECT_STATUSES.contains(responseInfo.statusCode())) {
                return HttpResponse.BodySubscribers.replacing(new byte[0]);
            }
            long declaredLength = responseInfo.headers()
                    .firstValueAsLong("Content-Length")
                    .orElse(-1L);
            if (declaredLength > maxResponseBytes) {
                return failingSubscriber(new ResponseTooLargeException(
                        "Response Content-Length " + declaredLength + " exceeds maxResponseBytes " + maxResponseBytes
                ));
            }
            return new BoundedByteArrayBodySubscriber(maxResponseBytes);
        };
    }

    private static HttpResponse.BodySubscriber<byte[]> failingSubscriber(ResponseTooLargeException ex) {
        return new HttpResponse.BodySubscriber<>() {
            private final CompletableFuture<byte[]> failedFuture = new CompletableFuture<>();

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.cancel();
                failedFuture.completeExceptionally(ex);
            }

            @Override
            public void onNext(List<ByteBuffer> item) {
            }

            @Override
            public void onError(Throwable throwable) {
                failedFuture.completeExceptionally(ex);
            }

            @Override
            public void onComplete() {
                failedFuture.completeExceptionally(ex);
            }

            @Override
            public CompletionStage<byte[]> getBody() {
                return failedFuture;
            }
        };
    }

    private static URI validateHttpUri(URI uri) {
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("Unsupported URI scheme: " + scheme);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("URI must include a host: " + uri);
        }
        return uri;
    }

    private static boolean isSameOrigin(URI a, URI b) {
        if (!a.getHost().equalsIgnoreCase(b.getHost())) {
            return false;
        }
        String aScheme = a.getScheme().toLowerCase(Locale.ROOT);
        String bScheme = b.getScheme().toLowerCase(Locale.ROOT);
        return aScheme.equals(bScheme)
                && effectivePort(aScheme, a.getPort()) == effectivePort(bScheme, b.getPort());
    }

    static boolean isAllowedSameOriginRedirect(URI origin, URI target) {
        if (isSameOrigin(origin, target)) {
            return true;
        }
        if (!origin.getHost().equalsIgnoreCase(target.getHost())) {
            return false;
        }
        String originScheme = origin.getScheme().toLowerCase(Locale.ROOT);
        String targetScheme = target.getScheme().toLowerCase(Locale.ROOT);
        // Allow standard HTTP:80 -> HTTPS:443 upgrade on the same host
        return "http".equals(originScheme) && effectivePort(originScheme, origin.getPort()) == 80
                && "https".equals(targetScheme) && effectivePort(targetScheme, target.getPort()) == 443;
    }

    private static int effectivePort(String scheme, int port) {
        if (port > 0) {
            return port;
        }
        return "https".equals(scheme) ? 443 : 80;
    }

    private static String contentType(HttpResponse<?> response) {
        return response.headers().firstValue("Content-Type").orElse("application/octet-stream");
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static final class ResponseTooLargeException extends IOException {
        ResponseTooLargeException(String message) {
            super(message);
        }
    }

    private static final class BoundedByteArrayBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {

        private final int maxBytes;
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        private int totalBytes;
        private boolean terminated;

        BoundedByteArrayBodySubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            if (this.subscription != null) {
                subscription.cancel();
                return;
            }
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> item) {
            if (terminated) {
                return;
            }
            for (ByteBuffer bb : item) {
                int remaining = bb.remaining();
                if (remaining == 0) {
                    continue;
                }
                if ((long) totalBytes + remaining > maxBytes) {
                    terminated = true;
                    subscription.cancel();
                    body.completeExceptionally(new ResponseTooLargeException(
                            "Response body exceeds maxResponseBytes " + maxBytes
                    ));
                    return;
                }
                byte[] chunk = new byte[remaining];
                bb.get(chunk);
                buffer.write(chunk, 0, chunk.length);
                totalBytes += remaining;
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable throwable) {
            if (!terminated) {
                terminated = true;
                body.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!terminated) {
                terminated = true;
                body.complete(buffer.toByteArray());
            }
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }
    }
}
