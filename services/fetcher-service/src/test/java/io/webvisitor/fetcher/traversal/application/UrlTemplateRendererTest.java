package io.webvisitor.fetcher.traversal.application;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UrlTemplateRendererTest {

    @Test
    void replacesKnownAndMissingPlaceholdersSafely() {
        String resolved = UrlTemplateRenderer.render(
                "http://mock/api/events/{event_id}/seats?cursor={next_cursor}",
                Map.of("event_id", "evt-101")
        );
        assertEquals("http://mock/api/events/evt-101/seats?cursor=", resolved);

        assertEquals(
                "http://mock/api/events//seats?cursor=",
                UrlTemplateRenderer.render("http://mock/api/events/{event_id}/seats?cursor={next_cursor}", Map.of())
        );
        assertEquals(
                "http://mock/api/events//seats?cursor=",
                UrlTemplateRenderer.render("http://mock/api/events/{event_id}/seats?cursor={next_cursor}", null)
        );
        assertEquals(
                "http://mock/api/events/evt-101/seats?cursor=page+2",
                UrlTemplateRenderer.render(
                        "http://mock/api/events/{event_id}/seats?cursor={next_cursor}",
                        Map.of("event_id", "evt-101", "next_cursor", "page 2")
                )
        );
        assertEquals(
                "http://mock/api/events/vip%20show/seats?cursor=page+2",
                UrlTemplateRenderer.render(
                        "http://mock/api/events/{event_id}/seats?cursor={next_cursor}",
                        Map.of("event_id", "vip show", "next_cursor", "page 2")
                )
        );
        org.junit.jupiter.api.Assertions.assertNull(UrlTemplateRenderer.render(null, Map.of()));
    }

    @Test
    void rejectsPathTraversalSegmentsInPathContext() {
        assertThrows(IllegalArgumentException.class, () -> UrlTemplateRenderer.render(
                "http://mock/api/events/{event_id}/seats",
                Map.of("event_id", "..")
        ));
        assertThrows(IllegalArgumentException.class, () -> UrlTemplateRenderer.render(
                "http://mock/api/events/{event_id}/seats",
                Map.of("event_id", ".")
        ));
        assertThrows(IllegalArgumentException.class, () -> UrlTemplateRenderer.render(
                "http://mock/api/.{dot}/seats",
                Map.of("dot", ".")
        ));

        // Dotted filenames and query parameter values remain allowed
        assertEquals(
                "http://mock/api/events/v1.2/seats?cursor=..",
                UrlTemplateRenderer.render(
                        "http://mock/api/events/{event_id}/seats?cursor={cursor}",
                        Map.of("event_id", "v1.2", "cursor", "..")
                )
        );
    }
}
