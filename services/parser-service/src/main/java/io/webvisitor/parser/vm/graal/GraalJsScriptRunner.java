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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Isolated GraalJS script runner with reusable {@link Engine}, compiled {@link Source} cache,
 * {@link ResourceLimits}, and wall-clock timeout cancellation.
 */
@Component
public class GraalJsScriptRunner implements ScriptRunnerPort {

    private static final int MAX_SOURCE_CACHE_SIZE = 500;
    private static final HostAccess RESTRICTED_HOST_ACCESS = HostAccess.newBuilder(HostAccess.EXPLICIT)
            .allowMapAccess(true)
            .allowListAccess(true)
            .allowArrayAccess(true)
            .build();

    private final Engine engine;
    private final ConcurrentHashMap<String, Source> sourceCache = new ConcurrentHashMap<>();
    private final ScheduledExecutorService timeoutScheduler;
    private final long statementLimit;
    private final long timeoutMs;

    public GraalJsScriptRunner(
            @org.springframework.beans.factory.annotation.Value("${parser.vm.statement-limit:100000}") long statementLimit,
            @org.springframework.beans.factory.annotation.Value("${parser.vm.timeout-ms:100}") long timeoutMs
    ) {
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
        warmUpEngine();
    }

    private void warmUpEngine() {
        try (Context warmup = Context.newBuilder("js")
                .engine(engine)
                .allowAllAccess(false)
                .allowHostAccess(RESTRICTED_HOST_ACCESS)
                .allowHostClassLookup(className -> false)
                .allowIO(IOAccess.NONE)
                .allowCreateThread(false)
                .allowNativeAccess(false)
                .allowEnvironmentAccess(EnvironmentAccess.NONE)
                .build()) {
            warmup.eval("js", "1+1");
        }
        org.jsoup.Jsoup.parse("<html></html>");
    }

    @Override
    public ScriptExecutionResult execute(ScriptExecutionRequest request) {
        long startNanos = System.nanoTime();
        AtomicBoolean timedOut = new AtomicBoolean(false);
        ResourceLimits limits = ResourceLimits.newBuilder()
                .statementLimit(statementLimit, null)
                .build();

        try (Context context = Context.newBuilder("js")
                .engine(engine)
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
                timedOut.set(true);
                try {
                    context.close(true);
                } catch (Exception ignored) {
                    // Best-effort cancellation on timeout
                }
            }, timeoutMs, TimeUnit.MILLISECONDS);

            try {
                Source source = compiledSource(request);
                context.eval(source);

                Value parseFn = context.getBindings("js").getMember("parse");
                if (parseFn == null || !parseFn.canExecute()) {
                    return ScriptExecutionResult.error(
                            "invalid_return",
                            "Strategy script must define function parse(ctx)",
                            elapsedMs(startNanos)
                    );
                }

                Map<String, Object> ctx = buildContextMap(request);
                Value result = parseFn.execute(ctx);
                if (result == null || result.isNull() || !result.hasMembers()) {
                    return ScriptExecutionResult.error(
                            "invalid_return",
                            "parse(ctx) must return an object { payload, transition }",
                            elapsedMs(startNanos)
                    );
                }

                Object payload = result.hasMember("payload")
                        ? toJavaValue(result.getMember("payload"))
                        : null;
                Map<String, Object> transition = extractTransition(result);

                return ScriptExecutionResult.ok(payload, transition, elapsedMs(startNanos));
            } finally {
                watchdog.cancel(false);
            }
        } catch (PolyglotException ex) {
            long duration = elapsedMs(startNanos);
            if (timedOut.get() || ex.isCancelled()) {
                return ScriptExecutionResult.error("timeout", "Script execution timed out", duration);
            }
            if (ex.isResourceExhausted()) {
                return ScriptExecutionResult.error("statement_limit", ex.getMessage(), duration);
            }
            return ScriptExecutionResult.error("js_exception", ex.getMessage(), duration);
        } catch (Exception ex) {
            return ScriptExecutionResult.error("js_exception", ex.getMessage(), elapsedMs(startNanos));
        }
    }

    @PreDestroy
    public void shutdown() {
        timeoutScheduler.shutdownNow();
        engine.close();
    }

    private Source compiledSource(ScriptExecutionRequest request) {
        String cacheKey = request.targetId() + ":" + request.nodeId()
                + ":" + request.strategyVersion() + ":" + request.scriptBody().hashCode();
        Source existing = sourceCache.get(cacheKey);
        if (existing != null) {
            return existing;
        }
        if (sourceCache.size() >= MAX_SOURCE_CACHE_SIZE) {
            sourceCache.clear();
        }
        return sourceCache.computeIfAbsent(cacheKey, ignored ->
                Source.newBuilder("js", request.scriptBody(), request.nodeId() + ".js").buildLiteral()
        );
    }

    int cachedSourceCount() {
        return sourceCache.size();
    }

    private static Map<String, Object> buildContextMap(ScriptExecutionRequest request) {
        String raw = request.rawContent() != null ? request.rawContent() : "";
        boolean isHtml = request.contentType() != null
                && request.contentType().toLowerCase(Locale.ROOT).contains("html");
        HtmlHelper htmlHelper = new HtmlHelper(isHtml ? raw : "");

        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("raw", raw);
        ctx.put("contentType", request.contentType() != null ? request.contentType() : "");
        ctx.put("url", request.url() != null ? request.url() : "");
        ctx.put("httpStatus", request.httpStatus());
        ctx.put("html", htmlHelper);
        return Map.copyOf(ctx);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractTransition(Value result) {
        if (!result.hasMember("transition")) {
            return Map.of();
        }
        Value transitionVal = result.getMember("transition");
        if (transitionVal == null || transitionVal.isNull()) {
            return Map.of();
        }
        Object converted = toJavaValue(transitionVal);
        if (converted instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return Map.of();
    }

    private static Object toJavaValue(Value value) {
        if (value == null || value.isNull()) {
            return null;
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
            return value.asDouble();
        }
        if (value.isString()) {
            return value.asString();
        }
        if (value.hasArrayElements()) {
            long size = value.getArraySize();
            List<Object> list = new ArrayList<>((int) Math.min(size, Integer.MAX_VALUE));
            for (long i = 0; i < size; i++) {
                list.add(toJavaValue(value.getArrayElement(i)));
            }
            return list;
        }
        if (value.hasMembers()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (String key : value.getMemberKeys()) {
                map.put(key, toJavaValue(value.getMember(key)));
            }
            return map;
        }
        return value.toString();
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
