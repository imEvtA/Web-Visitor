package io.webvisitor.fetcher.http.adapter;

import com.sun.net.httpserver.HttpServer;
import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.fetcher.http.domain.FetchResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaHttpEngineTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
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
        JavaHttpEngine engine = new JavaHttpEngine();
        FetchResponse ok = engine.execute(new FetchRequest(
                "t1", "seats", "trace-1",
                "http://127.0.0.1:" + port + "/api/events/evt-101/seats",
                "GET",
                Map.of("X-Custom", "sniper"),
                2000
        ));
        assertEquals(200, ok.statusCode());
        assertNull(ok.networkError());
        assertEquals("{\"header\":\"sniper\"}", new String(ok.body(), StandardCharsets.UTF_8));

        FetchResponse timedOut = engine.execute(new FetchRequest(
                "t1", "slow", "trace-2",
                "http://127.0.0.1:" + port + "/slow",
                "GET",
                Map.of(),
                50
        ));
        assertEquals(0, timedOut.statusCode());
        assertNotNull(timedOut.networkError());

        FetchResponse badUrl = engine.execute(new FetchRequest(
                "t1", "bad", "trace-3",
                "http://not valid url",
                "GET",
                Map.of(),
                500
        ));
        assertEquals(0, badUrl.statusCode());
        assertTrue(badUrl.networkError() != null && !badUrl.networkError().isBlank());
    }
}
