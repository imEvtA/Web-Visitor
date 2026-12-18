package io.webvisitor.traversal.condition;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConditionEvaluatorTest {

    @Test
    void evaluatesAllOperatorsDotPathsAndLogicalCombinators() {
        ConditionContext ctx = new ConditionContext(
                Map.of("pageType", "catalog", "count", 5, "items", List.of("a", "b"), "emptyList", List.of(), "metaMap", Map.of("k", 1)),
                Map.of("page", 2, "cursor", "next-10"),
                Map.of("bestPrice", 2500.0),
                Map.of("title", "VIP Box Concert", "price", 2500, "tags", List.of("vip", "front")),
                Map.of("depth", 1, "url", "https://shop.example/catalog?page=2", "httpStatus", 200)
        );

        assertTrue(ConditionEvaluator.evaluate(Conditions.eq("transition.count", 5.0), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.ne("transition.pageType", "detail"), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.gt("item.price", 2000), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.gte("item.price", 2500), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.lt("meta.depth", 3), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.lte("frame.page", 2), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.in("transition.pageType", List.of("catalog", "list")), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.notIn("transition.pageType", List.of("error")), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.contains("item.title", "VIP"), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.contains("item.tags", "vip"), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.contains("transition.metaMap", "k"), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.startsWith("item.title", "VIP"), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.endsWith("item.title", "Concert"), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.regex("meta.url", "^https://shop\\.example/.*"), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.exists("shared.bestPrice"), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.notExists("frame.missingVar"), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.isEmpty("transition.emptyList"), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.notEmpty("transition.items"), ctx));

        Condition composite = Conditions.all(
                Conditions.eq("meta.httpStatus", 200),
                Conditions.any(
                        Conditions.eq("transition.pageType", "detail"),
                        Conditions.not(Conditions.eq("transition.count", 0))
                )
        );
        assertTrue(ConditionEvaluator.evaluate(composite, ctx));

        Condition roundTripped = Condition.fromMap(composite.toMap());
        assertEquals(composite, roundTripped);
        assertTrue(ConditionEvaluator.evaluate(roundTripped, ctx));

        Condition regexCond = Conditions.regex("meta.url", "^https://shop\\.example/.*");
        assertEquals(regexCond, Condition.fromMap(regexCond.toMap()));

        assertFalse(ConditionEvaluator.evaluate(Conditions.gt("item.price", 5000), ctx));
        // Null, NaN, and type-mismatched comparisons MUST return false for all ordering operators (<, <=, >, >=)
        ConditionContext nullAndNaNCtx = new ConditionContext(
                Map.of("strNum", "10", "nanVal", Double.NaN),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of()
        );
        assertFalse(ConditionEvaluator.evaluate(Conditions.lt("transition.missingCount", 10), nullAndNaNCtx));
        assertFalse(ConditionEvaluator.evaluate(Conditions.lte("transition.missingCount", 0), nullAndNaNCtx));
        assertFalse(ConditionEvaluator.evaluate(Conditions.gt("transition.missingCount", -1), nullAndNaNCtx));
        assertFalse(ConditionEvaluator.evaluate(Conditions.gte("transition.missingCount", 0), nullAndNaNCtx));
        assertFalse(ConditionEvaluator.evaluate(Conditions.lt("transition.nanVal", 10), nullAndNaNCtx));
        assertFalse(ConditionEvaluator.evaluate(Conditions.lte("transition.nanVal", 10), nullAndNaNCtx));
        assertFalse(ConditionEvaluator.evaluate(Conditions.lt("transition.strNum", 20), nullAndNaNCtx));
        assertFalse(ConditionEvaluator.evaluate(Conditions.lte("transition.strNum", 20), nullAndNaNCtx));
    }

    @Test
    void rejectsMalformedPathsUnknownOperatorsAndInvalidRegex() {
        assertThrows(IllegalArgumentException.class, () -> Conditions.eq("badroot.x", 1));
        assertThrows(IllegalArgumentException.class, () -> Conditions.eq("meta.unknownField", 1));
        assertThrows(IllegalArgumentException.class, () -> Conditions.eq("transition..x", 1));
        assertThrows(IllegalArgumentException.class, () -> Conditions.eq("item.", 1));
        assertThrows(IllegalArgumentException.class, () -> Conditions.eq("item.  ", 1));
        assertThrows(IllegalArgumentException.class, () -> Conditions.eq("transition.a. .b", 1));
        assertThrows(IllegalArgumentException.class, () -> Conditions.eq("transition.a .b", 1));
        assertThrows(IllegalArgumentException.class, () -> Conditions.regex("meta.url", "[unclosed("));
        assertThrows(IllegalArgumentException.class, () -> Condition.fromMap(Map.of("path", "transition.x", "op", "bogus", "value", 1)));
        assertThrows(IllegalArgumentException.class, () -> Condition.fromMap(Map.of("all", List.of())));
        assertThrows(IllegalArgumentException.class, () -> Condition.fromMap(Map.of("path", "item.x", "op", "exists", "value", true)));
        assertThrows(IllegalArgumentException.class, () -> new Condition.Comparison("item.x", ConditionOperator.IS_EMPTY, "nope"));
        assertThrows(IllegalArgumentException.class, () -> Conditions.startsWith("item.x", null));
        assertThrows(IllegalArgumentException.class, () -> new Condition.Comparison("item.x", ConditionOperator.STARTS_WITH, 123));
        assertThrows(IllegalArgumentException.class, () -> new Condition.Comparison("item.x", ConditionOperator.ENDS_WITH, 123));
        assertThrows(IllegalArgumentException.class, () -> Conditions.gt("item.x", Boolean.TRUE));
        assertThrows(IllegalArgumentException.class, () -> Conditions.eq("item.x", Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> Conditions.ne("item.x", Double.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> Conditions.in("item.x", null));
        assertThrows(IllegalArgumentException.class, () -> Conditions.notIn("item.x", null));
        assertThrows(IllegalArgumentException.class, () -> Conditions.all((Condition[]) null));
        assertThrows(IllegalArgumentException.class, () -> Conditions.all(Conditions.exists("item"), null));
        assertThrows(IllegalArgumentException.class, () -> Conditions.any());
        assertThrows(IllegalArgumentException.class, () -> new Condition.Comparison(
                "item.x", ConditionOperator.EQ, 1, com.google.re2j.Pattern.compile("a")
        ));
        assertThrows(IllegalArgumentException.class, () -> new Condition.Comparison(
                "item.x", ConditionOperator.REGEX, "abc", com.google.re2j.Pattern.compile("xyz")
        ));
    }

    @Test
    void handlesListIndexNaNInfinitiesTreeMapContainsAndRe2jLimits() {
        TreeMap<Integer, String> intKeys = new TreeMap<>(Map.of(1, "one", 2, "two"));
        TreeMap<String, Object> strKeys = new TreeMap<>(Map.of("42", "answer"));
        ConditionContext ctx = new ConditionContext(
                Map.of(
                        "items", List.of("first", "second"),
                        "nanVal", Double.NaN,
                        "posInf", Double.POSITIVE_INFINITY,
                        "negInf", Float.NEGATIVE_INFINITY,
                        "title", "order-123",
                        "intKeys", intKeys,
                        "strKeys", strKeys
                ),
                Map.of(),
                Map.of(),
                "raw-item",
                Map.of()
        );

        assertEquals("second", ConditionEvaluator.resolvePath("transition.items.1", ctx));
        assertNull(ConditionEvaluator.resolvePath("transition.items.5", ctx));
        assertNull(ConditionEvaluator.resolvePath("transition.items.notAnIndex", ctx));
        assertEquals("raw-item", ConditionEvaluator.resolvePath("item", ctx));

        assertFalse(ConditionEvaluator.valuesEqual(Double.NaN, Double.NaN));
        assertFalse(ConditionEvaluator.valuesEqual(Float.NaN, Double.NaN));
        assertTrue(ConditionEvaluator.valuesEqual(Double.POSITIVE_INFINITY, Float.POSITIVE_INFINITY));
        assertTrue(ConditionEvaluator.valuesEqual(Double.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY));
        assertFalse(ConditionEvaluator.valuesEqual(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY));
        assertFalse(ConditionEvaluator.evaluate(Conditions.eq("transition.nanVal", 1), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.ne("transition.nanVal", 1), ctx));

        assertFalse(ConditionEvaluator.evaluate(Conditions.contains("transition.title", 123), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.contains("transition.title", "123"), ctx));
        assertFalse(ConditionEvaluator.evaluate(Conditions.contains("transition.intKeys", "non-int"), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.contains("transition.intKeys", 2), ctx));
        assertTrue(ConditionEvaluator.evaluate(Conditions.contains("transition.strKeys", 42), ctx));

        // Defensive copy for IN
        List<String> mutableAllowed = new ArrayList<>(List.of("raw-item"));
        Condition inCond = Conditions.in("item", mutableAllowed);
        mutableAllowed.clear();
        assertTrue(ConditionEvaluator.evaluate(inCond, ctx));

        // RE2/J handles deep parens within max length without StackOverflowError, and length limit rejects massive paren bombs
        String deepParens = "(".repeat(200) + "a" + ")".repeat(200);
        assertDoesNotThrow(() -> Conditions.regex("meta.url", deepParens));
        String hugeParens = "(".repeat(5000) + "a" + ")".repeat(5000);
        assertThrows(IllegalArgumentException.class, () -> Conditions.regex("meta.url", hugeParens));
        assertThrows(IllegalArgumentException.class, () -> Conditions.regex("meta.url", "a".repeat(513)));

        // ReDoS-style pattern finishes linearly with RE2/J
        Condition evilRegex = Conditions.regex("transition.title", "(a+)+b");
        assertFalse(ConditionEvaluator.evaluate(evilRegex, new ConditionContext(
                Map.of("title", "a".repeat(40) + "c"), Map.of(), Map.of(), null, Map.of()
        )));

        // AST nesting depth limit (> 16)
        Map<String, Object> nested = Map.of("path", "item", "op", "exists");
        for (int i = 0; i < 18; i++) {
            nested = Map.of("not", nested);
        }
        Map<String, Object> tooDeep = nested;
        assertThrows(IllegalArgumentException.class, () -> Condition.fromMap(tooDeep));
    }
}
