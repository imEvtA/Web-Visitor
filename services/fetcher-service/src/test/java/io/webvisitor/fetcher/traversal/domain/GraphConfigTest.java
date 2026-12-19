package io.webvisitor.fetcher.traversal.domain;

import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.fetcher.traversal.application.GraphCache;
import io.webvisitor.traversal.condition.ConditionContext;
import io.webvisitor.traversal.condition.ConditionEvaluator;
import io.webvisitor.traversal.model.CombinatorSpec;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphConfigTest {

    @Test
    void parsesCompressionCaseInsensitivelyAndMatchesNumericPredicates() {
        GraphUpdateEvent event = new GraphUpdateEvent(
                "t1", 2, TargetStatus.ACTIVE,
                Map.of("compression", "LZ4", "interval_ms", 1000, "run_timeout_ms", 5000),
                Map.of(
                        "nodes", List.of(Map.of("id", "n1", "url", "http://mock/1", "root", true)),
                        "transitions", List.of(Map.of("from", "n1", "to", "n1", "when_key", "count", "when_equals", 1))
                ),
                Instant.now()
        );
        GraphConfig config = GraphConfig.fromEvent(event, 15_000);
        assertEquals(CompressionType.LZ4, config.compressionType());
        CombinatorSpec.Next desugared = (CombinatorSpec.Next) config.combinators().get(0);
        assertTrue(desugared.passthroughTransition());
        assertTrue(ConditionEvaluator.evaluate(desugared.when(), new ConditionContext(Map.of("count", 1.0), Map.of(), Map.of(), Map.of(), Map.of())));
        assertFalse(ConditionEvaluator.evaluate(desugared.when(), new ConditionContext(Map.of("count", 2), Map.of(), Map.of(), Map.of(), Map.of())));
    }

    @Test
    void rejectsNonPositiveIntervalsAndTimeouts() {
        GraphUpdateEvent badInterval = new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE,
                Map.of("interval_ms", 0),
                Map.of("nodes", List.of()),
                Instant.now()
        );
        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(badInterval, 15_000));

        GraphUpdateEvent badTimeout = new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE,
                Map.of("run_timeout_ms", -100),
                Map.of("nodes", List.of()),
                Instant.now()
        );
        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(badTimeout, 15_000));

        GraphUpdateEvent badCompression = new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE,
                Map.of("compression", "gzip"),
                Map.of("nodes", List.of()),
                Instant.now()
        );
        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(badCompression, 15_000));

        GraphUpdateEvent badNode = new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE,
                Map.of(),
                Map.of("nodes", List.of(Map.of("id", "only-id"))),
                Instant.now()
        );
        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(badNode, 15_000));
    }

    @Test
    void graphCacheEnforcesVersionMonotonicityAndSupportsTombstoneRemoval() {
        GraphCache cache = new GraphCache();
        Instant t1 = Instant.parse("2026-12-17T10:00:00Z");
        Instant t2 = Instant.parse("2026-12-17T10:01:00Z");

        GraphConfig v2Active = GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 2, TargetStatus.ACTIVE, Map.of(), Map.of(), t1
        ), 15_000);
        GraphConfig v1Stale = GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.PAUSED, Map.of(), Map.of(), t2
        ), 15_000);
        GraphConfig v2PausedNewer = GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 2, TargetStatus.PAUSED, Map.of(), Map.of(), t2
        ), 15_000);

        cache.put(v2Active);
        cache.put(v1Stale);
        assertEquals(2, cache.get("t1").orElseThrow().graphVersion());
        assertEquals(TargetStatus.ACTIVE, cache.get("t1").orElseThrow().targetStatus());

        cache.put(v2PausedNewer);
        assertEquals(TargetStatus.PAUSED, cache.get("t1").orElseThrow().targetStatus());

        cache.remove("t1");
        assertTrue(cache.get("t1").isEmpty());
    }

    @Test
    void enforcesStrictFailFastValidationForIdsBooleansStringsAndNumbers() {
        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "bad:target", 1, TargetStatus.ACTIVE, Map.of(), Map.of(), Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, null, Map.of(), Map.of(), Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE, Map.of(),
                Map.of("nodes", List.of(Map.of("id", "bad:node", "url", "http://mock/1"))),
                Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE, Map.of(),
                Map.of("nodes", List.of(
                        Map.of("id", "dup", "url", "http://mock/1"),
                        Map.of("id", "dup", "url", "http://mock/2")
                )),
                Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE, Map.of("dedup", "true"), Map.of(), Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE, Map.of(),
                Map.of("nodes", List.of(Map.of("id", "n1", "url", "http://mock/1", "root", "yes"))),
                Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE, Map.of(),
                Map.of("transitions", List.of(Map.of("from", "n1", "to", "n2", "allow_revisit", 1))),
                Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE, Map.of(),
                Map.of("transitions", List.of(Map.of("from", "n1", "to", "n2", "when_key", "   "))),
                Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE, Map.of(),
                Map.of("transitions", List.of(Map.of("from", "n1", "to", "n2", "when_key", 123))),
                Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE, Map.of(),
                Map.of("nodes", List.of(Map.of("id", "n1", "url", "http://mock/1", "method", ""))),
                Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE, Map.of(),
                Map.of("nodes", List.of(Map.of("id", "n1", "url", "http://mock/1", "method", 42))),
                Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE, Map.of("interval_ms", 1000.5), Map.of(), Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE, Map.of("interval_ms", 1000.5f), Map.of(), Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE, Map.of("interval_ms", new BigDecimal("1000.5")), Map.of(), Instant.now()
        ), 15_000));

        assertThrows(IllegalArgumentException.class, () -> GraphConfig.fromEvent(new GraphUpdateEvent(
                "t1", 1, TargetStatus.ACTIVE,
                Map.of("interval_ms", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)),
                Map.of(), Instant.now()
        ), 15_000));
    }
}
