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
        assertFalse(validator.validate(Map.of("sector", "VIP"), schema).isEmpty());
        assertFalse(validator.validate(Map.of("sector", "V", "price", 50), schema).isEmpty());
        assertFalse(validator.validate(Map.of("sector", "VIP", "price", "free"), schema).isEmpty());
    }
}
