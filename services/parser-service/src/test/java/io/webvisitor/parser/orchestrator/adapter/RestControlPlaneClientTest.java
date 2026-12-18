package io.webvisitor.parser.orchestrator.adapter;

import com.sun.net.httpserver.HttpServer;
import io.webvisitor.contracts.enums.EmitMode;
import io.webvisitor.contracts.enums.ValidationMode;
import io.webvisitor.parser.orchestrator.domain.ControlPlaneUnavailableException;
import io.webvisitor.parser.validator.domain.TargetPolicyConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RestControlPlaneClientTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void parsesTargetWithNullPolicyFieldsBlocksCrossOriginScriptUriAndDistinguishes404Vs503() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/targets/t-null", exchange -> {
            byte[] body = """
                    {"id":"t-null","policy":{"policy_id":"p1","validation_mode":null,"emit_mode":null},"output_schema":{}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/internal/v1/targets/missing", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.createContext("/internal/v1/targets/down", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.createContext("/internal/v1/strategies/t-null/n1/versions/1", exchange -> {
            byte[] body = "{\"script_body\":\"function parse(ctx){return {payload:{}};}\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        try (RestControlPlaneClient client = new RestControlPlaneClient(baseUrl, JsonMapper.builder().build())) {
            TargetPolicyConfig config = client.fetchTargetConfig("t-null").orElseThrow();
            assertEquals("p1", config.policyId());
            assertEquals(ValidationMode.ASYNC, config.validationMode());
            assertEquals(EmitMode.SINGLE, config.emitMode());

            assertTrue(client.fetchTargetConfig("missing").isEmpty());
            assertThrows(ControlPlaneUnavailableException.class, () -> client.fetchTargetConfig("down"));

            Optional<String> script = client.fetchScriptBody("/internal/v1/strategies/t-null/n1/versions/1");
            assertTrue(script.isPresent());
            assertTrue(script.get().contains("function parse"));

            // SSRF: cross-origin script_uri and malformed relative script_uri / blank inputs must be rejected
            assertThrows(
                    IllegalArgumentException.class,
                    () -> client.fetchScriptBody("http://169.254.169.254/latest/meta-data/")
            );
            assertThrows(
                    IllegalArgumentException.class,
                    () -> client.fetchScriptBody("internal/v1/strategies/no-leading-slash")
            );
            assertThrows(
                    IllegalArgumentException.class,
                    () -> client.fetchScriptBody("   ")
            );
            assertThrows(
                    IllegalArgumentException.class,
                    () -> client.fetchTargetConfig("   ")
            );
        }
    }

    @Test
    void enforcesPathPrefixTraversalUserinfoTargetIdValidationAndMalformedJsonRejection() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/targets/empty-body", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.close();
        });
        server.createContext("/internal/v1/targets/array-root", exchange -> {
            byte[] body = "[]".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/internal/v1/targets/bad-policy", exchange -> {
            byte[] body = "{\"policy\":\"not-an-object\",\"output_schema\":{}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/internal/v1/targets/bad-schema", exchange -> {
            byte[] body = "{\"policy\":{},\"output_schema\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        try (RestControlPlaneClient client = new RestControlPlaneClient(baseUrl, JsonMapper.builder().build())) {
            // Path-prefix SSRF, traversal, encoded dots/slashes, userinfo, query, fragment
            List<String> forbiddenScriptUris = List.of(
                    baseUrl + "/internal/v1/targets/t-null",
                    "/actuator/env",
                    "/internal/v1/strategies/../../targets/t-null",
                    "/internal/v1/strategies/%2e%2e/targets/t-null",
                    "/internal/v1/strategies/a%2fb",
                    "/internal/v1/strategies/a%5cb",
                    "http://user@" + "127.0.0.1:" + server.getAddress().getPort() + "/internal/v1/strategies/t/n/versions/1",
                    "/internal/v1/strategies/t/n/versions/1?admin=true",
                    "/internal/v1/strategies/t/n/versions/1#frag",
                    "//127.0.0.1:" + server.getAddress().getPort() + "/internal/v1/strategies/t/n/versions/1"
            );
            for (String uri : forbiddenScriptUris) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> client.fetchScriptBody(uri),
                        "Expected SSRF/URI rejection for: " + uri
                );
            }

            // targetId path traversal / invalid chars
            for (String badTargetId : List.of(".", "..", "t1/..", "a\\b", "-bad")) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> client.fetchTargetConfig(badTargetId),
                        "Expected targetId rejection for: " + badTargetId
                );
            }

            // Malformed HTTP 200 JSON payloads fail closed with ControlPlaneUnavailableException
            for (String targetId : List.of("empty-body", "array-root", "bad-policy", "bad-schema")) {
                assertThrows(
                        ControlPlaneUnavailableException.class,
                        () -> client.fetchTargetConfig(targetId),
                        "Expected ControlPlaneUnavailableException for: " + targetId
                );
            }
        }
    }
}
