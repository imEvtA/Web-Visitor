package io.webvisitor.fetcher.traversal.application;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
    }
}
