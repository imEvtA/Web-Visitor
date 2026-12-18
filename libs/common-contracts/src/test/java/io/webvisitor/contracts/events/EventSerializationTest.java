package io.webvisitor.contracts.events;

import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.enums.CompressionType;
import io.webvisitor.contracts.enums.DeliveryMode;
import io.webvisitor.contracts.enums.EmitMode;
import io.webvisitor.contracts.enums.NodeColor;
import io.webvisitor.contracts.enums.ParseSource;
import io.webvisitor.contracts.enums.StrategyStatus;
import io.webvisitor.contracts.enums.TargetStatus;
import io.webvisitor.contracts.enums.ValidationMode;
import io.webvisitor.contracts.enums.ValidationStatus;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventSerializationTest {

    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    @Test
    void newPageEventRoundTripUsesSnakeCase() {
        Instant now = Instant.parse("2026-12-13T18:00:00.123Z");
        NewPageEvent event = new NewPageEvent(
                "019b1234-0000-7000-8000-000000000001",
                "ticket-concert-1",
                "seats-api",
                "https://tickets.example/api/events/101/seats",
                now,
                200,
                "application/json",
                "page:ticket-concert-1:seats-api:019b1234",
                CompressionType.LZ4,
                "sha256:abc"
        );

        String json = objectMapper.writeValueAsString(event);
        JsonNode tree = objectMapper.readTree(json);
        assertEquals("ticket-concert-1", tree.get("target_id").asString());
        assertEquals("https://tickets.example/api/events/101/seats", tree.get("url").asString());
        assertEquals("lz4", tree.get("compression").asString());
        assertEquals(200, tree.get("http_status").asInt());

        NewPageEvent restored = objectMapper.readValue(json, NewPageEvent.class);
        assertEquals(event, restored);

        // Legacy JSON without "url" still deserializes cleanly
        String legacyJson = """
                {"trace_id":"t1","target_id":"ticket-concert-1","node_id":"seats-api",
                 "fetched_at":"2026-12-13T18:00:00.123Z","http_status":200,
                 "content_type":"application/json","valkey_key":"page:ticket-concert-1:seats-api:t1",
                 "compression":"none","content_hash":"sha256:abc"}
                """;
        NewPageEvent legacyRestored = objectMapper.readValue(legacyJson, NewPageEvent.class);
        assertNull(legacyRestored.url());
    }

    @Test
    void parsedDataAndExecEventsRoundTrip() {
        Instant now = Instant.parse("2026-12-13T18:00:00.135Z");
        ParsedDataEvent parsed = new ParsedDataEvent(
                "trace-1",
                "ticket-concert-1",
                "seats-api",
                now,
                3,
                ParseSource.VM,
                1.0,
                Map.of("has_next_page", true, "next_cursor", "abc123")
        );

        String parsedJson = objectMapper.writeValueAsString(parsed);
        JsonNode parsedTree = objectMapper.readTree(parsedJson);
        assertEquals("vm", parsedTree.get("source").asString());
        assertEquals("abc123", parsedTree.get("transition_data").get("next_cursor").asString());
        assertEquals(parsed, objectMapper.readValue(parsedJson, ParsedDataEvent.class));

        ExecEvent exec = new ExecEvent(
                "trace-1",
                "ticket-concert-1",
                "sniper-fast",
                now,
                ParseSource.ML_FALLBACK,
                0.85,
                ValidationStatus.PENDING_ASYNC,
                Map.of("sector", "VIP", "price", 15000)
        );

        String execJson = objectMapper.writeValueAsString(exec);
        JsonNode execTree = objectMapper.readTree(execJson);
        assertEquals("ml_fallback", execTree.get("source").asString());
        assertEquals("PENDING_ASYNC", execTree.get("validation_status").asString());
        assertEquals(exec, objectMapper.readValue(execJson, ExecEvent.class));
    }

    @Test
    void strategyGraphAndDlqEventsHandleNullsAndMaps() {
        Instant now = Instant.parse("2026-12-13T18:00:00Z");
        StrategyUpdateEvent strategy = new StrategyUpdateEvent(
                "ticket-concert-1",
                "seats-api",
                3,
                StrategyStatus.ACTIVE,
                DeliveryMode.INLINE,
                "function parse(ctx) { return {}; }",
                null,
                now
        );

        String strategyJson = objectMapper.writeValueAsString(strategy);
        JsonNode strategyTree = objectMapper.readTree(strategyJson);
        assertEquals("inline", strategyTree.get("delivery_mode").asString());
        assertTrue(strategyTree.get("script_uri").isNull());
        StrategyUpdateEvent restoredStrategy = objectMapper.readValue(strategyJson, StrategyUpdateEvent.class);
        assertNull(restoredStrategy.scriptUri());
        assertEquals(strategy, restoredStrategy);

        GraphUpdateEvent graph = new GraphUpdateEvent(
                "ticket-concert-1",
                2,
                TargetStatus.ACTIVE,
                Map.of("validation_mode", "async", "emit_mode", "split_array"),
                Map.of("nodes", List.of("events-html", "seats-api")),
                now
        );
        String graphJson = objectMapper.writeValueAsString(graph);
        assertEquals(graph, objectMapper.readValue(graphJson, GraphUpdateEvent.class));

        DlqEvent dlq = new DlqEvent(
                "trace-1",
                Topics.NEW_PAGES,
                "parser-service",
                "VALKEY_KEY_EXPIRED",
                "Raw payload not found in Valkey",
                now,
                "{}"
        );
        String dlqJson = objectMapper.writeValueAsString(dlq);
        assertEquals(dlq, objectMapper.readValue(dlqJson, DlqEvent.class));
    }

    @Test
    void enumsAndConstantsMatchContractValues() {
        assertEquals("visitor.new-pages", Topics.NEW_PAGES);
        assertEquals("visitor.dlq", Topics.DLQ);
        assertEquals("trace_id", EventHeaders.TRACE_ID);
        assertEquals("schema_version", EventHeaders.SCHEMA_VERSION);
        assertEquals("\"async\"", objectMapper.writeValueAsString(ValidationMode.ASYNC));
        assertEquals("\"split_array\"", objectMapper.writeValueAsString(EmitMode.SPLIT_ARRAY));
        assertEquals("\"WHITE\"", objectMapper.writeValueAsString(NodeColor.WHITE));
    }
}
