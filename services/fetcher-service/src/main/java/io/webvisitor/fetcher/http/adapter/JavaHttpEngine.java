package io.webvisitor.fetcher.http.adapter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import io.webvisitor.fetcher.http.domain.HttpClientPort;
import io.webvisitor.traversal.guard.VisitDecision;
import jakarta.annotation.PreDestroy;

/**
 * Stateless HTTP/Network Engine backed by {@link HttpClient} and Java 25
 * Virtual Threads, with bounded response body reads, global in-flight byte
 * budgeting, connect-time IP-pinned SSRF protection, {@code ON_REDIRECT} and
 * streaming {@code RESPONSE_HEAD} guard hooks, and clean lifecycle shutdown.
 */
@Component
public class JavaHttpEngine implements HttpClientPort, AutoCloseable {

    private static final long DEFAULT_TIMEOUT_MS = 5_000L;
    private static final int DEFAULT_MAX_RESPONSE_BYTES = 10 * 1024 * 1024;
    private static final int DEFAULT_MAX_INFLIGHT_BYTES = 64 * 1024 * 1024;
    private static final int DEFAULT_MAX_REDIRECTS = 5;
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);
    private static final Set<String> SENSITIVE_HEADERS = Set.of("authorization", "cookie", "proxy-authorization");
    private static final Set<String> BODY_METHODS = Set.of("POST", "PUT", "DELETE", "PATCH");

    private final ExecutorService executor;
    private final HttpClient httpClient;
    private final int maxResponseBytes;
    private final int maxRedirects;
    private final boolean allowCrossOriginRedirects;
    private final SafeAddressValidator addressValidator;
    private final Semaphore inflightByteBudget;

    public JavaHttpEngine() {
        this(DEFAULT_MAX_RESPONSE_BYTES, DEFAULT_MAX_REDIRECTS, false, new SafeAddressValidator(), DEFAULT_MAX_INFLIGHT_BYTES);
    }

    public JavaHttpEngine(int maxResponseBytes, int maxRedirects, boolean allowCrossOriginRedirects) {
        this(maxResponseBytes, maxRedirects, allowCrossOriginRedirects, new SafeAddressValidator(), DEFAULT_MAX_INFLIGHT_BYTES);
    }

    @Autowired
    public JavaHttpEngine(
            @Value("${fetcher.http.max-response-bytes:10485760}") int maxResponseBytes,
            @Value("${fetcher.http.max-redirects:5}") int maxRedirects,
            @Value("${fetcher.http.allow-cross-origin-redirects:false}") boolean allowCrossOriginRedirects,
            @Value("${fetcher.http.max-inflight-bytes:67108864}") int maxInflightBytes
    ) {
        this(maxResponseBytes, maxRedirects, allowCrossOriginRedirects, new SafeAddressValidator(), maxInflightBytes);
    }

    JavaHttpEngine(
            int maxResponseBytes,
            int maxRedirects,
            boolean allowCrossOriginRedirects,
            SafeAddressValidator addressValidator,
            int maxInflightBytes
    ) {
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes must be > 0, got: " + maxResponseBytes);
        }
        if (maxRedirects < 0) {
            throw new IllegalArgumentException("maxRedirects must be >= 0, got: " + maxRedirects);
        }
        if (maxInflightBytes < maxResponseBytes) {
            throw new IllegalArgumentException("maxInflightBytes must be >= maxResponseBytes");
        }
        this.maxResponseBytes = maxResponseBytes;
        this.maxRedirects = maxRedirects;
        this.allowCrossOriginRedirects = allowCrossOriginRedirects;
        this.addressValidator = addressValidator != null ? addressValidator : new SafeAddressValidator();
        this.inflightByteBudget = new Semaphore(maxInflightBytes, true);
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

            URI initialUri = validateHttpUri(URI.create(request.url()), request.blockPrivateNetworks());
            URI currentUri = initialUri;
            URI redirectedFromUri = null;
            boolean originChanged = false;
            String method = (request.method() == null || request.method().isBlank())
                    ? "GET"
                    : request.method().toUpperCase(Locale.ROOT);
            String currentBody = request.body();

            for (int redirectCount = 0; redirectCount <= maxRedirects; redirectCount++) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos),
                            "Request timeout exceeded", currentUri, redirectedFromUri, null);
                }
                int remainingMs = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, remainingNanos / 1_000_000L));

                boolean stripSensitive = originChanged;
                Map<String, String> effectiveHeaders = filterHeaders(request.headers(), stripSensitive);

                int status;
                String respContentType;
                String location;
                byte[] respBody;
                VisitDecision headGuardDecision = null;

                if (request.blockPrivateNetworks()) {
                    InetAddress pinnedIp;
                    try {
                        pinnedIp = addressValidator.resolveAndPinSafeAddress(currentUri);
                    } catch (SecurityException ex) {
                        VisitDecision decision = VisitDecision.abortRun(VisitDecision.ReasonCode.PRIVATE_NETWORK, ex.getMessage());
                        return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos),
                                ex.getMessage(), currentUri, redirectedFromUri, decision);
                    } catch (IOException ex) {
                        return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos),
                                ex.getMessage(), currentUri, redirectedFromUri, null);
                    }
                    PinnedHttpExecutor.RawPinnedResponse pinnedResp = PinnedHttpExecutor.execute(
                            currentUri,
                            pinnedIp,
                            method,
                            effectiveHeaders,
                            currentBody,
                            remainingMs,
                            maxResponseBytes,
                            inflightByteBudget,
                            REDIRECT_STATUSES,
                            redirectedFromUri,
                            request.responseHeadGuard()
                    );
                    status = pinnedResp.statusCode();
                    respContentType = pinnedResp.firstHeader("Content-Type");
                    location = pinnedResp.firstHeader("Location");
                    respBody = pinnedResp.body();
                    headGuardDecision = pinnedResp.guardDecision();
                } else {
                    HttpRequest.BodyPublisher publisher = (currentBody != null && !currentBody.isEmpty() && BODY_METHODS.contains(method))
                            ? HttpRequest.BodyPublishers.ofString(currentBody, StandardCharsets.UTF_8)
                            : HttpRequest.BodyPublishers.noBody();
                    HttpRequest.Builder builder = HttpRequest.newBuilder()
                            .uri(currentUri)
                            .timeout(Duration.ofNanos(remainingNanos))
                            .method(method, publisher);
                    effectiveHeaders.forEach(builder::header);

                    AtomicReference<VisitDecision> guardRef = new AtomicReference<>();
                    URI capturedCurrent = currentUri;
                    URI capturedRedirectedFrom = redirectedFromUri;
                    CompletableFuture<HttpResponse<byte[]>> responseFuture = httpClient.sendAsync(
                            builder.build(),
                            boundedBodyHandler(request.responseHeadGuard(), capturedCurrent, capturedRedirectedFrom, guardRef)
                    );
                    HttpResponse<byte[]> response;
                    try {
                        response = responseFuture.get(remainingNanos, TimeUnit.NANOSECONDS);
                    } catch (TimeoutException ex) {
                        responseFuture.cancel(true);
                        return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos),
                                "Request timeout exceeded", currentUri, redirectedFromUri, null);
                    } catch (InterruptedException ex) {
                        responseFuture.cancel(true);
                        throw ex;
                    } catch (ExecutionException ex) {
                        if (guardRef.get() != null) {
                            VisitDecision decision = guardRef.get();
                            return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos),
                                    decision.reason(), currentUri, redirectedFromUri, decision);
                        }
                        throw ex;
                    }
                    status = response.statusCode();
                    respContentType = contentType(response);
                    location = response.headers().firstValue("Location").orElse(null);
                    respBody = response.body() != null ? response.body() : new byte[0];
                    headGuardDecision = guardRef.get();
                }

                if (headGuardDecision != null && headGuardDecision.action() != VisitDecision.Action.VISIT) {
                    return new FetchResponse(status, respContentType != null ? respContentType : "application/octet-stream",
                            new byte[0], elapsedMs(startNanos), headGuardDecision.reason(), currentUri, redirectedFromUri, headGuardDecision);
                }

                if (REDIRECT_STATUSES.contains(status)) {
                    if (location == null || location.isBlank()) {
                        return new FetchResponse(status, respContentType != null ? respContentType : "application/octet-stream",
                                new byte[0], elapsedMs(startNanos), null, currentUri, redirectedFromUri, null);
                    }
                    if (redirectCount >= maxRedirects) {
                        return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos),
                                "Too many redirects (max " + maxRedirects + ")", currentUri, redirectedFromUri, null);
                    }
                    URI nextUri = validateHttpUri(currentUri.resolve(location), request.blockPrivateNetworks());
                    if (request.redirectGuard() != null) {
                        VisitDecision redirectDecision = request.redirectGuard().apply(currentUri, nextUri);
                        if (redirectDecision != null && redirectDecision.action() != VisitDecision.Action.VISIT) {
                            return new FetchResponse(status, respContentType, new byte[0], elapsedMs(startNanos),
                                    redirectDecision.reason(), nextUri, currentUri, redirectDecision);
                        }
                    } else if (!allowCrossOriginRedirects && !isAllowedSameOriginRedirect(currentUri, nextUri)) {
                        return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos),
                                "Cross-origin redirect blocked: " + nextUri, nextUri, currentUri,
                                VisitDecision.skip(VisitDecision.ReasonCode.REDIRECT_DENIED, "Cross-origin redirect blocked"));
                    }
                    boolean sameOrigin = isSameOrigin(initialUri, nextUri);
                    if (!sameOrigin) {
                        originChanged = true;
                        if (BODY_METHODS.contains(method)) {
                            currentBody = null;
                        }
                    }
                    if ((status == 303 || status == 301 || status == 302) && !"GET".equals(method) && !"HEAD".equals(method)) {
                        method = "GET";
                        currentBody = null;
                    }
                    redirectedFromUri = currentUri;
                    currentUri = nextUri;
                    continue;
                }

                return new FetchResponse(
                        status,
                        respContentType != null ? respContentType : "application/octet-stream",
                        respBody != null ? respBody : new byte[0],
                        elapsedMs(startNanos),
                        null,
                        currentUri,
                        redirectedFromUri,
                        null
                );
            }
            return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos),
                    "Too many redirects", currentUri, redirectedFromUri, null);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos), "Interrupted", null, null, null);
        } catch (UncheckedIOException | CompletionException | ExecutionException | CancellationException | IllegalArgumentException | IOException ex) {
            Throwable root = (ex instanceof ExecutionException
                    || ex instanceof CompletionException
                    || ex instanceof UncheckedIOException) && ex.getCause() != null
                    ? ex.getCause()
                    : ex;
            String message = root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
            return new FetchResponse(0, null, new byte[0], elapsedMs(startNanos), message, null, null, null);
        }
    }

    @PreDestroy
    @Override
    public void close() {
        httpClient.close();
        executor.close();
    }

    private static Map<String, String> filterHeaders(Map<String, String> headers, boolean stripSensitive) {
        if (headers == null || headers.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        headers.forEach((name, value) -> {
            if (name == null || value == null) {
                return;
            }
            if (stripSensitive && SENSITIVE_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                return;
            }
            out.put(name, value);
        });
        return out;
    }

    private HttpResponse.BodyHandler<byte[]> boundedBodyHandler(
            java.util.function.Function<FetchRequest.ResponseHead, VisitDecision> headGuard,
            URI finalUri,
            URI redirectedFromUri,
            AtomicReference<VisitDecision> guardRef
    ) {
        return responseInfo -> {
            if (REDIRECT_STATUSES.contains(responseInfo.statusCode())) {
                return HttpResponse.BodySubscribers.replacing(new byte[0]);
            }
            String ct = responseInfo.headers().firstValue("Content-Type").orElse("application/octet-stream");
            long declaredLength = responseInfo.headers()
                    .firstValueAsLong("Content-Length")
                    .orElse(-1L);
            if (headGuard != null) {
                VisitDecision decision = headGuard.apply(new FetchRequest.ResponseHead(
                        responseInfo.statusCode(), ct, declaredLength, finalUri, redirectedFromUri
                ));
                if (decision != null && decision.action() != VisitDecision.Action.VISIT) {
                    guardRef.set(decision);
                    return failingSubscriber(new ResponseGuardAbortedException(decision.reason()));
                }
            }
            if (declaredLength > maxResponseBytes) {
                return failingSubscriber(new ResponseTooLargeException(
                        "Response Content-Length " + declaredLength + " exceeds maxResponseBytes " + maxResponseBytes
                ));
            }
            return new BoundedByteArrayBodySubscriber(maxResponseBytes, inflightByteBudget);
        };
    }

    private static HttpResponse.BodySubscriber<byte[]> failingSubscriber(IOException ex) {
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

    private URI validateHttpUri(URI uri, boolean strictSsrf) {
        addressValidator.validateUriSyntax(uri, strictSsrf, strictSsrf);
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

    private static final class ResponseGuardAbortedException extends IOException {

        ResponseGuardAbortedException(String message) {
            super(message);
        }
    }

    private static final class BoundedByteArrayBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {

        private final int maxBytes;
        private final Semaphore globalBudget;
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        private int totalBytes;
        private int acquiredPermits;
        private boolean terminated;

        BoundedByteArrayBodySubscriber(int maxBytes, Semaphore globalBudget) {
            this.maxBytes = maxBytes;
            this.globalBudget = globalBudget;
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
                    fail(new ResponseTooLargeException("Response body exceeds maxResponseBytes " + maxBytes));
                    return;
                }
                if (globalBudget != null) {
                    if (!globalBudget.tryAcquire(remaining)) {
                        fail(new ResponseTooLargeException("Global in-flight response byte budget exhausted"));
                        return;
                    }
                    acquiredPermits += remaining;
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
                releaseBudget();
                body.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!terminated) {
                terminated = true;
                byte[] bytes = buffer.toByteArray();
                releaseBudget();
                body.complete(bytes);
            }
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        private void fail(IOException ex) {
            terminated = true;
            if (subscription != null) {
                subscription.cancel();
            }
            releaseBudget();
            body.completeExceptionally(ex);
        }

        private void releaseBudget() {
            if (globalBudget != null && acquiredPermits > 0) {
                globalBudget.release(acquiredPermits);
                acquiredPermits = 0;
            }
        }
    }
}
