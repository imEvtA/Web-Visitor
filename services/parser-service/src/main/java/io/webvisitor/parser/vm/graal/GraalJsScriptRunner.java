package io.webvisitor.parser.vm.graal;

import io.webvisitor.parser.vm.domain.ScriptExecutionRequest;
import io.webvisitor.parser.vm.domain.ScriptExecutionResult;
import io.webvisitor.parser.vm.domain.ScriptRunnerPort;
import io.webvisitor.parser.vm.helper.HtmlHelper;
import jakarta.annotation.PreDestroy;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.ResourceLimits;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;
import org.springframework.stereotype.Component;

import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Isolated GraalJS script runner with reusable {@link Engine}, bounded LRU compiled {@link Source} cache,
 * {@link ResourceLimits}, non-blocking wall-clock timeout cancellation, and bounded JS-to-Java conversion.
 */
@Component
public class GraalJsScriptRunner implements ScriptRunnerPort {

    private static final int MAX_SOURCE_CACHE_SIZE = 500;
    private static final int MAX_OUTPUT_DEPTH = 32;
    private static final int MAX_OUTPUT_ARRAY_SIZE = 10_000;
    private static final int MAX_OUTPUT_TOTAL_NODES = 50_000;
    private static final int MAX_OUTPUT_STRING_LENGTH = 1_048_576;
    private static final int MAX_OUTPUT_TOTAL_CHARS = 4 * 1024 * 1024;
    private static final int MAX_OUTPUT_BIGINT_BITS = 256;

    private static final HostAccess RESTRICTED_HOST_ACCESS = HostAccess.newBuilder(HostAccess.EXPLICIT)
            .allowMapAccess(true)
            .allowListAccess(true)
            .build();

    private final Engine engine;
    private final ReentrantLock sourceCacheLock = new ReentrantLock();
    private final Map<String, Source> sourceCache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Source> eldest) {
            return size() > MAX_SOURCE_CACHE_SIZE;
        }
    };
    private final ScheduledExecutorService timeoutScheduler;
    private final ExecutorService cancelExecutor;
    private final long statementLimit;
    private final long timeoutMs;

    public GraalJsScriptRunner(
            @org.springframework.beans.factory.annotation.Value("${parser.vm.statement-limit:100000}") long statementLimit,
            @org.springframework.beans.factory.annotation.Value("${parser.vm.timeout-ms:100}") long timeoutMs
    ) {
        if (statementLimit <= 0) {
            throw new IllegalArgumentException("parser.vm.statement-limit must be > 0, got: " + statementLimit);
        }
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("parser.vm.timeout-ms must be > 0, got: " + timeoutMs);
        }
        this.statementLimit = statementLimit;
        this.timeoutMs = timeoutMs;
        this.engine = Engine.newBuilder("js")
                .option("engine.WarnInterpreterOnly", "false")
                .build();
        this.timeoutScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "graaljs-timeout-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        this.cancelExecutor = Executors.newVirtualThreadPerTaskExecutor();
        warmUpEngine();
    }

    private void warmUpEngine() {
        ResourceLimits warmupLimits = ResourceLimits.newBuilder()
                .statementLimit(1_000L, null)
                .build();
        try (Context warmup = Context.newBuilder("js")
                .engine(engine)
                .out(OutputStream.nullOutputStream())
                .err(OutputStream.nullOutputStream())
                .allowAllAccess(false)
                .allowHostAccess(RESTRICTED_HOST_ACCESS)
                .allowHostClassLookup(className -> false)
                .allowIO(IOAccess.NONE)
                .allowCreateThread(false)
                .allowNativeAccess(false)
                .allowEnvironmentAccess(EnvironmentAccess.NONE)
                .resourceLimits(warmupLimits)
                .build()) {
            warmup.eval("js", "1+1");
        }
        org.jsoup.Jsoup.parse("<html></html>");
    }

    @Override
    public ScriptExecutionResult execute(ScriptExecutionRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("ScriptExecutionRequest must not be null");
        }
        if (request.scriptBody() == null || request.scriptBody().isBlank()) {
            throw new IllegalArgumentException("scriptBody must not be null or blank");
        }
        long startNanos = System.nanoTime();
        AtomicBoolean completed = new AtomicBoolean(false);
        AtomicBoolean timedOut = new AtomicBoolean(false);
        ResourceLimits limits = ResourceLimits.newBuilder()
                .statementLimit(statementLimit, null)
                .build();

        try (Context context = Context.newBuilder("js")
                .engine(engine)
                .out(OutputStream.nullOutputStream())
                .err(OutputStream.nullOutputStream())
                .allowAllAccess(false)
                .allowHostAccess(RESTRICTED_HOST_ACCESS)
                .allowHostClassLookup(className -> false)
                .allowIO(IOAccess.NONE)
                .allowCreateThread(false)
                .allowNativeAccess(false)
                .allowEnvironmentAccess(EnvironmentAccess.NONE)
                .resourceLimits(limits)
                .build()) {

            ScheduledFuture<?> watchdog = timeoutScheduler.schedule(() -> {
                if (completed.compareAndSet(false, true)) {
                    timedOut.set(true);
                    try {
                        cancelExecutor.execute(() -> {
                            try {
                                context.close(true);
                            } catch (Exception ignored) {
                                // Best-effort cancellation on timeout
                            }
                        });
                    } catch (RejectedExecutionException ignored) {
                        // Runner is shutting down; context will close on exit
                    }
                }
            }, timeoutMs, TimeUnit.MILLISECONDS);

            try {
                Source source = compiledSource(request);
                context.eval(source);

                Value parseFn = context.getBindings("js").getMember("parse");
                if (parseFn == null || !parseFn.canExecute()) {
                    return ScriptExecutionResult.errorNanos(
                            "invalid_return",
                            "Strategy script must define function parse(ctx)",
                            elapsedNanos(startNanos)
                    );
                }

                Map<String, Object> ctx = buildContextMap(request);
                Value result = parseFn.execute(ctx);
                if (!isValidResultObject(result)) {
                    return ScriptExecutionResult.errorNanos(
                            "invalid_return",
                            "parse(ctx) must return an object { payload, transition }",
                            elapsedNanos(startNanos)
                    );
                }

                ConversionBudget budget = new ConversionBudget();
                Object payload = result.hasMember("payload")
                        ? toJavaValue(result.getMember("payload"), 0, budget)
                        : null;
                Map<String, Object> transition = extractTransition(result, budget);

                return ScriptExecutionResult.okNanos(payload, transition, elapsedNanos(startNanos));
            } finally {
                completed.set(true);
                watchdog.cancel(false);
            }
        } catch (InvalidScriptReturnException ex) {
            return ScriptExecutionResult.errorNanos("invalid_return", ex.getMessage(), elapsedNanos(startNanos));
        } catch (ScriptOutputLimitException ex) {
            return ScriptExecutionResult.errorNanos("resource_limit", ex.getMessage(), elapsedNanos(startNanos));
        } catch (PolyglotException ex) {
            long durationNanos = elapsedNanos(startNanos);
            if (timedOut.get() || ex.isCancelled()) {
                return ScriptExecutionResult.errorNanos("timeout", "Script execution timed out", durationNanos);
            }
            if (ex.isResourceExhausted()) {
                return ScriptExecutionResult.errorNanos("statement_limit", ex.getMessage(), durationNanos);
            }
            return ScriptExecutionResult.errorNanos("js_exception", ex.getMessage(), durationNanos);
        } catch (StackOverflowError err) {
            return ScriptExecutionResult.errorNanos("resource_limit", "Script stack overflow", elapsedNanos(startNanos));
        } catch (Exception ex) {
            long durationNanos = elapsedNanos(startNanos);
            if (timedOut.get()) {
                return ScriptExecutionResult.errorNanos("timeout", "Script execution timed out", durationNanos);
            }
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            return ScriptExecutionResult.errorNanos("js_exception", msg, durationNanos);
        }
    }

    @PreDestroy
    public void shutdown() {
        timeoutScheduler.shutdownNow();
        cancelExecutor.shutdownNow();
        engine.close();
    }

    private Source compiledSource(ScriptExecutionRequest request) {
        String scriptBody = request.scriptBody();
        String cacheKey = request.targetId() + ":" + request.nodeId()
                + ":" + request.strategyVersion() + ":" + sha256Hex(scriptBody);
        sourceCacheLock.lock();
        try {
            Source existing = sourceCache.get(cacheKey);
            if (existing != null) {
                return existing;
            }
            Source compiled = Source.newBuilder("js", scriptBody, request.nodeId() + ".js").buildLiteral();
            sourceCache.put(cacheKey, compiled);
            return compiled;
        } finally {
            sourceCacheLock.unlock();
        }
    }

    int cachedSourceCount() {
        sourceCacheLock.lock();
        try {
            return sourceCache.size();
        } finally {
            sourceCacheLock.unlock();
        }
    }

    private static boolean isValidResultObject(Value result) {
        if (result == null || result.isNull() || !result.hasMembers()) {
            return false;
        }
        if (result.hasArrayElements() || result.canExecute() || result.isHostObject()) {
            return false;
        }
        return result.hasMember("payload") || result.hasMember("transition");
    }

    private static Map<String, Object> buildContextMap(ScriptExecutionRequest request) {
        String raw = request.rawContent() != null ? request.rawContent() : "";
        boolean isHtml = request.contentType() != null
                && request.contentType().toLowerCase(Locale.ROOT).contains("html");
        HtmlHelper htmlHelper = isHtml ? new HtmlHelper(raw) : null;

        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("raw", raw);
        ctx.put("contentType", request.contentType() != null ? request.contentType() : "");
        ctx.put("url", request.url() != null ? request.url() : "");
        ctx.put("httpStatus", request.httpStatus());
        ctx.put("html", htmlHelper);
        return Collections.unmodifiableMap(ctx);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractTransition(Value result, ConversionBudget budget) {
        if (!result.hasMember("transition")) {
            return Map.of();
        }
        Value transitionVal = result.getMember("transition");
        if (transitionVal == null || transitionVal.isNull()) {
            return Map.of();
        }
        Object converted = toJavaValue(transitionVal, 0, budget);
        if (converted instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw new InvalidScriptReturnException("parse(ctx).transition must be an object or null");
    }

    private static Object toJavaValue(Value value, int depth, ConversionBudget budget) {
        budget.consumeNode();
        if (value == null || value.isNull()) {
            return null;
        }
        if (depth > MAX_OUTPUT_DEPTH) {
            throw new ScriptOutputLimitException("Script output exceeds max nesting depth of " + MAX_OUTPUT_DEPTH);
        }

        if (value.isHostObject()) {
            throw new ScriptOutputLimitException("Script output must not contain host objects");
        }
        if (value.canExecute()) {
            throw new ScriptOutputLimitException("Script output must not contain executable functions");
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        if (value.isNumber()) {
            if (value.fitsInInt()) {
                return value.asInt();
            }
            if (value.fitsInLong()) {
                return value.asLong();
            }
            if (value.fitsInBigInteger()) {
                BigInteger bigInt = value.asBigInteger();
                if (bigInt.bitLength() > MAX_OUTPUT_BIGINT_BITS) {
                    throw new ScriptOutputLimitException(
                            "Script output BigInteger exceeds max bit length of " + MAX_OUTPUT_BIGINT_BITS
                    );
                }
                return bigInt;
            }
            if (value.fitsInDouble()) {
                double d = value.asDouble();
                if (!Double.isFinite(d)) {
                    throw new InvalidScriptReturnException("Script output must not contain non-finite numbers: " + d);
                }
                return d;
            }
            throw new InvalidScriptReturnException("Unsupported numeric value in script output");
        }
        if (value.isString()) {
            String str = value.asString();
            if (str.length() > MAX_OUTPUT_STRING_LENGTH) {
                throw new ScriptOutputLimitException("Script output string exceeds max length of " + MAX_OUTPUT_STRING_LENGTH);
            }
            budget.consumeChars(str.length());
            return str;
        }
        if (value.hasArrayElements()) {
            long size = value.getArraySize();
            if (size < 0 || size > MAX_OUTPUT_ARRAY_SIZE) {
                throw new ScriptOutputLimitException("Script output array size " + size + " exceeds limit " + MAX_OUTPUT_ARRAY_SIZE);
            }
            if (!budget.enterContainer(value)) {
                throw new ScriptOutputLimitException("Cyclic reference detected in script output array");
            }
            try {
                List<Object> list = new ArrayList<>((int) Math.min(size, 256L));
                for (long i = 0; i < size; i++) {
                    list.add(toJavaValue(value.getArrayElement(i), depth + 1, budget));
                }
                return list;
            } finally {
                budget.exitContainer(value);
            }
        }
        if (value.hasMembers()) {
            if (!budget.enterContainer(value)) {
                throw new ScriptOutputLimitException("Cyclic reference detected in script output object");
            }
            try {
                Map<String, Object> map = new LinkedHashMap<>();
                for (String key : value.getMemberKeys()) {
                    budget.consumeChars(key.length());
                    map.put(key, toJavaValue(value.getMember(key), depth + 1, budget));
                }
                return map;
            } finally {
                budget.exitContainer(value);
            }
        }
        throw new InvalidScriptReturnException("Unsupported value type in script output");
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static long elapsedNanos(long startNanos) {
        return Math.max(0L, System.nanoTime() - startNanos);
    }

    private static final class ConversionBudget {
        private int totalNodes;
        private long totalChars;
        private final Set<Value> activeContainers = new HashSet<>();

        void consumeNode() {
            if (++totalNodes > MAX_OUTPUT_TOTAL_NODES) {
                throw new ScriptOutputLimitException("Script output exceeds max total nodes of " + MAX_OUTPUT_TOTAL_NODES);
            }
        }

        void consumeChars(int len) {
            if (len < 0) {
                throw new IllegalArgumentException("char length must be >= 0");
            }
            totalChars += len;
            if (totalChars > MAX_OUTPUT_TOTAL_CHARS) {
                throw new ScriptOutputLimitException("Script output exceeds max total chars of " + MAX_OUTPUT_TOTAL_CHARS);
            }
        }

        boolean enterContainer(Value container) {
            return activeContainers.add(container);
        }

        void exitContainer(Value container) {
            activeContainers.remove(container);
        }
    }

    private static final class ScriptOutputLimitException extends RuntimeException {
        ScriptOutputLimitException(String message) {
            super(message);
        }
    }

    private static final class InvalidScriptReturnException extends RuntimeException {
        InvalidScriptReturnException(String message) {
            super(message);
        }
    }
}
