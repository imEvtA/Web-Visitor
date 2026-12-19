package io.webvisitor.traversal.validation;

import java.util.Map;

/**
 * Validates Stage 1 and Stage 1.5 {@code graph_definition} payloads against {@code docs/stage1_5-traversal.md} §7
 * by delegating to the single shared {@link GraphDefinitionParser#parseStrict}.
 */
public class GraphDefinitionValidator {

    public void validate(Map<String, Object> graphDefinition) {
        validate(graphDefinition, Map.of());
    }

    public void validate(Map<String, Object> graphDefinition, Map<String, Object> targetPolicy) {
        GraphDefinitionParser.parseStrict(graphDefinition, targetPolicy);
    }
}
