package io.webvisitor.mocktarget.state;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe in-memory fault injection and mock state for {@code mock-target-server}.
 */
@Component
public class FaultState {

    private static final long MAX_DELAY_MS = 10_000L;
    private static final Snapshot DEFAULT_SNAPSHOT = new Snapshot(
            "v1",
            null,
            null,
            0L,
            false,
            1,
            true,
            5
    );

    private final AtomicReference<Snapshot> current = new AtomicReference<>(DEFAULT_SNAPSHOT);

    public Snapshot snapshot() {
        return current.get();
    }

    public Snapshot applyFault(FaultUpdateRequest request) {
        if (request == null) {
            return current.get();
        }
        return current.updateAndGet(prev -> merge(prev, request));
    }

    public Snapshot reset() {
        current.set(DEFAULT_SNAPSHOT);
        return DEFAULT_SNAPSHOT;
    }

    private static Snapshot merge(Snapshot prev, FaultUpdateRequest req) {
        String layout = prev.layoutVersion();
        if (req.layoutVersion() != null) {
            if (!"v1".equals(req.layoutVersion()) && !"v2".equals(req.layoutVersion())) {
                throw new IllegalArgumentException("Unsupported layoutVersion: " + req.layoutVersion() + " (expected v1 or v2)");
            }
            layout = req.layoutVersion();
        }

        Integer status = prev.injectStatus();
        if (Boolean.TRUE.equals(req.clearInjectStatus())) {
            status = null;
        } else if (req.injectStatus() != null) {
            if (req.injectStatus() <= 0) {
                status = null;
            } else if (req.injectStatus() < 100 || req.injectStatus() > 599) {
                throw new IllegalArgumentException("Invalid HTTP status: " + req.injectStatus());
            } else {
                status = req.injectStatus();
            }
        }

        String pathPrefix = prev.faultPathPrefix();
        if (Boolean.TRUE.equals(req.clearFaultPathPrefix())) {
            pathPrefix = null;
        } else if (req.faultPathPrefix() != null) {
            pathPrefix = req.faultPathPrefix().isBlank() ? null : req.faultPathPrefix();
        }

        long delay = prev.delayMs();
        if (req.delayMs() != null) {
            delay = Math.max(0L, Math.min(MAX_DELAY_MS, req.delayMs()));
        }

        boolean captcha = req.captchaEnabled() != null ? req.captchaEnabled() : prev.captchaEnabled();
        int revision = Boolean.TRUE.equals(req.incrementNewsRevision())
                ? prev.newsRevision() + 1
                : prev.newsRevision();
        boolean vip = req.vipAvailable() != null ? req.vipAvailable() : prev.vipAvailable();
        int seats = req.seatsAvailable() != null ? Math.max(0, req.seatsAvailable()) : prev.seatsAvailable();

        return new Snapshot(layout, status, pathPrefix, delay, captcha, revision, vip, seats);
    }

    public record Snapshot(
            String layoutVersion,
            Integer injectStatus,
            String faultPathPrefix,
            long delayMs,
            boolean captchaEnabled,
            int newsRevision,
            boolean vipAvailable,
            int seatsAvailable
    ) {
        public boolean appliesToPath(String path) {
            return faultPathPrefix == null || faultPathPrefix.isBlank() || path.startsWith(faultPathPrefix);
        }
    }

    public record FaultUpdateRequest(
            String layoutVersion,
            Integer injectStatus,
            String faultPathPrefix,
            Long delayMs,
            Boolean captchaEnabled,
            Boolean incrementNewsRevision,
            Boolean vipAvailable,
            Integer seatsAvailable,
            Boolean clearInjectStatus,
            Boolean clearFaultPathPrefix
    ) {
    }
}
