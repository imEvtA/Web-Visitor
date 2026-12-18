package io.webvisitor.traversal.validation;

import io.webvisitor.traversal.condition.Conditions;
import io.webvisitor.traversal.guard.VisitGuardSpec;
import io.webvisitor.traversal.model.NavigatorSpec;
import io.webvisitor.traversal.model.NodeSpec;
import io.webvisitor.traversal.model.VisitedPolicy;
import io.webvisitor.traversal.sdk.TraversalGraph;
import io.webvisitor.traversal.terminal.TerminalRuleSpec;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphDefinitionValidatorTest {

    private final GraphDefinitionValidator validator = new GraphDefinitionValidator();

    @Test
    void acceptsStage1ThreeNodeTicketGraphWithoutStage15Fields() {
        Map<String, Object> stage1Graph = Map.of(
                "nodes", List.of(
                        Map.of("id", "events-html", "url", "http://mock-target-server:8089/events", "root", true, "priority", 1),
                        Map.of("id", "vip-check", "url", "http://mock-target-server:8089/api/events/{event_id}/vip-reserve-check", "priority", 100),
                        Map.of("id", "seats-api", "url", "http://mock-target-server:8089/api/events/{event_id}/seats?cursor={next_cursor}", "priority", 10)
                ),
                "transitions", List.of(
                        Map.of("from", "events-html", "to", "vip-check", "priority", 100),
                        Map.of("from", "events-html", "to", "seats-api", "priority", 10),
                        Map.of("from", "seats-api", "to", "seats-api", "when_key", "has_next_page", "when_equals", true, "priority", 50, "allow_revisit", true)
                )
        );

        assertDoesNotThrow(() -> validator.validate(stage1Graph, Map.of("validation_mode", "async", "interval_ms", 2000)));

        // Exact verify-stage1.sh news-dedup and sync-hotreload graph payloads
        Map<String, Object> newsGraph = Map.of(
                "nodes", List.of(Map.of("id", "news-html", "url", "http://mock-target-server:8089/news", "root", true))
        );
        assertDoesNotThrow(() -> validator.validate(newsGraph));
    }

    @Test
    void enforcesRule1TerminalNodeCannotBeOutgoingSourceOrAttachNavigator() {
        Map<String, Object> terminalSource = Map.of(
                "nodes", List.of(
                        Map.of("id", "root", "url", "https://example.org", "root", true, "terminal", true),
                        Map.of("id", "next", "url", "https://example.org/next")
                ),
                "transitions", List.of(Map.of("from", "root", "to", "next"))
        );
        GraphValidationException ex1 = assertThrows(GraphValidationException.class, () -> validator.validate(terminalSource));
        assertTrue(ex1.getMessage().contains("Terminal node 'root'"));

        Map<String, Object> terminalNavigator = Map.of(
                "nodes", List.of(
                        Map.of("id", "root", "url", "https://example.org", "root", true),
                        Map.of("id", "leaf", "url", "https://example.org/leaf", "terminal", true,
                                "navigator", Map.of("script_body", "function navigate(ctx, tools){}", "mode", "REPLACE"))
                )
        );
        GraphValidationException ex2 = assertThrows(GraphValidationException.class, () -> validator.validate(terminalNavigator));
        assertTrue(ex2.getMessage().contains("navigator"));

        // Intermediate terminal step inside SEQUENCE acts as a 'from' source and must be rejected
        Map<String, Object> terminalInSequence = Map.of(
                "nodes", List.of(
                        Map.of("id", "root", "url", "https://example.org", "root", true),
                        Map.of("id", "mid", "url", "https://example.org/mid", "terminal", true),
                        Map.of("id", "end", "url", "https://example.org/end")
                ),
                "combinators", List.of(
                        Map.of("type", "SEQUENCE", "steps", List.of(
                                Map.of("node_id", "root"),
                                Map.of("node_id", "mid"),
                                Map.of("node_id", "end")
                        ))
                )
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(terminalInSequence));
    }

    @Test
    void enforcesRule2EagerSlotReleaseRequiresTerminal() {
        Map<String, Object> nonTerminalEager = Map.of(
                "nodes", List.of(
                        Map.of("id", "root", "url", "https://example.org", "root", true, "eager_slot_release", true)
                )
        );
        GraphValidationException ex = assertThrows(GraphValidationException.class, () -> validator.validate(nonTerminalEager));
        assertTrue(ex.getMessage().contains("eager_slot_release"));
    }

    @Test
    void enforcesRule3PaginateAndFanOutUnderPerNodeRequireAllowRevisit() {
        assertThrows(GraphValidationException.class, () -> TraversalGraph.bfs()
                .visitedPolicy(VisitedPolicy.PER_NODE)
                .root("catalog", "https://example.org/catalog?p={page}")
                .paginate("catalog", p -> p.pageNumberMode("page", 1).hasMoreKey("more").maxPages(5))
                .buildDefinition());

        assertDoesNotThrow(() -> TraversalGraph.bfs()
                .visitedPolicy(VisitedPolicy.PER_NODE)
                .root("catalog", "https://example.org/catalog?p={page}")
                .paginate("catalog", p -> p.pageNumberMode("page", 1).hasMoreKey("more").maxPages(5).allowRevisit(true))
                .buildDefinition());

        assertThrows(GraphValidationException.class, () -> TraversalGraph.bfs()
                .visitedPolicy(VisitedPolicy.PER_NODE)
                .root("catalog", "https://example.org/catalog")
                .terminalNode("item", "https://example.org/item/{id}")
                .fanOut("catalog", "item", f -> f.itemsKey("items").itemVar("it"))
                .buildDefinition());
    }

    @Test
    void enforcesRule4ConcurrencyBoundsAndTaskTimeout() {
        Map<String, Object> nodeExceedsGraph = Map.of(
                "max_concurrency", 2,
                "nodes", List.of(
                        Map.of("id", "root", "url", "https://example.org", "root", true, "max_concurrency", 4)
                )
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(nodeExceedsGraph));

        Map<String, Object> concOutOfRange = Map.of(
                "max_concurrency", 65,
                "nodes", List.of(Map.of("id", "root", "url", "https://example.org", "root", true))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(concOutOfRange));

        Map<String, Object> validRoot = Map.of(
                "task_timeout_ms", 5000,
                "nodes", List.of(Map.of("id", "root", "url", "https://example.org", "root", true))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(validRoot, Map.of("run_timeout_ms", 3000)));

        // PAGINATE missing / < 1 max_pages and FAN_OUT.limit > bounds.max_fan_out_per_task
        Map<String, Object> paginateBadMaxPages = Map.of(
                "visited_policy", "PER_REQUEST",
                "nodes", List.of(Map.of("id", "root", "url", "https://example.org?p={p}", "root", true)),
                "combinators", List.of(Map.of(
                        "type", "PAGINATE", "from", "root", "mode", "PAGE_NUMBER",
                        "page_var", "p", "has_more_key", "more", "max_pages", 0
                ))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(paginateBadMaxPages));

        Map<String, Object> fanOutLimitExceedsBounds = Map.of(
                "visited_policy", "PER_REQUEST",
                "bounds", Map.of("max_fan_out_per_task", 5),
                "nodes", List.of(
                        Map.of("id", "root", "url", "https://example.org", "root", true),
                        Map.of("id", "leaf", "url", "https://example.org/item/{id}")
                ),
                "combinators", List.of(Map.of(
                        "type", "FAN_OUT", "from", "root", "to", "leaf",
                        "items_key", "items", "item_var", "it", "limit", 10
                ))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(fanOutLimitExceedsBounds));
    }

    @Test
    void enforcesRule5SameOriginAsRootRequiresConcreteHttpRootUrl() {
        Map<String, Object> placeholderHostRoot = Map.of(
                "guards", List.of(Map.of("type", "origin_scope", "same_origin_as_root", true)),
                "nodes", List.of(Map.of("id", "root", "url", "https://{tenant}.example.org/events", "root", true))
        );
        GraphValidationException ex = assertThrows(GraphValidationException.class, () -> validator.validate(placeholderHostRoot));
        assertTrue(ex.getMessage().contains("same_origin_as_root"));
    }

    @Test
    void enforcesRule6ReferentialIntegrityRootPresenceAndUnknownKeys() {
        Map<String, Object> danglingTarget = Map.of(
                "nodes", List.of(Map.of("id", "root", "url", "https://example.org", "root", true)),
                "transitions", List.of(Map.of("from", "root", "to", "missing-node"))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(danglingTarget));

        Map<String, Object> noRoot = Map.of(
                "nodes", List.of(Map.of("id", "n1", "url", "https://example.org"))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(noRoot));

        Map<String, Object> typoKeyInCombinator = Map.of(
                "nodes", List.of(
                        Map.of("id", "root", "url", "https://example.org", "root", true),
                        Map.of("id", "leaf", "url", "https://example.org/leaf")
                ),
                "combinators", List.of(Map.of("type", "NEXT", "from", "root", "to", "leaf", "allowRevisit", true))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(typoKeyInCombinator));

        assertThrows(GraphValidationException.class, () -> TraversalGraph.priority()
                .root("r", "https://example.org")
                .node("n", "https://example.org/{x}")
                .switchBranch("r", sw -> sw.routeWhen(Conditions.eq("transition.ok", true), "missing"))
                .buildDefinition());

        // Reject camelCase typos on top-level graph_definition and nodes[*]
        Map<String, Object> topLevelTypo = Map.of(
                "frontierMode", "BFS",
                "nodes", List.of(Map.of("id", "root", "url", "https://example.org", "root", true))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(topLevelTypo));

        Map<String, Object> nodeTypo = Map.of(
                "nodes", List.of(Map.of("id", "root", "url", "https://example.org", "root", true, "isTerminal", true))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(nodeTypo));

        // Explicit empty allowed_schemes rejected & TerminalRuleSpec UrlPathRegex value equality
        Map<String, Object> emptySchemes = Map.of(
                "guards", List.of(Map.of("type", "origin_scope", "same_origin_as_root", true, "allowed_schemes", List.of())),
                "nodes", List.of(Map.of("id", "root", "url", "https://example.org", "root", true))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(emptySchemes));

        TerminalRuleSpec regexRule = new TerminalRuleSpec.UrlPathRegex(".*/items/\\d+$");
        assertEquals(regexRule, TerminalRuleSpec.fromMap(regexRule.toMap()));
    }

    @Test
    void enforcesPolicyPrecedenceCombinatorGuardsHeadersPortsAndAstLimits() {
        // Blocker #11: policy overrides graph_definition, both validated, node.timeout_ms <= effectiveTaskTimeoutMs
        Map<String, Object> nodeExceedsPolicyConc = Map.of(
                "max_concurrency", 8,
                "nodes", List.of(Map.of("id", "root", "url", "https://example.org", "root", true, "max_concurrency", 4))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(nodeExceedsPolicyConc, Map.of("max_concurrency", 2)));

        Map<String, Object> invalidPolicyConc = Map.of(
                "max_concurrency", 2,
                "nodes", List.of(Map.of("id", "root", "url", "https://example.org", "root", true))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(invalidPolicyConc, Map.of("max_concurrency", 99)));

        Map<String, Object> nodeExceedsPolicyTimeout = Map.of(
                "task_timeout_ms", 5000,
                "nodes", List.of(Map.of("id", "root", "url", "https://example.org", "root", true, "timeout_ms", 3000))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(nodeExceedsPolicyTimeout, Map.of("task_timeout_ms", 2000)));

        Map<String, Object> badGraphTimeoutShadowedByPolicy = Map.of(
                "task_timeout_ms", 100,
                "nodes", List.of(Map.of("id", "root", "url", "https://example.org", "root", true))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(badGraphTimeoutShadowedByPolicy, Map.of("task_timeout_ms", 5000)));

        // Ports in isConcreteHttpOriginUrl
        for (String badRootUrl : List.of("http://example.org:0/", "http://example.org:65536/", "http://example.org:/")) {
            Map<String, Object> badPortGraph = Map.of(
                    "guards", List.of(Map.of("type", "origin_scope", "same_origin_as_root", true)),
                    "nodes", List.of(Map.of("id", "root", "url", badRootUrl, "root", true))
            );
            assertThrows(GraphValidationException.class, () -> validator.validate(badPortGraph), "Expected failure for " + badRootUrl);
        }

        // PAGINATE mutual exclusion, blank has_more_key with has_more, terminal target when to != from
        Map<String, Object> paginateMixedCursor = Map.of(
                "visited_policy", "PER_REQUEST",
                "nodes", List.of(Map.of("id", "r", "url", "https://example.org?c={c}", "root", true)),
                "combinators", List.of(Map.of(
                        "type", "PAGINATE", "from", "r", "mode", "CURSOR",
                        "cursor_key", "next", "target_var", "c", "page_var", "p", "has_more_key", "more", "max_pages", 3
                ))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(paginateMixedCursor));

        Map<String, Object> paginateBlankHasMoreKey = Map.of(
                "visited_policy", "PER_REQUEST",
                "nodes", List.of(Map.of("id", "r", "url", "https://example.org?c={c}", "root", true)),
                "combinators", List.of(Map.of(
                        "type", "PAGINATE", "from", "r", "mode", "CURSOR",
                        "cursor_key", "next", "target_var", "c",
                        "has_more", Map.of("path", "transition.more", "op", "eq", "value", true),
                        "has_more_key", "   ", "max_pages", 3
                ))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(paginateBlankHasMoreKey));

        Map<String, Object> paginateToTerminal = Map.of(
                "visited_policy", "PER_REQUEST",
                "nodes", List.of(
                        Map.of("id", "r", "url", "https://example.org", "root", true),
                        Map.of("id", "leaf", "url", "https://example.org/leaf?p={p}", "terminal", true)
                ),
                "combinators", List.of(Map.of(
                        "type", "PAGINATE", "from", "r", "to", "leaf", "mode", "PAGE_NUMBER",
                        "page_var", "p", "has_more_key", "more", "max_pages", 3
                ))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(paginateToTerminal));

        // SWITCH default branch ordering & non-ROUTE forbidden fields
        Map<String, Object> switchAfterDefault = Map.of(
                "nodes", List.of(
                        Map.of("id", "r", "url", "https://example.org", "root", true),
                        Map.of("id", "a", "url", "https://example.org/a")
                ),
                "combinators", List.of(Map.of(
                        "type", "SWITCH", "from", "r",
                        "branches", List.of(
                                Map.of("action", "ROUTE", "to", "a"),
                                Map.of("when", Map.of("path", "item", "op", "exists"), "action", "COMPLETE_RUN")
                        )
                ))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(switchAfterDefault));

        Map<String, Object> switchPruneWithVars = Map.of(
                "nodes", List.of(Map.of("id", "r", "url", "https://example.org", "root", true)),
                "combinators", List.of(Map.of(
                        "type", "SWITCH", "from", "r",
                        "branches", List.of(Map.of("action", "PRUNE_SUBTREE", "set_vars", Map.of("k", "v")))
                ))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(switchPruneWithVars));

        // FAN_OUT priority + priority_key & sort_order without sort_by
        Map<String, Object> fanOutBothPriority = Map.of(
                "visited_policy", "PER_REQUEST",
                "nodes", List.of(
                        Map.of("id", "r", "url", "https://example.org", "root", true),
                        Map.of("id", "i", "url", "https://example.org/{id}")
                ),
                "combinators", List.of(Map.of(
                        "type", "FAN_OUT", "from", "r", "to", "i",
                        "items_key", "items", "item_var", "it", "priority", 1, "priority_key", "p"
                ))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(fanOutBothPriority));

        Map<String, Object> fanOutSortOrderOnly = Map.of(
                "visited_policy", "PER_REQUEST",
                "nodes", List.of(
                        Map.of("id", "r", "url", "https://example.org", "root", true),
                        Map.of("id", "i", "url", "https://example.org/{id}")
                ),
                "combinators", List.of(Map.of(
                        "type", "FAN_OUT", "from", "r", "to", "i",
                        "items_key", "items", "item_var", "it", "sort_order", "DESC"
                ))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(fanOutSortOrderOnly));

        // SEQUENCE.steps[0] transition-only fields
        Map<String, Object> sequenceStep0When = Map.of(
                "nodes", List.of(
                        Map.of("id", "r", "url", "https://example.org", "root", true),
                        Map.of("id", "b", "url", "https://example.org/b")
                ),
                "combinators", List.of(Map.of(
                        "type", "SEQUENCE",
                        "steps", List.of(
                                Map.of("node_id", "r", "when", Map.of("path", "item", "op", "exists")),
                                Map.of("node_id", "b")
                        )
                ))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(sequenceStep0When));

        // transitions when_equals without when_key & when combined with when_key
        Map<String, Object> orphanWhenEquals = Map.of(
                "nodes", List.of(
                        Map.of("id", "r", "url", "https://example.org", "root", true),
                        Map.of("id", "b", "url", "https://example.org/b")
                ),
                "transitions", List.of(Map.of("from", "r", "to", "b", "when_equals", true))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(orphanWhenEquals));

        Map<String, Object> mixedWhen = Map.of(
                "nodes", List.of(
                        Map.of("id", "r", "url", "https://example.org", "root", true),
                        Map.of("id", "b", "url", "https://example.org/b")
                ),
                "transitions", List.of(Map.of(
                        "from", "r", "to", "b",
                        "when_key", "ok",
                        "when", Map.of("path", "transition.ok", "op", "eq", "value", true)
                ))
        );
        assertThrows(GraphValidationException.class, () -> validator.validate(mixedWhen));

        // OriginScope invalid hosts/schemes, Not(OriginScope), empty EndpointAddress
        for (String badHost : List.of("https://example.org", "example.org/path", "example.org:8080", "u@example.org", "*.example.org", " example.org", "1.2.3.999", "2001:db8::1")) {
            assertThrows(IllegalArgumentException.class, () -> new VisitGuardSpec.OriginScope(
                    false, Set.of(badHost), false, Set.of("https"), true, true
            ), "Expected failure for host: " + badHost);
        }
        for (String badScheme : List.of("javascript", "file", "data", "HTTP", " ")) {
            assertThrows(IllegalArgumentException.class, () -> new VisitGuardSpec.OriginScope(
                    true, Set.of(), false, Set.of(badScheme), true, true
            ), "Expected failure for scheme: " + badScheme);
        }
        assertThrows(IllegalArgumentException.class, () -> new VisitGuardSpec.Not(
                new VisitGuardSpec.OriginScope(true, Set.of(), false, Set.of("https"), true, true)
        ));
        assertThrows(IllegalArgumentException.class, () -> new VisitGuardSpec.Not(
                new VisitGuardSpec.AllOf(List.of(new VisitGuardSpec.OriginScope(true, Set.of(), false, Set.of("https"), true, true)))
        ));
        assertThrows(IllegalArgumentException.class, () -> new VisitGuardSpec.EndpointAddress(
                List.of(), List.of(), null, null, Set.of(), Set.of(), null, null
        ));

        // HTTP method & CRLF headers & NodeSpec invariants
        assertThrows(GraphValidationException.class, () -> validator.validate(Map.of(
                "nodes", List.of(Map.of("id", "r", "url", "https://example.org", "root", true, "method", "TRACE"))
        )));
        assertThrows(GraphValidationException.class, () -> validator.validate(Map.of(
                "nodes", List.of(Map.of("id", "r", "url", "https://example.org", "root", true, "headers", Map.of("X-Bad", "a\r\nb")))
        )));
        assertThrows(IllegalArgumentException.class, () -> new NodeSpec(
                "r", "https://example.org", "GET", Map.of("X-Bad\n", "v"), null, true, null, null,
                null, Map.of(), null, false, false, null, null, List.of(), null, null
        ));
        assertThrows(IllegalArgumentException.class, () -> new NodeSpec(
                "r", "https://example.org", "GET", Map.of(), null, true, null, null,
                null, Map.of(), null, false, true, null, null, List.of(), null, null
        ));
        assertThrows(IllegalArgumentException.class, () -> new NodeSpec(
                "r", "https://example.org", "GET", Map.of(), null, true, null, null,
                null, Map.of(), null, true, false, null, null, List.of(), null, NavigatorSpec.replace("function navigate(){}")
        ));
        Map<String, Object> defaultVarsWithNull = new HashMap<>();
        defaultVarsWithNull.put("cursor", null);
        NodeSpec nodeWithNullVar = new NodeSpec(
                "r", "https://example.org", "post", Map.of(), null, true, null, null,
                null, defaultVarsWithNull, null, false, false, null, null, List.of(), null, null
        );
        assertEquals("POST", nodeWithNullVar.method());
        assertTrue(nodeWithNullVar.defaultVars().containsKey("cursor"));
        assertNull(nodeWithNullVar.defaultVars().get("cursor"));

        // Script size & AST depth limits
        String hugeScript = "a".repeat(65_537);
        assertThrows(IllegalArgumentException.class, () -> NavigatorSpec.replace(hugeScript));
        assertThrows(IllegalArgumentException.class, () -> new VisitGuardSpec.CustomJs(hugeScript));
        assertThrows(IllegalArgumentException.class, () -> new TerminalRuleSpec.CustomJs(hugeScript));

        Map<String, Object> deepGuard = Map.of("type", "named", "name", "g1");
        Map<String, Object> deepRule = Map.of("type", "url_path_regex", "pattern", "^/a$");
        for (int i = 0; i < 18; i++) {
            deepGuard = Map.of("type", "not", "guard", deepGuard);
            deepRule = Map.of("type", "not", "rule", deepRule);
        }
        Map<String, Object> finalDeepGuard = deepGuard;
        Map<String, Object> finalDeepRule = deepRule;
        assertThrows(IllegalArgumentException.class, () -> VisitGuardSpec.fromMap(finalDeepGuard));
        assertThrows(IllegalArgumentException.class, () -> TerminalRuleSpec.fromMap(finalDeepRule));
    }
}
