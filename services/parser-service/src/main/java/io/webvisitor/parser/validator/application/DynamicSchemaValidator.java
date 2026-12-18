package io.webvisitor.parser.validator.application;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lightweight dynamic JSON Schema validator for Stage 1 {@code output_schema} contracts.
 */
@Component
public class DynamicSchemaValidator {

    private static final Set<String> SUPPORTED_TYPES = Set.of(
            "object", "array", "string", "boolean", "integer", "number", "null"
    );

    private final ObjectMapper objectMapper;

    public DynamicSchemaValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public JsonNode compileSchema(Map<String, Object> schema) {
        if (schema == null || schema.isEmpty()) {
            return null;
        }
        return objectMapper.valueToTree(schema);
    }

    public List<String> validate(Object payload, Map<String, Object> schema) {
        JsonNode schemaNode = compileSchema(schema);
        return validate(payload, schemaNode);
    }

    public List<String> validate(Object payload, JsonNode schemaNode) {
        if (schemaNode == null || schemaNode.isEmpty()) {
            return List.of();
        }
        JsonNode valueNode = objectMapper.valueToTree(payload);
        List<String> errors = new ArrayList<>();
        validateNode("$", valueNode, schemaNode, errors);
        return List.copyOf(errors);
    }

    private void validateNode(String path, JsonNode value, JsonNode schema, List<String> errors) {
        if (schema == null || !schema.isObject()) {
            errors.add(path + ": schema definition must be an object");
            return;
        }
        if (schema.has("type")) {
            JsonNode typeNode = schema.get("type");
            if (!typeNode.isString()) {
                errors.add(path + ": schema 'type' must be a string");
                return;
            }
            String expectedType = typeNode.asString();
            if (!SUPPORTED_TYPES.contains(expectedType)) {
                errors.add(path + ": unsupported schema type '" + expectedType + "'");
                return;
            }
            if ("null".equals(expectedType)) {
                if (value != null && !value.isNull()) {
                    errors.add(path + ": expected type 'null' but got " + value.getNodeType());
                }
                return;
            }
            if (value == null || value.isNull()) {
                errors.add(path + ": value is null");
                return;
            }
            if (!matchesType(value, expectedType)) {
                errors.add(path + ": expected type '" + expectedType + "' but got " + value.getNodeType());
                return;
            }
        } else if (value == null || value.isNull()) {
            errors.add(path + ": value is null");
            return;
        }

        if (value.isString() && schema.has("minLength")) {
            if (!schema.get("minLength").isIntegralNumber()) {
                errors.add(path + ": schema 'minLength' must be an integer");
            } else {
                int minLen = schema.get("minLength").asInt();
                if (value.asString().length() < minLen) {
                    errors.add(path + ": string length < minLength " + minLen);
                }
            }
        }

        if (value.isNumber()) {
            double num = value.asDouble();
            if (!Double.isFinite(num)) {
                errors.add(path + ": non-finite numeric value " + num);
                return;
            }
            if (schema.has("minimum")) {
                if (!schema.get("minimum").isNumber()) {
                    errors.add(path + ": schema 'minimum' must be a number");
                } else if (num < schema.get("minimum").asDouble()) {
                    errors.add(path + ": value " + num + " < minimum " + schema.get("minimum").asDouble());
                }
            }
            if (schema.has("maximum")) {
                if (!schema.get("maximum").isNumber()) {
                    errors.add(path + ": schema 'maximum' must be a number");
                } else if (num > schema.get("maximum").asDouble()) {
                    errors.add(path + ": value " + num + " > maximum " + schema.get("maximum").asDouble());
                }
            }
        }

        if (value.isObject()) {
            Set<String> reportedMissing = new HashSet<>();
            if (schema.has("required")) {
                if (!schema.get("required").isArray()) {
                    errors.add(path + ": schema 'required' must be an array");
                } else {
                    JsonNode props = schema.has("properties") && schema.get("properties").isObject()
                            ? schema.get("properties")
                            : null;
                    for (JsonNode req : schema.get("required")) {
                        if (!req.isString()) {
                            errors.add(path + ": invalid non-string entry in schema.required");
                            continue;
                        }
                        String field = req.asString();
                        boolean allowsNull = props != null && allowsNullType(props.get(field));
                        if (!value.has(field) || (value.get(field).isNull() && !allowsNull)) {
                            errors.add(path + "." + field + ": missing required property");
                            reportedMissing.add(field);
                        }
                    }
                }
            }
            if (schema.has("properties")) {
                if (!schema.get("properties").isObject()) {
                    errors.add(path + ": schema 'properties' must be an object");
                } else {
                    JsonNode props = schema.get("properties");
                    props.properties().forEach(entry -> {
                        String propName = entry.getKey();
                        if (value.has(propName) && !reportedMissing.contains(propName)) {
                            validateNode(path + "." + propName, value.get(propName), entry.getValue(), errors);
                        }
                    });
                }
            }
        }

        if (value.isArray()) {
            if (schema.has("minItems")) {
                if (!schema.get("minItems").isIntegralNumber()) {
                    errors.add(path + ": schema 'minItems' must be an integer");
                } else {
                    int minItems = schema.get("minItems").asInt();
                    if (value.size() < minItems) {
                        errors.add(path + ": array size < minItems " + minItems);
                    }
                }
            }
            if (schema.has("items")) {
                if (!schema.get("items").isObject()) {
                    errors.add(path + ": schema 'items' must be an object");
                } else {
                    JsonNode itemSchema = schema.get("items");
                    for (int i = 0; i < value.size(); i++) {
                        validateNode(path + "[" + i + "]", value.get(i), itemSchema, errors);
                    }
                }
            }
        }
    }

    private static boolean allowsNullType(JsonNode propSchema) {
        return propSchema != null
                && propSchema.isObject()
                && propSchema.has("type")
                && propSchema.get("type").isString()
                && "null".equals(propSchema.get("type").asString());
    }

    private static boolean matchesType(JsonNode value, String expectedType) {
        return switch (expectedType) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isString();
            case "boolean" -> value.isBoolean();
            case "integer" -> value.isIntegralNumber()
                    || (value.isNumber() && Double.isFinite(value.asDouble()) && Math.rint(value.asDouble()) == value.asDouble());
            case "number" -> value.isNumber() && Double.isFinite(value.asDouble());
            case "null" -> value.isNull();
            default -> false;
        };
    }
}
