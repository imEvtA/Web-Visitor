package io.webvisitor.parser.validator.application;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Lightweight dynamic JSON Schema validator for Stage 1 {@code output_schema} contracts.
 */
@Component
public class DynamicSchemaValidator {

    private final ObjectMapper objectMapper;

    public DynamicSchemaValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public List<String> validate(Object payload, Map<String, Object> schema) {
        if (schema == null || schema.isEmpty()) {
            return List.of();
        }
        JsonNode valueNode = objectMapper.valueToTree(payload);
        JsonNode schemaNode = objectMapper.valueToTree(schema);
        List<String> errors = new ArrayList<>();
        validateNode("$", valueNode, schemaNode, errors);
        return List.copyOf(errors);
    }

    private void validateNode(String path, JsonNode value, JsonNode schema, List<String> errors) {
        if (schema == null || !schema.isObject()) {
            return;
        }
        if (value == null || value.isNull()) {
            errors.add(path + ": value is null");
            return;
        }

        if (schema.has("type") && schema.get("type").isString()) {
            String expectedType = schema.get("type").asString();
            if (!matchesType(value, expectedType)) {
                errors.add(path + ": expected type '" + expectedType + "' but got " + value.getNodeType());
                return;
            }
        }

        if (value.isString() && schema.has("minLength") && schema.get("minLength").isIntegralNumber()) {
            int minLen = schema.get("minLength").asInt();
            if (value.asString().length() < minLen) {
                errors.add(path + ": string length < minLength " + minLen);
            }
        }

        if (value.isNumber()) {
            double num = value.asDouble();
            if (schema.has("minimum") && schema.get("minimum").isNumber() && num < schema.get("minimum").asDouble()) {
                errors.add(path + ": value " + num + " < minimum " + schema.get("minimum").asDouble());
            }
            if (schema.has("maximum") && schema.get("maximum").isNumber() && num > schema.get("maximum").asDouble()) {
                errors.add(path + ": value " + num + " > maximum " + schema.get("maximum").asDouble());
            }
        }

        if (value.isObject()) {
            if (schema.has("required") && schema.get("required").isArray()) {
                for (JsonNode req : schema.get("required")) {
                    String field = req.asString();
                    if (!value.has(field) || value.get(field).isNull()) {
                        errors.add(path + "." + field + ": missing required property");
                    }
                }
            }
            if (schema.has("properties") && schema.get("properties").isObject()) {
                JsonNode props = schema.get("properties");
                props.properties().forEach(entry -> {
                    String propName = entry.getKey();
                    if (value.has(propName)) {
                        validateNode(path + "." + propName, value.get(propName), entry.getValue(), errors);
                    }
                });
            }
        }

        if (value.isArray()) {
            if (schema.has("minItems") && schema.get("minItems").isIntegralNumber()) {
                int minItems = schema.get("minItems").asInt();
                if (value.size() < minItems) {
                    errors.add(path + ": array size < minItems " + minItems);
                }
            }
            if (schema.has("items") && schema.get("items").isObject()) {
                JsonNode itemSchema = schema.get("items");
                for (int i = 0; i < value.size(); i++) {
                    validateNode(path + "[" + i + "]", value.get(i), itemSchema, errors);
                }
            }
        }
    }

    private static boolean matchesType(JsonNode value, String expectedType) {
        return switch (expectedType) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isString();
            case "boolean" -> value.isBoolean();
            case "integer" -> value.isIntegralNumber();
            case "number" -> value.isNumber();
            default -> true;
        };
    }
}
