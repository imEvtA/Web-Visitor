package io.webvisitor.fetcher.http.adapter;

import com.sun.net.httpserver.HttpServer;
import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaHttpEngineTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static FetchRequest req(String targetId, String nodeId, String traceId, String url, String method, Map<String, String> headers, long timeoutMs) {
        return new FetchRequest(targetId, nodeId, traceId, url, method, headers, timeoutMs, null, null, null, false);
    }

    @Test
    void executesGetWithCustomHeadersAndRendersUrlTemplate() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/events/evt-101/seats", exchange -> {
            String customHeader = exchange.getRequestHeaders().getFirst("X-Custom");
            byte[] body = ("{\"header\":\"" + customHeader + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/slow", exchange -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();

        int port = server.getAddress().getPort();
        try (JavaHttpEngine engine = new JavaHttpEngine()) {
            FetchResponse ok = engine.execute(req(
                    "t1", "seats", "trace-1",
                    "http://127.0.0.1:" + port + "/api/events/evt-101/seats",
                    "GET",
                    Map.of("X-Custom", "sniper"),
                    2000
            ));
            assertEquals(200, ok.statusCode());
            assertNull(ok.networkError());
            assertEquals("{\"header\":\"sniper\"}", new String(ok.body(), StandardCharsets.UTF_8));

            FetchResponse timedOut = engine.execute(req(
                    "t1", "slow", "trace-2",
                    "http://127.0.0.1:" + port + "/slow",
                    "GET",
                    Map.of(),
                    50
            ));
            assertEquals(0, timedOut.statusCode());
            assertNotNull(timedOut.networkError());

            FetchResponse badUrl = engine.execute(req(
                    "t1", "bad", "trace-3",
                    "http://not valid url",
                    "GET",
                    Map.of(),
                    500
            ));
            assertEquals(0, badUrl.statusCode());
            assertTrue(badUrl.networkError() != null && !badUrl.networkError().isBlank());

            FetchResponse badScheme = engine.execute(req(
                    "t1", "file", "trace-4",
                    "file:///etc/passwd",
                    "GET",
                    Map.of(),
                    500
            ));
            assertEquals(0, badScheme.statusCode());
            assertTrue(badScheme.networkError().contains("Unsupported URI scheme"));
        }
    }

    @Test
    void enforcesMaxResponseBytesAndBlocksCrossOriginRedirects() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/same-origin-redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "/final");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/final", exchange -> {
            byte[] body = "reached".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/ssrf-redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/oversized", exchange -> {
            byte[] body = "x".repeat(256).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();

        int port = server.getAddress().getPort();
        try (JavaHttpEngine engine = new JavaHttpEngine(64, 3, false)) {
            FetchResponse followed = engine.execute(req(
                    "t1", "r1", "tr-1",
                    "http://127.0.0.1:" + port + "/same-origin-redirect",
                    "GET", Map.of(), 2000
            ));
            assertEquals(200, followed.statusCode());
            assertEquals("reached", new String(followed.body(), StandardCharsets.UTF_8));

            FetchResponse blocked = engine.execute(req(
                    "t1", "r2", "tr-2",
                    "http://127.0.0.1:" + port + "/ssrf-redirect",
                    "GET", Map.of(), 2000
            ));
            assertEquals(0, blocked.statusCode());
            assertTrue(blocked.networkError().contains("Cross-origin redirect blocked"));

            FetchResponse tooBig = engine.execute(req(
                    "t1", "r3", "tr-3",
                    "http://127.0.0.1:" + port + "/oversized",
                    "GET", Map.of(), 2000
            ));
            assertEquals(0, tooBig.statusCode());
            assertTrue(tooBig.networkError().contains("maxResponseBytes"));
        }
    }

    @Test
    void rejectsInvalidConstructorConfiguration() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new JavaHttpEngine(0, 5, false)
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> new JavaHttpEngine(1024, -1, false)
        );
    }

    @Test
    void validatesNullOrBlankRequestsAndAbortsSlowlorisAndOversizedStreams() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/slowloris", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("chunk1".getBytes(StandardCharsets.UTF_8));
                os.flush();
                try {
                    Thread.sleep(600);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            } catch (IOException ignored) {
                // Client cancelled on timeout
            }
        });
        server.createContext("/chunked-oversized", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("a".repeat(40).getBytes(StandardCharsets.UTF_8));
                os.flush();
                os.write("b".repeat(40).getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (IOException ignored) {
                // Client cancelled when maxResponseBytes exceeded
            }
        });
        server.createContext("/hop1", exchange -> {
            try {
                Thread.sleep(60);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.getResponseHeaders().add("Location", "/hop2");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/hop2", exchange -> {
            byte[] body = "done".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();

        int port = server.getAddress().getPort();
        try (JavaHttpEngine engine = new JavaHttpEngine(64, 3, false)) {
            FetchResponse nullReq = engine.execute(null);
            assertEquals(0, nullReq.statusCode());
            assertTrue(nullReq.networkError() != null && !nullReq.networkError().isBlank());

            FetchResponse blankUrl = engine.execute(req(
                    "t1", "n1", "tr", "   ", "GET", Map.of(), 500
            ));
            assertEquals(0, blankUrl.statusCode());
            assertTrue(blankUrl.networkError() != null && !blankUrl.networkError().isBlank());

            FetchResponse slowloris = engine.execute(req(
                    "t1", "slowloris", "tr-slow",
                    "http://127.0.0.1:" + port + "/slowloris",
                    "GET", Map.of(), 80
            ));
            assertEquals(0, slowloris.statusCode());
            assertTrue(slowloris.networkError() != null && !slowloris.networkError().isBlank());

            FetchResponse chunkedTooBig = engine.execute(req(
                    "t1", "chunked", "tr-chunk",
                    "http://127.0.0.1:" + port + "/chunked-oversized",
                    "GET", Map.of(), 2000
            ));
            assertEquals(0, chunkedTooBig.statusCode());
            assertTrue(chunkedTooBig.networkError().contains("maxResponseBytes"));

            FetchResponse expiredAcrossRedirect = engine.execute(req(
                    "t1", "hop", "tr-hop",
                    "http://127.0.0.1:" + port + "/hop1",
                    "GET", Map.of(), 45
            ));
            assertEquals(0, expiredAcrossRedirect.statusCode());
            assertTrue(expiredAcrossRedirect.networkError() != null && !expiredAcrossRedirect.networkError().isBlank());
        }
    }

    @Test
    void stripsSensitiveHeadersOnCrossOriginRedirectAndBlocksHttpsDowngrade() throws IOException {
        assertTrue(JavaHttpEngine.isAllowedSameOriginRedirect(
                URI.create("http://example.com/a"), URI.create("https://example.com/b")));
        assertFalse(JavaHttpEngine.isAllowedSameOriginRedirect(
                URI.create("https://example.com/b"), URI.create("http://example.com/c")));

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer secondServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            Map<String, String> capturedHeaders = new ConcurrentHashMap<>();
            secondServer.createContext("/target", exchange -> {
                exchange.getRequestHeaders().forEach((k, v) -> {
                    if (!v.isEmpty()) {
                        capturedHeaders.put(k.toLowerCase(), v.get(0));
                    }
                });
                byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            });
            secondServer.start();
            int secondPort = secondServer.getAddress().getPort();

            server.createContext("/redir", exchange -> {
                exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + secondPort + "/target");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            });
            server.start();
            int firstPort = server.getAddress().getPort();

            try (JavaHttpEngine engine = new JavaHttpEngine(1024, 3, true)) {
                FetchResponse response = engine.execute(req(
                        "t1", "redir", "tr-cred",
                        "http://127.0.0.1:" + firstPort + "/redir",
                        "GET",
                        Map.of(
                                "Authorization", "Bearer secret",
                                "cookie", "session=abc",
                                "Proxy-Authorization", "Basic xyz",
                                "X-Custom", "keep-me"
                        ),
                        2000
                ));
                assertEquals(200, response.statusCode());
                assertEquals("keep-me", capturedHeaders.get("x-custom"));
                assertFalse(capturedHeaders.containsKey("authorization"));
                assertFalse(capturedHeaders.containsKey("cookie"));
                assertFalse(capturedHeaders.containsKey("proxy-authorization"));
            }
        } finally {
            secondServer.stop(0);
        }
    }
}
