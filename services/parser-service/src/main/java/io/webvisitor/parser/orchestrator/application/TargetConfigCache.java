package io.webvisitor.parser.orchestrator.application;

import io.webvisitor.parser.orchestrator.domain.ControlPlaneClientPort;
import io.webvisitor.parser.orchestrator.domain.ControlPlaneUnavailableException;
import io.webvisitor.parser.validator.domain.TargetPolicyConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;

@Component
public class TargetConfigCache {

    private static final Logger log = LoggerFactory.getLogger(TargetConfigCache.class);
    private static final long DEFAULT_TTL_MILLIS = 60_000L;
    private static final long DEFAULT_STALE_RETRY_BACKOFF_MILLIS = 5_000L;

    private final ControlPlaneClientPort controlPlaneClient;
    private final long ttlMillis;
    private final long staleRetryBackoffMillis;
    private final Clock clock;
    private final ConcurrentHashMap<String, CachedEntry> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<CachedEntry>> inFlight = new ConcurrentHashMap<>();

    @Autowired
    public TargetConfigCache(
            ControlPlaneClientPort controlPlaneClient,
            @Value("${parser.target-config-cache.ttl-seconds:60}") long ttlSeconds,
            @Value("${parser.target-config-cache.stale-retry-backoff-seconds:5}") long staleRetryBackoffSeconds
    ) {
        this(controlPlaneClient, ttlSeconds * 1_000L, staleRetryBackoffSeconds * 1_000L, Clock.systemUTC());
    }

    public TargetConfigCache(ControlPlaneClientPort controlPlaneClient) {
        this(controlPlaneClient, DEFAULT_TTL_MILLIS, DEFAULT_STALE_RETRY_BACKOFF_MILLIS, Clock.systemUTC());
    }

    TargetConfigCache(ControlPlaneClientPort controlPlaneClient, long ttlMillis, Clock clock) {
        this(controlPlaneClient, ttlMillis, DEFAULT_STALE_RETRY_BACKOFF_MILLIS, clock);
    }

    TargetConfigCache(
            ControlPlaneClientPort controlPlaneClient,
            long ttlMillis,
            long staleRetryBackoffMillis,
            Clock clock
    ) {
        if (ttlMillis <= 0) {
            throw new IllegalArgumentException("target-config-cache TTL must be > 0 ms, got: " + ttlMillis);
        }
        if (staleRetryBackoffMillis <= 0) {
            throw new IllegalArgumentException(
                    "target-config-cache staleRetryBackoffMillis must be > 0 ms, got: " + staleRetryBackoffMillis
            );
        }
        this.controlPlaneClient = Objects.requireNonNull(controlPlaneClient, "controlPlaneClient must not be null");
        this.ttlMillis = ttlMillis;
        this.staleRetryBackoffMillis = staleRetryBackoffMillis;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public TargetPolicyConfig getOrLoad(String targetId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalArgumentException("targetId must not be null or blank");
        }
        long now = clock.millis();
        CachedEntry existing = cache.get(targetId);
        if (existing != null && now < existing.expiresAtMillis()) {
            return existing.config();
        }

        CompletableFuture<CachedEntry> created = new CompletableFuture<>();
        CompletableFuture<CachedEntry> existingFlight = inFlight.putIfAbsent(targetId, created);
        if (existingFlight != null) {
            return awaitInFlight(existingFlight).config();
        }

        try {
            long checkNow = clock.millis();
            CachedEntry current = cache.get(targetId);
            if (current != null && checkNow < current.expiresAtMillis()) {
                created.complete(current);
                return current.config();
            }

            CachedEntry refreshed;
            try {
                TargetPolicyConfig loaded = controlPlaneClient.fetchTargetConfig(targetId)
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Target configuration not found in control-plane for target: " + targetId
                        ));
                refreshed = new CachedEntry(loaded, clock.millis() + ttlMillis);
                if (inFlight.get(targetId) == created) {
                    cache.put(targetId, refreshed);
                }
            } catch (ControlPlaneUnavailableException ex) {
                CachedEntry stale = cache.get(targetId);
                if (stale != null) {
                    long backoffMs = Math.min(staleRetryBackoffMillis, ttlMillis);
                    refreshed = new CachedEntry(stale.config(), clock.millis() + backoffMs);
                    if (inFlight.get(targetId) == created) {
                        cache.put(targetId, refreshed);
                    }
                    log.warn("Control plane unavailable while refreshing target '{}'; serving stale cached config for {} ms: {}",
                            targetId, backoffMs, ex.getMessage());
                } else {
                    throw ex;
                }
            }
            created.complete(refreshed);
            return refreshed.config();
        } catch (Throwable t) {
            created.completeExceptionally(t);
            if (t instanceof RuntimeException re) {
                throw re;
            }
            if (t instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(t);
        } finally {
            inFlight.remove(targetId, created);
        }
    }

    public void put(TargetPolicyConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("config must not be null");
        }
        inFlight.remove(config.targetId());
        cache.put(config.targetId(), new CachedEntry(config, clock.millis() + ttlMillis));
    }

    public void evict(String targetId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalArgumentException("targetId must not be null or blank");
        }
        inFlight.remove(targetId);
        cache.remove(targetId);
    }

    private static CachedEntry awaitInFlight(CompletableFuture<CachedEntry> future) {
        try {
            return future.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ControlPlaneUnavailableException("Interrupted while waiting for target config load", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(cause);
        }
    }

    private record CachedEntry(TargetPolicyConfig config, long expiresAtMillis) {
    }
}
