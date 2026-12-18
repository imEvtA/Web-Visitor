package io.webvisitor.controlplane;

import io.webvisitor.controlplane.graph.adapter.persistence.EndpointGraphRepository;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventEntity;
import io.webvisitor.controlplane.outbox.adapter.persistence.OutboxEventRepository;
import io.webvisitor.controlplane.outbox.application.OutboxPublisher;
import io.webvisitor.controlplane.strategy.adapter.persistence.StrategyRepository;
import io.webvisitor.contracts.EventHeaders;
import io.webvisitor.contracts.Topics;
import io.webvisitor.contracts.enums.StrategyStatus;
import io.webvisitor.contracts.events.GraphUpdateEvent;
import io.webvisitor.contracts.events.StrategyUpdateEvent;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.redpanda.RedpandaContainer;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Tag("integration")
@SpringBootTest
@Testcontainers
class ControlPlaneIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static final RedpandaContainer REDPANDA = new RedpandaContainer("docker.redpanda.com/redpandadata/redpanda:v24.3.1");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", REDPANDA::getBootstrapServers);
        registry.add("control-plane.outbox.enabled", () -> "false");
    }

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private EndpointGraphRepository graphRepository;

    @Autowired
    private StrategyRepository strategyRepository;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private OutboxPublisher outboxPublisher;

    @Autowired
    private ObjectMapper objectMapper;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @Test
    void fullLifecyclePersistsInPostgresAndPublishesOutboxToRedpanda() throws Exception {
        // 1. Reject invalid policy combination
        mockMvc.perform(post("/internal/v1/targets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "id": "invalid-target",
                                  "name": "Bad Target",
                                  "policy": { "validation_mode": "async", "fallback": "sync_retry" },
                                  "output_schema": { "type": "object" }
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        // 2. Create inline target
        mockMvc.perform(post("/internal/v1/targets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "id": "ticket-sniper-1",
                                  "name": "Concert Tickets",
                                  "policy": {
                                    "validation_mode": "async",
                                    "emit_mode": "split_array",
                                    "compression": "lz4",
                                    "delivery_mode": "inline",
                                    "dedup": false
                                  },
                                  "output_schema": {
                                    "type": "object",
                                    "required": ["sector", "price"]
                                  }
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        // 3. Upload graph v1 and v2 -> verify only v2 is active
        mockMvc.perform(post("/internal/v1/targets/ticket-sniper-1/graphs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "graph_definition": {
                                    "nodes": [{"id": "events-html", "url": "http://mock:8089/events", "root": true}]
                                  }
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.is_active").value(true));

        mockMvc.perform(post("/internal/v1/targets/ticket-sniper-1/graphs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "graph_definition": {
                                    "nodes": [
                                      {"id": "events-html", "url": "http://mock:8089/events", "root": true},
                                      {"id": "seats-api", "url": "http://mock:8089/api/events/evt-101/seats", "priority": 100}
                                    ]
                                  }
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.is_active").value(true));

        assertEquals(2, graphRepository.findByTargetIdAndActiveTrue("ticket-sniper-1").orElseThrow().getVersion());

        // 3b. Reject invalid Stage 1.5 graph (terminal node with outgoing transition)
        mockMvc.perform(post("/internal/v1/targets/ticket-sniper-1/graphs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "graph_definition": {
                                    "nodes": [
                                      {"id": "root", "url": "https://example.org/root", "root": true, "terminal": true},
                                      {"id": "child", "url": "https://example.org/child"}
                                    ],
                                    "transitions": [{"from": "root", "to": "child"}]
                                  }
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        // 3c. Accept valid Stage 1.5 graph -> v3
        mockMvc.perform(post("/internal/v1/targets/ticket-sniper-1/graphs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "graph_definition": {
                                    "frontier_mode": "BFS",
                                    "visited_policy": "PER_REQUEST",
                                    "guards": [{"type": "origin_scope", "same_origin_as_root": true}],
                                    "nodes": [
                                      {"id": "catalog", "url": "http://mock:8089/catalog", "root": true},
                                      {"id": "item-detail", "url": "http://mock:8089/items/{itemId}", "terminal": true}
                                    ],
                                    "combinators": [
                                      {
                                        "type": "FAN_OUT",
                                        "from": "catalog",
                                        "to": "item-detail",
                                        "items_key": "items",
                                        "item_field_map": {"itemId": "id"}
                                      }
                                    ]
                                  }
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(3))
                .andExpect(jsonPath("$.is_active").value(true));

        assertEquals(3, graphRepository.findByTargetIdAndActiveTrue("ticket-sniper-1").orElseThrow().getVersion());

        // 4. Upload strategy v1 and v2 -> verify only v2 is ACTIVE
        mockMvc.perform(post("/internal/v1/targets/ticket-sniper-1/strategies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "node_id": "seats-api",
                                  "script_body": "function parse(ctx) { return { payload: {}, transition: {} }; }",
                                  "created_by": "MANUAL"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(1));

        mockMvc.perform(post("/internal/v1/targets/ticket-sniper-1/strategies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "node_id": "seats-api",
                                  "script_body": "function parse(ctx) { return { payload: JSON.parse(ctx.raw).seats, transition: {} }; }"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        assertEquals(
                2,
                strategyRepository.findByTargetIdAndNodeIdAndStatus("ticket-sniper-1", "seats-api", StrategyStatus.ACTIVE)
                        .orElseThrow()
                        .getVersion()
        );

        // 5. Create reference-mode target and strategy -> verify script_uri & REST fetch
        mockMvc.perform(post("/internal/v1/targets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "id": "ref-target",
                                  "name": "Reference Mode Target",
                                  "policy": { "delivery_mode": "reference", "validation_mode": "sync" },
                                  "output_schema": { "type": "object" }
                                }
                                """))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/internal/v1/targets/ref-target/strategies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "node_id": "news-html",
                                  "script_body": "function parse(ctx) { return { payload: { ok: true }, transition: {} }; }"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(1));

        mockMvc.perform(get("/internal/v1/strategies/ref-target/news-html/versions/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.script_body").value("function parse(ctx) { return { payload: { ok: true }, transition: {} }; }"));

        // 6. Pause target -> enqueues GraphUpdateEvent
        mockMvc.perform(patch("/internal/v1/targets/ticket-sniper-1/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PAUSED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));

        // 7. Publish all pending outbox events to Redpanda
        int published = outboxPublisher.publishPendingBatch();
        assertEquals(7, published);
        assertEquals(0, outboxEventRepository.countByStatus(OutboxEventEntity.STATUS_PENDING));

        // 8. Consume from Redpanda and verify payloads & headers
        List<ConsumerRecord<String, String>> graphRecords = pollTopic(Topics.GRAPH_UPDATES, 4);
        List<ConsumerRecord<String, String>> strategyRecords = pollTopic(Topics.STRATEGY_UPDATES, 3);

        GraphUpdateEvent stage15GraphEvent = objectMapper.readValue(graphRecords.get(2).value(), GraphUpdateEvent.class);
        assertEquals(3, stage15GraphEvent.graphVersion());
        assertEquals("BFS", stage15GraphEvent.graphDefinition().get("frontier_mode"));
        assertEquals("PER_REQUEST", stage15GraphEvent.graphDefinition().get("visited_policy"));
        assertTrue(stage15GraphEvent.graphDefinition().containsKey("combinators"));

        ConsumerRecord<String, String> lastGraph = graphRecords.getLast();
        assertNotNull(lastGraph.headers().lastHeader(EventHeaders.TRACE_ID));
        assertEquals(
                EventHeaders.CURRENT_SCHEMA_VERSION,
                new String(lastGraph.headers().lastHeader(EventHeaders.SCHEMA_VERSION).value(), StandardCharsets.UTF_8)
        );
        GraphUpdateEvent graphEvent = objectMapper.readValue(lastGraph.value(), GraphUpdateEvent.class);
        assertEquals("ticket-sniper-1", graphEvent.targetId());
        assertEquals("PAUSED", graphEvent.targetStatus().name());

        StrategyUpdateEvent inlineEvent = objectMapper.readValue(strategyRecords.get(1).value(), StrategyUpdateEvent.class);
        assertEquals(2, inlineEvent.strategyVersion());
        assertNotNull(inlineEvent.scriptBody());
        assertNull(inlineEvent.scriptUri());

        StrategyUpdateEvent refEvent = objectMapper.readValue(strategyRecords.get(2).value(), StrategyUpdateEvent.class);
        assertEquals("ref-target", refEvent.targetId());
        assertNull(refEvent.scriptBody());
        assertEquals("/internal/v1/strategies/ref-target/news-html/versions/1", refEvent.scriptUri());
    }

    private static List<ConsumerRecord<String, String>> pollTopic(String topic, int expectedCount) {
        Map<String, Object> props = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, REDPANDA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "test-group-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class
        );
        List<ConsumerRecord<String, String>> collected = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            long deadline = System.currentTimeMillis() + 15_000L;
            while (collected.size() < expectedCount && System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> batch = consumer.poll(Duration.ofMillis(500));
                batch.forEach(collected::add);
            }
        }
        assertTrue(collected.size() >= expectedCount, "Expected >= " + expectedCount + " messages on " + topic + ", got " + collected.size());
        return collected;
    }
}
