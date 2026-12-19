package io.webvisitor.fetcher.traversal.navigator;

import io.webvisitor.traversal.command.TraversalCommand;
import io.webvisitor.traversal.condition.ConditionContext;
import io.webvisitor.traversal.guard.VertexCandidate;
import io.webvisitor.traversal.guard.VisitDecision;
import io.webvisitor.traversal.model.SpecParsers;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.OutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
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
 * Zero-Trust GraalJS sandbox runner for Stage 1.5 {@code navigate(ctx, tools)}, {@code CUSTOM_JS}
 * {@code VisitGuard} comparators (with single-{@link Context} batch reuse), and {@code CUSTOM_JS}
 * {@code TerminalRule} predicates. Lazily initializes the shared {@link Engine} only on first JS use.
 */
@Component
public class GraalJsNavigatorRunner {

    public static final int MAX_COMMANDS_PER_CALL = 256;
    private static final int MAX_SOURCE_CACHE_SIZE = 500;
    private static final int MAX_DEPTH = 16;
    private static final int MAX_ARRAY_SIZE = 2_000;
    private static final int MAX_TOTAL_NODES = 10_000;
    private static final int MAX_STRING_LEN = 65_536;
    private static final int MAX_TOTAL_CHARS = 512 * 1024;
    private static final String HELPERS_JS =
            "(function() {" +
                    "  var _freeze = Object.freeze;" +
                    "  var _getOwn = Object.getOwnPropertyNames;" +
                    "  function _deepFreeze(o) {" +
                    "    if (o === null || typeof o !== 'object' || Object.isFrozen(o)) return o;" +
                    "    _freeze(o);" +
                    "    var ks = _getOwn(o);" +
                    "    for (var i = 0; i < ks.length; i++) { _deepFreeze(o[ks[i]]); }" +
                    "    return o;" +
                    "  }" +
                    "  return { newObj: function() { return Object.create(null); }, newArr: function() { return []; }, freeze: _deepFreeze };" +
                    "})()";
    private static final Source HELPERS_SOURCE = Source.newBuilder("js", HELPERS_JS, "wv-helpers.js").buildLiteral();

    private static final HostAccess EXPLICIT_ACCESS = HostAccess.newBuilder(HostAccess.EXPLICIT)
            .allowMapAccess(true)
            .allowListAccess(true)
            .build();

    private final long navigatorStatementLimit;
    private final long guardStatementLimit;
    private final long timeoutMs;

    private volatile Engine engine;
    private final ReentrantLock engineLock = new ReentrantLock();
    private final ReentrantLock sourceCacheLock = new ReentrantLock();
    private final Map<String, Source> sourceCache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Source> eldest) {
            return size() > MAX_SOURCE_CACHE_SIZE;
        }
    };
    private volatile ScheduledExecutorService timeoutScheduler;
    private volatile ExecutorService cancelExecutor;

    @Autowired
    public GraalJsNavigatorRunner(
            @org.springframework.beans.factory.annotation.Value("${fetcher.vm.navigator-statement-limit:50000}") long navigatorStatementLimit,
            @org.springframework.beans.factory.annotation.Value("${fetcher.vm.guard-statement-limit:10000}") long guardStatementLimit,
            @org.springframework.beans.factory.annotation.Value("${fetcher.vm.timeout-ms:500}") long timeoutMs
    ) {
        if (navigatorStatementLimit <= 0 || guardStatementLimit <= 0 || timeoutMs <= 0) {
            throw new IllegalArgumentException("GraalJS navigator VM limits must be > 0");
        }
        this.navigatorStatementLimit = navigatorStatementLimit;
        this.guardStatementLimit = guardStatementLimit;
        this.timeoutMs = timeoutMs;
    }

    public GraalJsNavigatorRunner() {
        this(50_000L, 10_000L, 500L);
    }

    public boolean isEngineInitialized() {
        return engine != null;
    }

    public NavigatorResult navigate(String scriptBody, Map<String, Object> ctxData) {
        SpecParsers.requireScriptBody(scriptBody, "navigator.script_body");
        Engine eng = ensureEngine();
        AtomicBoolean completed = new AtomicBoolean(false);
        AtomicBoolean timedOut = new AtomicBoolean(false);
        NavigatorToolsBridge tools = new NavigatorToolsBridge();

        try (Context context = newSandboxedContext(eng, navigatorStatementLimit)) {
            ScheduledFuture<?> watchdog = scheduleWatchdog(context, completed, timedOut);
            try {
                Value helpers = context.eval(HELPERS_SOURCE);
                Value frozenCtx = buildFrozenJsObject(context, helpers, ctxData);
                context.eval(compiledSource("nav", scriptBody));
                Value fn = context.getBindings("js").getMember("navigate");
                if (fn == null || !fn.canExecute()) {
                    return NavigatorResult.error("invalid_script", "Navigator script must define function navigate(ctx, tools)");
                }
                fn.execute(frozenCtx, tools);
                return NavigatorResult.ok(tools.commands());
            } finally {
                completed.set(true);
                watchdog.cancel(false);
            }
        } catch (PolyglotException ex) {
            if (timedOut.get() || ex.isCancelled()) {
                return NavigatorResult.error("timeout", "Navigator script timed out");
            }
            if (ex.isResourceExhausted()) {
                return NavigatorResult.error("statement_limit", ex.getMessage());
            }
            return NavigatorResult.error("js_exception", ex.getMessage());
        } catch (Exception ex) {
            if (timedOut.get()) {
                return NavigatorResult.error("timeout", "Navigator script timed out");
            }
            return NavigatorResult.error("js_exception", ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
        }
    }

    public VisitDecision evaluateGuard(String scriptBody, VertexCandidate candidate) {
        List<VisitDecision> decisions = evaluateGuardBatch(scriptBody, List.of(candidate));
        return decisions.isEmpty() ? VisitDecision.visit() : decisions.get(0);
    }

    public List<VisitDecision> evaluateGuardBatch(String scriptBody, List<VertexCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        SpecParsers.requireScriptBody(scriptBody, "guard.script_body");
        Engine eng = ensureEngine();
        AtomicBoolean completed = new AtomicBoolean(false);
        AtomicBoolean timedOut = new AtomicBoolean(false);
        List<VisitDecision> results = new ArrayList<>(candidates.size());

        try (Context context = newSandboxedContext(eng, guardStatementLimit * Math.min(candidates.size(), 64))) {
            ScheduledFuture<?> watchdog = scheduleWatchdog(context, completed, timedOut);
            try {
                Value helpers = context.eval(HELPERS_SOURCE);
                context.eval(compiledSource("guard", scriptBody));
                Value fn = context.getBindings("js").getMember("shouldVisit");
                if (fn == null || !fn.canExecute()) {
                    return fillDecision(candidates.size(),
                            VisitDecision.abortRun(VisitDecision.ReasonCode.GUARD_ERROR,
                                    "Guard script must define function shouldVisit(candidate)"));
                }
                for (VertexCandidate candidate : candidates) {
                    Value frozenCandidate = buildFrozenJsObject(context, helpers, candidateToMap(candidate));
                    Value res = fn.execute(frozenCandidate);
                    results.add(parseGuardDecision(res));
                }
                return results;
            } finally {
                completed.set(true);
                watchdog.cancel(false);
            }
        } catch (PolyglotException ex) {
            String msg = timedOut.get() || ex.isCancelled()
                    ? "Guard script timed out"
                    : (ex.isResourceExhausted() ? "Guard statement limit exceeded" : ex.getMessage());
            return fillDecision(candidates.size(), VisitDecision.skip(VisitDecision.ReasonCode.CUSTOM_JS, msg != null ? msg : "JS error"));
        } catch (Exception ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            return fillDecision(candidates.size(), VisitDecision.skip(VisitDecision.ReasonCode.CUSTOM_JS, msg));
        }
    }

    public boolean evaluateTerminal(String scriptBody, ConditionContext conditionContext) {
        SpecParsers.requireScriptBody(scriptBody, "terminal_rule.script_body");
        Engine eng = ensureEngine();
        AtomicBoolean completed = new AtomicBoolean(false);
        AtomicBoolean timedOut = new AtomicBoolean(false);
        try (Context context = newSandboxedContext(eng, guardStatementLimit)) {
            ScheduledFuture<?> watchdog = scheduleWatchdog(context, completed, timedOut);
            try {
                Value helpers = context.eval(HELPERS_SOURCE);
                Map<String, Object> ctxMap = new LinkedHashMap<>();
                ctxMap.put("transition", conditionContext.transition());
                ctxMap.put("frame", conditionContext.frame());
                ctxMap.put("shared", conditionContext.shared());
                ctxMap.put("meta", conditionContext.meta());
                Value frozenCtx = buildFrozenJsObject(context, helpers, ctxMap);
                context.eval(compiledSource("terminal", scriptBody));
                Value fn = context.getBindings("js").getMember("isTerminal");
                if (fn == null || !fn.canExecute()) {
                    return false;
                }
                Value res = fn.execute(frozenCtx);
                return res != null && res.isBoolean() && res.asBoolean();
            } finally {
                completed.set(true);
                watchdog.cancel(false);
            }
        } catch (Exception ex) {
            return false;
        }
    }

    @PreDestroy
    public void shutdown() {
        engineLock.lock();
        try {
            if (timeoutScheduler != null) {
                timeoutScheduler.shutdownNow();
                timeoutScheduler = null;
            }
            if (cancelExecutor != null) {
                cancelExecutor.shutdownNow();
                cancelExecutor = null;
            }
            if (engine != null) {
                engine.close();
                engine = null;
            }
        } finally {
            engineLock.unlock();
        }
    }

    private Engine ensureEngine() {
        Engine existing = this.engine;
        if (existing != null) {
            return existing;
        }
        engineLock.lock();
        try {
            if (this.engine == null) {
                this.timeoutScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "fetcher-graaljs-watchdog");
                    t.setDaemon(true);
                    return t;
                });
                this.cancelExecutor = Executors.newVirtualThreadPerTaskExecutor();
                this.engine = Engine.newBuilder("js")
                        .option("engine.WarnInterpreterOnly", "false")
                        .build();
                try (Context warmup = newSandboxedContext(this.engine, 10_000L)) {
                    Value helpers = warmup.eval(HELPERS_SOURCE);
                    helpers.getMember("freeze").execute(helpers.getMember("newObj").execute());
                }
            }
            return this.engine;
        } finally {
            engineLock.unlock();
        }
    }

    private Context newSandboxedContext(Engine eng, long statementLimit) {
        ResourceLimits limits = ResourceLimits.newBuilder()
                .statementLimit(statementLimit, null)
                .build();
        return Context.newBuilder("js")
                .engine(eng)
                .out(OutputStream.nullOutputStream())
                .err(OutputStream.nullOutputStream())
                .allowAllAccess(false)
                .allowHostAccess(EXPLICIT_ACCESS)
                .allowHostClassLookup(className -> false)
                .allowIO(IOAccess.NONE)
                .allowCreateThread(false)
                .allowNativeAccess(false)
                .allowEnvironmentAccess(EnvironmentAccess.NONE)
                .resourceLimits(limits)
                .build();
    }

    private ScheduledFuture<?> scheduleWatchdog(Context context, AtomicBoolean completed, AtomicBoolean timedOut) {
        long ms = Math.max(timeoutMs, 10L);
        return timeoutScheduler.schedule(() -> {
            if (completed.compareAndSet(false, true)) {
                timedOut.set(true);
                try {
                    cancelExecutor.execute(() -> {
                        try {
                            context.close(true);
                        } catch (Exception ignored) {
                            // best-effort cancel
                        }
                    });
                } catch (RejectedExecutionException ignored) {
                    // shutting down
                }
            }
        }, ms, TimeUnit.MILLISECONDS);
    }

    private Source compiledSource(String prefix, String scriptBody) {
        String key = prefix + ":" + sha256Hex(scriptBody);
        sourceCacheLock.lock();
        try {
            Source existing = sourceCache.get(key);
            if (existing != null) {
                return existing;
            }
            Source compiled = Source.newBuilder("js", scriptBody, prefix + ".js").buildLiteral();
            sourceCache.put(key, compiled);
            return compiled;
        } finally {
            sourceCacheLock.unlock();
        }
    }

    private static Value buildFrozenJsObject(Context context, Value helpers, Object javaValue) {
        Value newObj = helpers.getMember("newObj");
        Value newArr = helpers.getMember("newArr");
        Value freeze = helpers.getMember("freeze");
        Value jsObj = toJsValue(context, newObj, newArr, javaValue);
        return freeze.execute(jsObj);
    }

    private static Value toJsValue(Context context, Value newObj, Value newArr, Object val) {
        if (val == null || val instanceof Boolean || val instanceof Number || val instanceof String) {
            return context.asValue(val);
        }
        if (val instanceof Map<?, ?> map) {
            Value jsMap = newObj.execute();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                jsMap.putMember(String.valueOf(entry.getKey()), toJsValue(context, newObj, newArr, entry.getValue()));
            }
            return jsMap;
        }
        if (val instanceof Iterable<?> list) {
            Value jsArr = newArr.execute();
            long idx = 0;
            for (Object item : list) {
                jsArr.setArrayElement(idx++, toJsValue(context, newObj, newArr, item));
            }
            return jsArr;
        }
        return context.asValue(String.valueOf(val));
    }

    private static Map<String, Object> candidateToMap(VertexCandidate c) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("targetId", c.targetId());
        map.put("runId", c.runId());
        map.put("nodeId", c.nodeId());
        map.put("parentNodeId", c.parentNodeId());
        map.put("depth", c.depth());
        map.put("method", c.method());
        map.put("resolvedUri", uriToPlainMap(c.resolvedUri()));
        map.put("headers", c.headers());
        map.put("frameContext", c.frameContext());
        map.put("sharedContext", c.sharedContext());
        map.put("parentTransitionData", c.parentTransitionData());
        if (c.responseMeta() != null) {
            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("httpStatus", c.responseMeta().httpStatus());
            rm.put("contentType", c.responseMeta().contentType());
            rm.put("contentLength", c.responseMeta().contentLength());
            rm.put("redirectedFromUri", c.responseMeta().redirectedFromUri() != null ? c.responseMeta().redirectedFromUri().toString() : "");
            map.put("responseMeta", rm);
        }
        return map;
    }

    private static Map<String, Object> uriToPlainMap(URI uri) {
        Map<String, Object> u = new LinkedHashMap<>();
        if (uri == null) {
            u.put("raw", "");
            u.put("scheme", "");
            u.put("host", "");
            u.put("port", -1);
            u.put("path", "");
            u.put("extension", "");
            u.put("query", "");
            u.put("queryParams", Map.of());
            return u;
        }
        String path = uri.getRawPath() != null ? uri.getRawPath() : "/";
        int dot = path.lastIndexOf('.');
        int slash = path.lastIndexOf('/');
        String ext = (dot > slash && dot < path.length() - 1) ? path.substring(dot) : "";
        // Per spec: query is ALWAYS "" when absent (never null)
        String rawQuery = uri.getRawQuery() != null ? uri.getRawQuery() : "";
        Map<String, String> params = new LinkedHashMap<>();
        if (!rawQuery.isEmpty()) {
            for (String token : rawQuery.split("&")) {
                if (token.isEmpty()) continue;
                int eq = token.indexOf('=');
                String k = URLDecoder.decode(eq >= 0 ? token.substring(0, eq) : token, StandardCharsets.UTF_8);
                String v = eq >= 0 ? URLDecoder.decode(token.substring(eq + 1), StandardCharsets.UTF_8) : "";
                params.put(k, v);
            }
        }
        u.put("raw", uri.toString());
        u.put("scheme", uri.getScheme() != null ? uri.getScheme() : "");
        u.put("host", uri.getHost() != null ? uri.getHost() : "");
        u.put("port", uri.getPort());
        u.put("path", path);
        u.put("extension", ext);
        u.put("query", rawQuery);
        u.put("queryParams", params);
        return u;
    }

    private static VisitDecision parseGuardDecision(Value res) {
        if (res == null || res.isNull()) {
            return VisitDecision.skip(VisitDecision.ReasonCode.CUSTOM_JS, "Guard returned null");
        }
        if (res.isBoolean()) {
            return res.asBoolean()
                    ? VisitDecision.visit()
                    : VisitDecision.skip(VisitDecision.ReasonCode.CUSTOM_JS, "Guard returned false");
        }
        if (res.hasMembers() && res.hasMember("action")) {
            Value actionVal = res.getMember("action");
            if (actionVal == null || !actionVal.isString()) {
                return VisitDecision.skip(VisitDecision.ReasonCode.CUSTOM_JS, "Guard action must be a string");
            }
            String action = actionVal.asString();
            String reason = "Custom JS guard decision";
            if (res.hasMember("reason") && res.getMember("reason") != null && res.getMember("reason").isString()) {
                reason = res.getMember("reason").asString();
            }
            if ("VISIT".equalsIgnoreCase(action)) return VisitDecision.visit();
            if ("ABORT_RUN".equalsIgnoreCase(action)) return VisitDecision.abortRun(VisitDecision.ReasonCode.CUSTOM_JS, reason);
            return VisitDecision.skip(VisitDecision.ReasonCode.CUSTOM_JS, reason);
        }
        return VisitDecision.skip(VisitDecision.ReasonCode.CUSTOM_JS, "Invalid guard return value");
    }

    private static List<VisitDecision> fillDecision(int size, VisitDecision d) {
        return Collections.nCopies(size, d);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public record NavigatorResult(boolean success, List<TraversalCommand> commands, String errorReason, String errorMessage) {
        public static NavigatorResult ok(List<TraversalCommand> commands) {
            return new NavigatorResult(true, commands, null, null);
        }

        public static NavigatorResult error(String reason, String message) {
            return new NavigatorResult(false, List.of(), reason, message);
        }
    }

    /**
     * Explicit read-only JS-facing command collector for {@code tools.*}, enforcing {@link ConversionBudget}
     * and hard {@link #MAX_COMMANDS_PER_CALL} limit.
     */
    public static final class NavigatorToolsBridge {

        private final List<TraversalCommand> commands = new ArrayList<>();
        private final ConversionBudget budget = new ConversionBudget();

        List<TraversalCommand> commands() {
            return List.copyOf(commands);
        }

        private void addCommand(TraversalCommand cmd) {
            if (commands.size() >= MAX_COMMANDS_PER_CALL) {
                throw new IllegalStateException("Navigator exceeded max commands limit of " + MAX_COMMANDS_PER_CALL);
            }
            commands.add(cmd);
        }

        @HostAccess.Export
        public void enqueue(String nodeId) {
            enqueue(nodeId, null, null);
        }

        @HostAccess.Export
        public void enqueue(String nodeId, Value framePatch) {
            enqueue(nodeId, framePatch, null);
        }

        @HostAccess.Export
        @SuppressWarnings("unchecked")
        public void enqueue(String nodeId, Value framePatch, Value options) {
            Map<String, Object> patch = toNullableMap(framePatch);
            Map<String, Object> opts = toNullableMap(options);
            Double priority = opts.get("priority") instanceof Number n ? n.doubleValue() : null;
            boolean allowRevisit = Boolean.TRUE.equals(opts.get("allowRevisit"));
            addCommand(new TraversalCommand.EnqueueCommand(nodeId, patch, priority, allowRevisit));
        }

        @HostAccess.Export
        public void fanOut(String nodeId, Value items, String itemVar) {
            fanOut(nodeId, items, itemVar, null);
        }

        @HostAccess.Export
        @SuppressWarnings("unchecked")
        public void fanOut(String nodeId, Value items, String itemVar, Value options) {
            Object converted = toJava(items, 0);
            List<Object> list = converted instanceof List<?> l ? (List<Object>) l : List.of();
            Map<String, Object> opts = toNullableMap(options);
            Integer limit = opts.get("limit") instanceof Number n ? n.intValue() : null;
            Double priority = opts.get("priority") instanceof Number n ? n.doubleValue() : null;
            boolean allowRevisit = Boolean.TRUE.equals(opts.get("allowRevisit"));
            addCommand(new TraversalCommand.FanOutCommand(nodeId, list, itemVar, limit, priority, allowRevisit));
        }

        @HostAccess.Export
        public void paginate(String nodeId, Value framePatch, int maxPages) {
            paginate(nodeId, framePatch, maxPages, null);
        }

        @HostAccess.Export
        public void paginate(String nodeId, Value framePatch, int maxPages, Value options) {
            Map<String, Object> patch = toNullableMap(framePatch);
            Map<String, Object> opts = toNullableMap(options);
            Double priority = opts.get("priority") instanceof Number n ? n.doubleValue() : null;
            boolean allowRevisit = Boolean.TRUE.equals(opts.get("allowRevisit"));
            addCommand(new TraversalCommand.PaginateCommand(nodeId, patch, maxPages, priority, allowRevisit));
        }

        @HostAccess.Export
        public void setShared(String key, Value value) {
            addCommand(new TraversalCommand.SetSharedCommand(key, toJava(value, 0)));
        }

        @HostAccess.Export
        public void markTerminal() {
            markTerminal("MARKED_TERMINAL");
        }

        @HostAccess.Export
        public void markTerminal(String reason) {
            addCommand(new TraversalCommand.MarkTerminalCommand(reason));
        }

        @HostAccess.Export
        public void pruneSubtree() {
            pruneSubtree("PRUNED_SUBTREE");
        }

        @HostAccess.Export
        public void pruneSubtree(String reason) {
            addCommand(new TraversalCommand.PruneSubtreeCommand(reason));
        }

        @HostAccess.Export
        public void pruneFrontier(Value filter) {
            Map<String, Object> map = toNullableMap(filter);
            boolean siblingsOnly = Boolean.TRUE.equals(map.get("siblingsOnly"));
            String nodeId = map.get("nodeId") instanceof String s && !s.isBlank() ? s : null;
            Integer minDepth = map.get("minDepth") instanceof Number n ? n.intValue() : null;
            String reason = map.get("reason") instanceof String s ? s : null;
            addCommand(new TraversalCommand.PruneFrontierCommand(siblingsOnly, nodeId, minDepth, reason));
        }

        @HostAccess.Export
        public void completeRun() {
            completeRun("NAVIGATOR_COMPLETE");
        }

        @HostAccess.Export
        public void completeRun(String reason) {
            addCommand(new TraversalCommand.CompleteRunCommand(reason));
        }

        @HostAccess.Export
        public void abortRun(String reason) {
            addCommand(new TraversalCommand.AbortRunCommand(reason));
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> toNullableMap(Value value) {
            if (value == null || value.isNull()) {
                return Map.of();
            }
            Object converted = toJava(value, 0);
            if (converted instanceof Map<?, ?> m) {
                return (Map<String, Object>) m;
            }
            throw new IllegalArgumentException("Expected plain JS object");
        }

        private Object toJava(Value value, int depth) {
            budget.consumeNode();
            if (value == null || value.isNull()) return null;
            if (depth > MAX_DEPTH) throw new IllegalStateException("Exceeded max nesting depth " + MAX_DEPTH);
            if (value.isHostObject() || value.canExecute()) {
                throw new IllegalArgumentException("Host objects and functions are forbidden in tools.* arguments");
            }
            if (value.isBoolean()) return value.asBoolean();
            if (value.isNumber()) {
                if (value.fitsInInt()) return value.asInt();
                if (value.fitsInLong()) return value.asLong();
                double d = value.asDouble();
                if (!Double.isFinite(d)) throw new IllegalArgumentException("Non-finite number forbidden in tools.*");
                return d;
            }
            if (value.isString()) {
                String s = value.asString();
                if (s.length() > MAX_STRING_LEN) throw new IllegalStateException("String exceeds max length " + MAX_STRING_LEN);
                budget.consumeChars(s.length());
                return s;
            }
            if (value.hasArrayElements()) {
                long size = value.getArraySize();
                if (size > MAX_ARRAY_SIZE) throw new IllegalStateException("Array exceeds max size " + MAX_ARRAY_SIZE);
                if (!budget.enter(value)) throw new IllegalStateException("Cyclic reference in tools.* array");
                try {
                    List<Object> list = new ArrayList<>((int) Math.min(size, 64));
                    for (long i = 0; i < size; i++) {
                        list.add(toJava(value.getArrayElement(i), depth + 1));
                    }
                    return list;
                } finally {
                    budget.exit(value);
                }
            }
            if (value.hasMembers()) {
                if (!budget.enter(value)) throw new IllegalStateException("Cyclic reference in tools.* object");
                try {
                    Map<String, Object> map = new LinkedHashMap<>();
                    for (String k : value.getMemberKeys()) {
                        budget.consumeChars(k.length());
                        map.put(k, toJava(value.getMember(k), depth + 1));
                    }
                    return map;
                } finally {
                    budget.exit(value);
                }
            }
            throw new IllegalArgumentException("Unsupported JS value type in tools.*");
        }
    }

    private static final class ConversionBudget {
        private int nodes;
        private long chars;
        private final Set<Value> active = new HashSet<>();

        void consumeNode() {
            if (++nodes > MAX_TOTAL_NODES) {
                throw new IllegalStateException("tools.* payload exceeds max nodes " + MAX_TOTAL_NODES);
            }
        }

        void consumeChars(int len) {
            chars += len;
            if (chars > MAX_TOTAL_CHARS) {
                throw new IllegalStateException("tools.* payload exceeds max chars " + MAX_TOTAL_CHARS);
            }
        }

        boolean enter(Value v) {
            return active.add(v);
        }

        void exit(Value v) {
            active.remove(v);
        }
    }
}
