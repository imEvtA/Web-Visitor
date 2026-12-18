package io.webvisitor.parser.validator.application;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamicSchemaValidatorTest {

    private final DynamicSchemaValidator validator = new DynamicSchemaValidator(JsonMapper.builder().build());

    @Test
    void validatesRequiredPropertiesTypesAndNumericBounds() {
        Map<String, Object> schema = Map.of(
                "type", "object",
                "required", List.of("sector", "price"),
                "properties", Map.of(
                        "sector", Map.of("type", "string", "minLength", 2),
                        "price", Map.of("type", "integer", "minimum", 100)
                )
        );

        assertTrue(validator.validate(Map.of("sector", "VIP", "price", 15000), schema).isEmpty());
        assertTrue(validator.validate(Map.of("sector", "VIP", "price", 15000.0), schema).isEmpty());
        assertFalse(validator.validate(Map.of("sector", "VIP", "price", 15000.5), schema).isEmpty());
        assertFalse(validator.validate(Map.of("sector", "VIP"), schema).isEmpty());
        assertFalse(validator.validate(Map.of("sector", "V", "price", 50), schema).isEmpty());
        assertFalse(validator.validate(Map.of("sector", "VIP", "price", "free"), schema).isEmpty());
    }

    @Test
    void rejectsNonFiniteNumbersUnknownTypesAndMalformedRequiredSchema() {
        Map<String, Object> numSchema = Map.of(
                "type", "object",
                "properties", Map.of("price", Map.of("type", "number", "minimum", 0, "maximum", 10000))
        );
        assertFalse(validator.validate(Map.of("price", Double.NaN), numSchema).isEmpty());
        assertFalse(validator.validate(Map.of("price", Double.POSITIVE_INFINITY), numSchema).isEmpty());
        assertFalse(validator.validate(Map.of("price", Double.NEGATIVE_INFINITY), numSchema).isEmpty());

        Map<String, Object> unknownTypeSchema = Map.of("type", "float");
        List<String> unknownErrors = validator.validate(12.5, unknownTypeSchema);
        assertFalse(unknownErrors.isEmpty());
        assertTrue(unknownErrors.get(0).contains("unsupported schema type"));

        Map<String, Object> malformedRequired = Map.of(
                "type", "object",
                "required", List.of(123, "title")
        );
        List<String> reqErrors = validator.validate(Map.of("title", "ok"), malformedRequired);
        assertFalse(reqErrors.isEmpty());

        // Required null property does not emit duplicate errors
        Map<String, Object> reqWithProp = Map.of(
                "type", "object",
                "required", List.of("title"),
                "properties", Map.of("title", Map.of("type", "string"))
        );
        java.util.Map<String, Object> payloadWithNull = new java.util.HashMap<>();
        payloadWithNull.put("title", null);
        assertEquals(1, validator.validate(payloadWithNull, reqWithProp).size());
    }

    @Test
    void validatesMinItemsBooleanNullAndNestedObjectProperties() {
        Map<String, Object> schema = Map.of(
                "type", "object",
                "required", List.of("tags", "active", "deletedAt", "meta"),
                "properties", Map.of(
                        "tags", Map.of("type", "array", "minItems", 2, "items", Map.of("type", "string")),
                        "active", Map.of("type", "boolean"),
                        "deletedAt", Map.of("type", "null"),
                        "meta", Map.of(
                                "type", "object",
                                "required", List.of("source"),
                                "properties", Map.of("source", Map.of("type", "string", "minLength", 2))
                        )
                )
        );

        java.util.Map<String, Object> validPayload = new java.util.HashMap<>();
        validPayload.put("tags", List.of("vip", "concert"));
        validPayload.put("active", true);
        validPayload.put("deletedAt", null);
        validPayload.put("meta", Map.of("source", "web"));
        assertTrue(validator.validate(validPayload, schema).isEmpty());

        java.util.Map<String, Object> invalidPayload = new java.util.HashMap<>();
        invalidPayload.put("tags", List.of("only-one"));
        invalidPayload.put("active", "yes");
        invalidPayload.put("deletedAt", "2026-12-18");
        invalidPayload.put("meta", Map.of("source", "x"));

        List<String> errors = validator.validate(invalidPayload, schema);
        assertEquals(4, errors.size());
        assertTrue(errors.stream().anyMatch(e -> e.contains("minItems")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("expected type 'boolean'")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("expected type 'null'")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("$.meta.source")));
    }

    private static void assertEquals(int expected, int actual) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual);
    }
}
