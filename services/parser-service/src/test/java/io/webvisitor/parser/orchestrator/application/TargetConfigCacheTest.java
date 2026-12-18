package io.webvisitor.parser.orchestrator.application;

import io.webvisitor.contracts.enums.EmitMode;
import io.webvisitor.contracts.enums.ValidationMode;
import io.webvisitor.parser.orchestrator.domain.ControlPlaneClientPort;
import io.webvisitor.parser.orchestrator.domain.ControlPlaneUnavailableException;
import io.webvisitor.parser.validator.domain.TargetPolicyConfig;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TargetConfigCacheTest {

    @Test
    void failsClosedWhenColdAndControlPlaneUnavailableAndRefreshesAfterTtl() {
        ControlPlaneClientPort cpClient = mock(ControlPlaneClientPort.class);
        AtomicLong nowMs = new AtomicLong(1_000L);
        Clock mutableClock = mutableClock(nowMs);

        TargetConfigCache cache = new TargetConfigCache(cpClient, 5_000L, 1_000L, mutableClock);

        // Cold miss + outage -> must throw (NOT fail-open to ASYNC defaults)
        doThrow(new ControlPlaneUnavailableException("503")).when(cpClient).fetchTargetConfig("t1");
        assertThrows(ControlPlaneUnavailableException.class, () -> cache.getOrLoad("t1"));

        // Control plane recovers -> caches SYNC policy
        TargetPolicyConfig syncV1 = new TargetPolicyConfig("t1", "p1", ValidationMode.SYNC, EmitMode.SINGLE, Map.of("type", "object"));
        doReturn(Optional.of(syncV1)).when(cpClient).fetchTargetConfig("t1");
        assertEquals(syncV1, cache.getOrLoad("t1"));
        assertEquals(syncV1, cache.getOrLoad("t1"));
        verify(cpClient, times(2)).fetchTargetConfig("t1");

        // Advance past TTL while Control Plane is down again -> serves stale cached SYNC config instead of failing open
        nowMs.addAndGet(10_000L);
        doThrow(new ControlPlaneUnavailableException("timeout")).when(cpClient).fetchTargetConfig("t1");
        assertEquals(syncV1, cache.getOrLoad("t1"));

        // Within stale retry backoff window -> serves stale WITHOUT hammering control-plane
        nowMs.addAndGet(500L);
        assertEquals(syncV1, cache.getOrLoad("t1"));
        verify(cpClient, times(3)).fetchTargetConfig("t1");

        // Advance past stale retry backoff and Control Plane returns updated config -> refreshes
        nowMs.addAndGet(1_000L);
        TargetPolicyConfig syncV2 = new TargetPolicyConfig("t1", "p2", ValidationMode.SYNC, EmitMode.SPLIT_ARRAY, Map.of("type", "object"));
        doReturn(Optional.of(syncV2)).when(cpClient).fetchTargetConfig("t1");
        assertEquals(syncV2, cache.getOrLoad("t1"));
        verify(cpClient, times(4)).fetchTargetConfig("t1");
    }

    @Test
    void coalescesConcurrentColdLoadsViaSingleFlightWithoutBlockingOtherKeys() throws Exception {
        ControlPlaneClientPort cpClient = mock(ControlPlaneClientPort.class);
        AtomicLong nowMs = new AtomicLong(1_000L);
        TargetConfigCache cache = new TargetConfigCache(cpClient, 60_000L, 5_000L, mutableClock(nowMs));

        TargetPolicyConfig configA = new TargetPolicyConfig("t-a", "p1", ValidationMode.SYNC, EmitMode.SINGLE, Map.of());
        TargetPolicyConfig configB = new TargetPolicyConfig("t-b", "p2", ValidationMode.ASYNC, EmitMode.SINGLE, Map.of());
        AtomicInteger callsA = new AtomicInteger();
        CountDownLatch enteredA = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);

        when(cpClient.fetchTargetConfig("t-a")).thenAnswer(inv -> {
            callsA.incrementAndGet();
            enteredA.countDown();
            if (!releaseA.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting to release t-a load");
            }
            return Optional.of(configA);
        });
        when(cpClient.fetchTargetConfig("t-b")).thenReturn(Optional.of(configB));

        int callers = 6;
        CountDownLatch startLatch = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<TargetPolicyConfig>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    startLatch.await();
                    return cache.getOrLoad("t-a");
                }));
            }
            startLatch.countDown();
            assertEquals(true, enteredA.await(5, TimeUnit.SECONDS));

            // Different target key loads immediately while t-a HTTP request is still in-flight
            assertEquals(configB, cache.getOrLoad("t-b"));

            releaseA.countDown();
            for (Future<TargetPolicyConfig> f : futures) {
                assertEquals(configA, f.get(5, TimeUnit.SECONDS));
            }
        }
        assertEquals(1, callsA.get(), "Concurrent callers for same targetId must coalesce to one HTTP load");
    }

    private static Clock mutableClock(AtomicLong nowMs) {
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneId.of("UTC");
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(nowMs.get());
            }
        };
    }
}
