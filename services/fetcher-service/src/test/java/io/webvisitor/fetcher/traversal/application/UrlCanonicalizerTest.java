package io.webvisitor.fetcher.traversal.application;

import io.webvisitor.fetcher.traversal.domain.TraversalTask;
import io.webvisitor.traversal.model.UnresolvedPlaceholderPolicy;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UrlCanonicalizerTest {

    @Test
    void canonicalizesSchemeHostDefaultPortPathQueryPairsAndGlobs() {
        URI a = UrlCanonicalizer.canonicalize(
                URI.create("HTTPS://Shop.Example.COM:443/a/../list?b=2&utm_source=x&a=1&a=0#frag"),
                Set.of("utm_*")
        );
        URI b = UrlCanonicalizer.canonicalize(
                URI.create("https://shop.example.com/list?a=0&a=1&b=2"),
                Set.of("utm_*")
        );
        assertEquals(b.toString(), a.toString());
        assertEquals("https://shop.example.com/list?a=0&a=1&b=2", a.toString());

        String h1 = UrlCanonicalizer.requestHash("post", a.toString(), "{\"p\":1}");
        String h2 = UrlCanonicalizer.requestHash("POST", b.toString(), "{\"p\":1}");
        String h3 = UrlCanonicalizer.requestHash("POST", b.toString(), "{\"p\":2}");
        assertEquals(h1, h2);
        assertNotEquals(h1, h3);
    }

    @Test
    void queueMemberOrdersFifoAndExtractsTaskId() {
        String m1 = TraversalTask.queueMember(0L, "task-first");
        String m2 = TraversalTask.queueMember(1L, "task-second");
        assertTrue(m1.compareTo(m2) > 0, "Earlier sequence must have larger inverted hex prefix for ZPOPMAX FIFO");
        assertEquals("task-first", TraversalTask.extractTaskIdFromMember(m1));
        assertEquals("task-second", TraversalTask.extractTaskIdFromMember(m2));
    }

    @Test
    void urlTemplateRendererResolvesRelativeHrefAndRejectsCrlf() {
        String rendered = UrlTemplateRenderer.renderUrl(
                "{href}",
                Map.of("href", "/items/42?tab=info"),
                URI.create("https://shop.example/catalog/page-1"),
                UnresolvedPlaceholderPolicy.FAIL_TASK
        ).orElseThrow();
        assertEquals("https://shop.example/items/42?tab=info", rendered);

        assertTrue(UrlTemplateRenderer.renderUrl(
                "https://shop.example/items/{id}",
                Map.of(),
                null,
                UnresolvedPlaceholderPolicy.SKIP_TASK
        ).isEmpty());

        assertThrows(IllegalArgumentException.class, () -> UrlTemplateRenderer.renderHeaders(
                Map.of("X-Test", "ok\r\nEvil: 1"),
                Map.of(),
                UnresolvedPlaceholderPolicy.EMPTY_STRING
        ));
    }
}
