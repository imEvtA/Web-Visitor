package io.webvisitor.mocktarget.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.webvisitor.mocktarget.state.FaultState;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;

/**
 * Deterministic mock target website simulating a ticket operator and a news feed.
 */
@RestController
public class MockTargetController {

    private static final Set<String> KNOWN_EVENTS = Set.of("evt-101", "evt-102");
    private static final MediaType TEXT_HTML_UTF8 = MediaType.parseMediaType("text/html;charset=UTF-8");

    private final FaultState faultState;

    public MockTargetController(FaultState faultState) {
        this.faultState = faultState;
    }

    @GetMapping(value = "/events", produces = "text/html;charset=UTF-8")
    public ResponseEntity<?> getEvents() {
        FaultState.Snapshot state = faultState.snapshot();
        ResponseEntity<?> fault = applyFaultsIfNeeded("/events", state);
        if (fault != null) {
            return fault;
        }
        String html = "v2".equals(state.layoutVersion()) ? renderEventsV2() : renderEventsV1();
        return ResponseEntity.ok().contentType(TEXT_HTML_UTF8).body(html);
    }

    @GetMapping(value = "/api/events/{id}/seats")
    public ResponseEntity<?> getEventSeats(
            @PathVariable("id") String eventId,
            @RequestParam(value = "cursor", required = false) String cursor
    ) {
        FaultState.Snapshot state = faultState.snapshot();
        String path = "/api/events/" + eventId + "/seats";
        ResponseEntity<?> fault = applyFaultsIfNeeded(path, state);
        if (fault != null) {
            return fault;
        }
        if (!KNOWN_EVENTS.contains(eventId)) {
            return ResponseEntity.notFound().build();
        }

        if (cursor == null || cursor.isBlank()) {
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(new SeatsPageResponse(
                    eventId,
                    1,
                    true,
                    "page-2",
                    List.of(
                            new SeatItem("A1", 1, 8500, state.seatsAvailable()),
                            new SeatItem("A2", 2, 6500, state.seatsAvailable())
                    )
            ));
        }
        if ("page-2".equals(cursor)) {
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(new SeatsPageResponse(
                    eventId,
                    2,
                    false,
                    "",
                    List.of(
                            new SeatItem("B1", 5, 4500, state.seatsAvailable()),
                            new SeatItem("B2", 6, 3500, state.seatsAvailable())
                    )
            ));
        }
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON)
                .body(new ErrorResponse("Unknown cursor: " + cursor));
    }

    @GetMapping(value = "/api/events/{id}/vip-reserve-check")
    public ResponseEntity<?> checkVipReserve(@PathVariable("id") String eventId) {
        FaultState.Snapshot state = faultState.snapshot();
        String path = "/api/events/" + eventId + "/vip-reserve-check";
        ResponseEntity<?> fault = applyFaultsIfNeeded(path, state);
        if (fault != null) {
            return fault;
        }
        if (!KNOWN_EVENTS.contains(eventId)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(new VipReserveResponse(
                eventId,
                "VIP",
                25000,
                state.vipAvailable()
        ));
    }

    @GetMapping(value = "/news", produces = "text/html;charset=UTF-8")
    public ResponseEntity<?> getNews() {
        FaultState.Snapshot state = faultState.snapshot();
        ResponseEntity<?> fault = applyFaultsIfNeeded("/news", state);
        if (fault != null) {
            return fault;
        }
        String html = "v2".equals(state.layoutVersion())
                ? renderNewsV2(state.newsRevision())
                : renderNewsV1(state.newsRevision());
        return ResponseEntity.ok().contentType(TEXT_HTML_UTF8).body(html);
    }

    // ==================== Stage 1.5 Deterministic Endpoints ====================

    @GetMapping(value = "/catalog", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CatalogPageResponse> getCatalog(
            @RequestParam(value = "page", defaultValue = "1") int page
    ) {
        if (page < 1 || page > 3) {
            return ResponseEntity.badRequest().build();
        }
        int base = (page - 1) * 3;
        List<CatalogItem> items = List.of(
                new CatalogItem("item-" + (base + 1), "/items/" + (base + 1), 1500 + base * 100, "concert"),
                new CatalogItem("item-" + (base + 2), "/items/" + (base + 2), 9500 + base * 100, "vip"),
                new CatalogItem("item-" + (base + 3), "/static/banner.png", 0, "asset")
        );
        return ResponseEntity.ok(new CatalogPageResponse(page, page < 3, items));
    }

    @GetMapping(value = "/items/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ItemDetailResponse> getItem(@PathVariable("id") String id) {
        return ResponseEntity.ok(new ItemDetailResponse(id, "product_detail", "Item " + id, 2500, true));
    }

    @GetMapping(value = "/redirect/external")
    public ResponseEntity<Void> redirectExternal() {
        return ResponseEntity.status(HttpStatus.FOUND)
                .header("Location", "https://external.invalid/trap")
                .build();
    }

    @GetMapping(value = "/redirect/internal")
    public ResponseEntity<Void> redirectInternal() {
        return ResponseEntity.status(HttpStatus.FOUND)
                .header("Location", "/items/redirected-1")
                .build();
    }

    @GetMapping(value = "/static/banner.png", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> getStaticBanner() {
        return ResponseEntity.ok(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
    }

    @GetMapping(value = "/large-blob", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> getLargeBlob() {
        byte[] blob = new byte[128 * 1024];
        return ResponseEntity.ok()
                .contentLength(blob.length)
                .body(blob);
    }

    @GetMapping(value = "/tree/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TreeNodeResponse> getTreeNode(@PathVariable("id") String id) {
        return switch (id) {
            case "root" -> ResponseEntity.ok(new TreeNodeResponse("root", List.of("a", "b")));
            case "a" -> ResponseEntity.ok(new TreeNodeResponse("a", List.of("a1", "a2")));
            case "b" -> ResponseEntity.ok(new TreeNodeResponse("b", List.of("b1")));
            default -> ResponseEntity.ok(new TreeNodeResponse(id, List.of()));
        };
    }

    public record CatalogItem(String id, String href, int price, String category) {
    }

    public record CatalogPageResponse(int page, @JsonProperty("has_more") boolean hasMore, List<CatalogItem> items) {
    }

    public record ItemDetailResponse(String id, @JsonProperty("page_type") String pageType, String title, int price, boolean terminal) {
    }

    public record TreeNodeResponse(String id, List<String> children) {
    }

    private ResponseEntity<?> applyFaultsIfNeeded(String path, FaultState.Snapshot state) {
        if (!state.appliesToPath(path)) {
            return null;
        }
        if (state.delayMs() > 0) {
            try {
                Thread.sleep(state.delayMs());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body("Interrupted during fault delay");
            }
        }
        if (state.injectStatus() != null) {
            return ResponseEntity.status(state.injectStatus())
                    .body("Injected fault status: " + state.injectStatus());
        }
        if (state.captchaEnabled()) {
            return ResponseEntity.ok()
                    .contentType(TEXT_HTML_UTF8)
                    .body("""
                            <!DOCTYPE html>
                            <html lang="en">
                            <head><title>Just a moment...</title></head>
                            <body>
                              <div class="cf-challenge">Verify you are human</div>
                            </body>
                            </html>
                            """);
        }
        return null;
    }

    private static String renderEventsV1() {
        return """
                <!DOCTYPE html>
                <html lang="en">
                <head><title>Ticket Operator - Events</title></head>
                <body>
                  <ul class="events-list">
                    <li class="event-card" data-event-id="evt-101">
                      <span class="event-title">Neon Symphony Live</span>
                      <a class="seats-link" href="/api/events/evt-101/seats">Seats</a>
                      <a class="vip-link" href="/api/events/evt-101/vip-reserve-check">VIP</a>
                    </li>
                    <li class="event-card" data-event-id="evt-102">
                      <span class="event-title">Midnight Jazz Festival</span>
                      <a class="seats-link" href="/api/events/evt-102/seats">Seats</a>
                      <a class="vip-link" href="/api/events/evt-102/vip-reserve-check">VIP</a>
                    </li>
                  </ul>
                </body>
                </html>
                """;
    }

    private static String renderEventsV2() {
        return """
                <!DOCTYPE html>
                <html lang="en">
                <head><title>Ticket Operator v2 - Catalog</title></head>
                <body>
                  <section id="catalog-v2">
                    <article class="show-item" data-id="evt-101">
                      <h2 class="show-name">Neon Symphony Live</h2>
                      <span class="api-seats">/api/events/evt-101/seats</span>
                      <span class="api-vip">/api/events/evt-101/vip-reserve-check</span>
                    </article>
                    <article class="show-item" data-id="evt-102">
                      <h2 class="show-name">Midnight Jazz Festival</h2>
                      <span class="api-seats">/api/events/evt-102/seats</span>
                      <span class="api-vip">/api/events/evt-102/vip-reserve-check</span>
                    </article>
                  </section>
                </body>
                </html>
                """;
    }

    private static String renderNewsV1(int revision) {
        String breaking = revision > 1
                ? "    <li class=\"news-item breaking\" data-news-id=\"news-rev-" + revision + "\">Breaking update revision " + revision + "</li>\n"
                : "";
        return """
                <!DOCTYPE html>
                <html lang="en">
                <head><title>Mock News Feed</title></head>
                <body>
                  <ul class="news-list">
                    <li class="news-item" data-news-id="news-1">Tour dates announced for winter</li>
                    <li class="news-item" data-news-id="news-2">Extra VIP boxes opened</li>
                    <li class="news-item" data-news-id="news-3">Venue doors open at 19:00</li>
                """ + breaking + """
                  </ul>
                </body>
                </html>
                """;
    }

    private static String renderNewsV2(int revision) {
        String breaking = revision > 1
                ? "    <article class=\"news-v2-card breaking\" data-id=\"news-rev-" + revision + "\">Breaking update revision " + revision + "</article>\n"
                : "";
        return """
                <!DOCTYPE html>
                <html lang="en">
                <head><title>Mock News Feed v2</title></head>
                <body>
                  <div id="news-v2">
                    <article class="news-v2-card" data-id="news-1">Tour dates announced for winter</article>
                    <article class="news-v2-card" data-id="news-2">Extra VIP boxes opened</article>
                    <article class="news-v2-card" data-id="news-3">Venue doors open at 19:00</article>
                """ + breaking + """
                  </div>
                </body>
                </html>
                """;
    }

    public record SeatItem(
            String sector,
            int row,
            int price,
            int available
    ) {
    }

    public record SeatsPageResponse(
            @JsonProperty("event_id") String eventId,
            int page,
            @JsonProperty("has_next_page") boolean hasNextPage,
            @JsonProperty("next_cursor") String nextCursor,
            List<SeatItem> seats
    ) {
    }

    public record VipReserveResponse(
            @JsonProperty("event_id") String eventId,
            String sector,
            int price,
            @JsonProperty("vip_available") boolean vipAvailable
    ) {
    }

    public record ErrorResponse(String error) {
    }
}
